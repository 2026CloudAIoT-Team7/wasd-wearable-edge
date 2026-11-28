#include "mic_recorder.h"
#include "mqtt_transport.h"
#include "vibration.h"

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
#define PRESS_PULSE_MS 70
#define RELEASE_PULSE_MS 130

static const char *TAG = "inmp441";
static QueueHandle_t requests;
// Wi-Fi 연결 전 최대 녹음 길이만큼 PCM 버퍼를 예약합니다.
static int16_t pcm[AUDIO_MAX_SAMPLES];
static int32_t rx_buffer[READ_FRAMES * 2];
static portMUX_TYPE recorder_lock = portMUX_INITIALIZER_UNLOCKED;
static bool busy;
static bool ready;
static bool release_requested;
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
    ready = false;
    busy = false;
    portEXIT_CRITICAL(&recorder_lock);
}

esp_err_t mic_recorder_start(uint64_t audio_id)
{
    portENTER_CRITICAL(&recorder_lock);
    if (busy) {
        portEXIT_CRITICAL(&recorder_lock);
        return ESP_ERR_INVALID_STATE;
    }
    if (!ready) {
        portEXIT_CRITICAL(&recorder_lock);
        return ESP_ERR_NOT_FINISHED;
    }
    busy = true;
    release_requested = false;
    portEXIT_CRITICAL(&recorder_lock);
    if (xQueueSend(requests, &audio_id, 0) != pdTRUE) {
        portENTER_CRITICAL(&recorder_lock);
        busy = false;
        portEXIT_CRITICAL(&recorder_lock);
        return ESP_ERR_NO_MEM;
    }
    return ESP_OK;
}

void mic_recorder_stop(void)
{
    portENTER_CRITICAL(&recorder_lock);
    release_requested = true;
    portEXIT_CRITICAL(&recorder_lock);
}

static bool button_released(void)
{
    portENTER_CRITICAL(&recorder_lock);
    const bool released = release_requested;
    portEXIT_CRITICAL(&recorder_lock);
    return released;
}

static void feedback(unsigned int duration_ms)
{
    const esp_err_t result = vibration_apply(duration_ms, 100);
    if (result != ESP_OK) {
        ESP_LOGW(TAG, "Button vibration failed: %s", esp_err_to_name(result));
    }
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
    ESP_LOGI(TAG, "Ready: 16 kHz, max %d seconds, BCLK=%d WS=%d SD=%d channel=%d",
             AUDIO_MAX_SECONDS, CONFIG_WASD_MIC_BCLK_GPIO, CONFIG_WASD_MIC_WS_GPIO,
             CONFIG_WASD_MIC_DATA_GPIO, CONFIG_WASD_MIC_CHANNEL);
    for (;;) {
        if (!recording && xQueueReceive(requests, &audio_id, 0) == pdTRUE) {
            recording = true;
            collected = 0;
            capture_failed = false;
            initial_overruns = overrun_count();
            feedback(PRESS_PULSE_MS);
            mqtt_publish_recording(audio_id, "recording", NULL);
            ESP_LOGI(TAG, "Recording %016" PRIx64 " until BOOT release", audio_id);
        }
        if (!recording || !button_released()) {
            const bool collecting = recording && collected < AUDIO_MAX_SAMPLES && !capture_failed;
            size_t received = 0;
            const esp_err_t result = i2s_channel_read(channel, rx_buffer, sizeof(rx_buffer), &received, 100);
            if (result != ESP_OK || received % (2 * sizeof(int32_t)) != 0) {
                ESP_LOGW(TAG, "I2S read error: %s", esp_err_to_name(result));
                capture_failed |= collecting;
                if (result != ESP_OK && result != ESP_ERR_TIMEOUT) {
                    ESP_ERROR_CHECK(result);
                }
            }
            const size_t frames = received / (2 * sizeof(int32_t));
            if (warmup > 0) {
                warmup -= frames < warmup ? frames : warmup;
                if (warmup == 0) {
                    portENTER_CRITICAL(&recorder_lock);
                    ready = true;
                    portEXIT_CRITICAL(&recorder_lock);
                }
            } else if (collecting && !capture_failed) {
                for (size_t frame = 0; frame < frames && collected < AUDIO_MAX_SAMPLES; ++frame) {
                    // 32비트 슬롯의 상위 16비트를 signed PCM16으로 보존합니다.
                    pcm[collected++] = (int16_t)((uint32_t)rx_buffer[frame * 2 + CONFIG_WASD_MIC_CHANNEL] >> 16);
                }
                capture_failed = overrun_count() != initial_overruns;
                if (!capture_failed && collected == AUDIO_MAX_SAMPLES) {
                    ESP_LOGI(TAG, "Recording limit reached; release BOOT to send");
                }
            }
        }
        if (recording && button_released()) {
            // 해제 진동이 WAV 끝에 섞이지 않도록 수집을 끝낸 뒤 모터를 켭니다.
            ESP_ERROR_CHECK(i2s_channel_disable(channel));
            feedback(RELEASE_PULSE_MS);
            if (capture_failed) {
                mqtt_publish_recording(audio_id, "error", "capture_data_lost");
            } else if (collected == 0) {
                mqtt_publish_recording(audio_id, "error", "empty_recording");
            } else {
                mqtt_publish_recording(audio_id, "sending", NULL);
                const esp_err_t sent = mqtt_send_audio(audio_id, pcm, collected);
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
