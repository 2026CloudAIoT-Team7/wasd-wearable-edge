#include "mic_recorder.h"
#include "mqtt_transport.h"

#include <inttypes.h>
#include "sdkconfig.h"
#include "driver/gpio.h"
#include "driver/i2s_std.h"
#include "esp_attr.h"
#include "esp_check.h"
#include "esp_log.h"
#include "freertos/queue.h"
#include "freertos/task.h"

#define READ_FRAMES 256

static const char *TAG = "inmp441";
static QueueHandle_t requests;
// Wi-Fi 접속 후 큰 연속 메모리를 확보하지 않도록 3초 버퍼를 미리 예약합니다.
static int16_t pcm[AUDIO_SAMPLES];
static int32_t rx_buffer[READ_FRAMES * 2];
static portMUX_TYPE recorder_lock = portMUX_INITIALIZER_UNLOCKED;
static bool busy;
static DRAM_ATTR portMUX_TYPE overrun_lock = portMUX_INITIALIZER_UNLOCKED;
static DRAM_ATTR uint32_t overruns;

static bool IRAM_ATTR on_overrun(i2s_chan_handle_t channel, i2s_event_data_t *event, void *context)
{
    (void)channel;
    (void)event;
    (void)context;
    portENTER_CRITICAL_ISR(&overrun_lock);
    ++overruns;
    portEXIT_CRITICAL_ISR(&overrun_lock);
    return false;
}

static uint32_t overrun_count(void)
{
    portENTER_CRITICAL(&overrun_lock);
    const uint32_t result = overruns;
    portEXIT_CRITICAL(&overrun_lock);
    return result;
}

static void set_idle(void)
{
    portENTER_CRITICAL(&recorder_lock);
    busy = false;
    portEXIT_CRITICAL(&recorder_lock);
}

esp_err_t mic_recorder_request(uint64_t audio_id)
{
    portENTER_CRITICAL(&recorder_lock);
    if (busy) {
        portEXIT_CRITICAL(&recorder_lock);
        return ESP_ERR_INVALID_STATE;
    }
    busy = true;
    portEXIT_CRITICAL(&recorder_lock);
    if (xQueueSend(requests, &audio_id, 0) != pdTRUE) {
        set_idle();
        return ESP_ERR_NO_MEM;
    }
    return ESP_OK;
}

static i2s_chan_handle_t init_i2s(void)
{
    i2s_chan_handle_t channel;
    i2s_chan_config_t chan_config = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_0, I2S_ROLE_MASTER);
    chan_config.dma_frame_num = READ_FRAMES;
    ESP_ERROR_CHECK(i2s_new_channel(&chan_config, NULL, &channel));
    i2s_std_config_t config = {
        .clk_cfg = I2S_STD_CLK_DEFAULT_CONFIG(AUDIO_RATE_HZ),
        .slot_cfg = I2S_STD_PHILIPS_SLOT_DEFAULT_CONFIG(I2S_DATA_BIT_WIDTH_32BIT, I2S_SLOT_MODE_STEREO),
        .gpio_cfg = {
            .mclk = I2S_GPIO_UNUSED,
            .bclk = CONFIG_WASD_MIC_BCLK_GPIO,
            .ws = CONFIG_WASD_MIC_WS_GPIO,
            .dout = I2S_GPIO_UNUSED,
            .din = CONFIG_WASD_MIC_DATA_GPIO,
        },
    };
    config.slot_cfg.slot_bit_width = I2S_SLOT_BIT_WIDTH_32BIT;
    ESP_ERROR_CHECK(i2s_channel_init_std_mode(channel, &config));
    ESP_ERROR_CHECK(gpio_set_pull_mode(CONFIG_WASD_MIC_DATA_GPIO, GPIO_PULLDOWN_ONLY));
    const i2s_event_callbacks_t callbacks = {.on_recv_q_ovf = on_overrun};
    ESP_ERROR_CHECK(i2s_channel_register_event_callback(channel, &callbacks, NULL));
    ESP_ERROR_CHECK(i2s_channel_enable(channel));
    return channel;
}

static void recorder_task(void *argument)
{
    (void)argument;
    const i2s_chan_handle_t channel = init_i2s();
    uint32_t warmup = AUDIO_RATE_HZ / 2;
    uint32_t initial_overruns = 0;
    size_t collected = 0;
    uint64_t audio_id = 0;
    bool recording = false;
    bool capture_failed = false;
    ESP_LOGI(TAG, "Ready: 16 kHz, 3 seconds, BCLK=%d WS=%d SD=%d channel=%d",
             CONFIG_WASD_MIC_BCLK_GPIO, CONFIG_WASD_MIC_WS_GPIO,
             CONFIG_WASD_MIC_DATA_GPIO, CONFIG_WASD_MIC_CHANNEL);
    for (;;) {
        if (!recording && warmup == 0 && xQueueReceive(requests, &audio_id, 0) == pdTRUE) {
            recording = true;
            collected = 0;
            capture_failed = false;
            initial_overruns = overrun_count();
            mqtt_publish_recording(audio_id, "recording", NULL);
            ESP_LOGI(TAG, "Recording %016" PRIx64 " for 3 seconds", audio_id);
        }
        size_t received = 0;
        const esp_err_t result = i2s_channel_read(channel, rx_buffer, sizeof(rx_buffer), &received, 1000);
        if (result != ESP_OK || received % (2 * sizeof(int32_t)) != 0) {
            ESP_LOGW(TAG, "I2S read error: %s", esp_err_to_name(result));
            if (recording) {
                capture_failed = true;
            }
            if (result != ESP_OK && result != ESP_ERR_TIMEOUT) {
                ESP_ERROR_CHECK(result);
            }
        }
        for (size_t frame = 0; frame < received / (2 * sizeof(int32_t)); ++frame) {
            if (warmup) {
                --warmup;
            } else if (recording && collected < AUDIO_SAMPLES) {
                // 32비트 슬롯의 상위 16비트를 signed PCM16으로 보존합니다.
                pcm[collected++] = (int16_t)((uint32_t)rx_buffer[frame * 2 + CONFIG_WASD_MIC_CHANNEL] >> 16);
            }
        }
        if (recording && (capture_failed || collected == AUDIO_SAMPLES)) {
            ESP_ERROR_CHECK(i2s_channel_disable(channel));
            if (capture_failed || overrun_count() != initial_overruns) {
                mqtt_publish_recording(audio_id, "error", "capture_data_lost");
            } else {
                mqtt_publish_recording(audio_id, "sending", NULL);
                const esp_err_t sent = mqtt_send_audio(audio_id, pcm, AUDIO_SAMPLES);
                mqtt_publish_recording(audio_id, sent == ESP_OK ? "complete" : "error",
                                       sent == ESP_OK ? NULL : "audio_delivery_failed");
                ESP_LOGI(TAG, "Audio %016" PRIx64 ": %s", audio_id, esp_err_to_name(sent));
            }
            recording = false;
            warmup = AUDIO_RATE_HZ / 2;
            set_idle();
            ESP_ERROR_CHECK(i2s_channel_enable(channel));
        }
    }
}

esp_err_t mic_recorder_init(void)
{
    requests = xQueueCreate(1, sizeof(uint64_t));
    if (!requests) {
        return ESP_ERR_NO_MEM;
    }
    if (xTaskCreate(recorder_task, "mic_recorder", 6144, NULL, 5, NULL) != pdPASS) {
        vQueueDelete(requests);
        requests = NULL;
        return ESP_ERR_NO_MEM;
    }
    return ESP_OK;
}
