#include "mic_recorder.h"

#include <inttypes.h>
#include <stdbool.h>
#include "driver/gpio.h"
#include "driver/i2s_std.h"
#include "esp_attr.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_random.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "sdkconfig.h"
#include "vibration_mqtt.h"

enum { FRAMES_PER_READ = 160, WARMUP_BLOCKS = AUDIO_RATE_HZ / (2 * FRAMES_PER_READ) };

typedef struct {
    int16_t *pcm;
    size_t samples;
    uint64_t id;
    bool in_use;
    bool data_lost;
} recording_t;

static const char *TAG = "mic";
static portMUX_TYPE lock = portMUX_INITIALIZER_UNLOCKED;
static uint32_t dma_overruns;
static uint32_t overruns_at_press;
static uint64_t session;
static uint32_t sequence;
static recording_t slots[2];
static recording_t *capture;
static bool released;
static bool ready;
static QueueHandle_t uploads;

static bool IRAM_ATTR on_overrun(i2s_chan_handle_t rx, i2s_event_data_t *event, void *context)
{
    (void)rx;
    (void)event;
    (void)context;
    portENTER_CRITICAL_ISR(&lock);
    ++dma_overruns;
    portEXIT_CRITICAL_ISR(&lock);
    return false;
}

esp_err_t mic_recorder_press(void)
{
    esp_err_t result = ESP_ERR_INVALID_STATE;
    portENTER_CRITICAL(&lock);
    if (!ready) {
        result = ESP_ERR_NOT_FINISHED;
    } else if (!capture) {
        for (size_t i = 0; i < sizeof(slots) / sizeof(slots[0]); ++i) {
            if (slots[i].in_use) continue;
            capture = &slots[i];
            capture->in_use = true;
            capture->samples = 0;
            capture->data_lost = false;
            capture->id = session | ++sequence;
            overruns_at_press = dma_overruns;
            released = false;
            result = ESP_OK;
            break;
        }
    }
    portEXIT_CRITICAL(&lock);
    return result;
}

void mic_recorder_release(void)
{
    portENTER_CRITICAL(&lock);
    if (capture) released = true;
    portEXIT_CRITICAL(&lock);
}

static void upload_task(void *unused)
{
    (void)unused;
    for (;;) {
        recording_t *record;
        if (xQueueReceive(uploads, &record, portMAX_DELAY) != pdTRUE) continue;
        if (record->data_lost || !record->samples) {
            ESP_LOGW(TAG, "Recording %016" PRIx64 " discarded: %s", record->id,
                     record->data_lost ? "I2S data lost" : "empty recording");
        } else {
            const esp_err_t err = vibration_mqtt_send_recording(record->id, record->pcm, record->samples);
            ESP_LOGI(TAG, "Recording %016" PRIx64 ", %u samples: %s", record->id,
                     (unsigned)record->samples, esp_err_to_name(err));
        }
        portENTER_CRITICAL(&lock);
        record->in_use = false;
        portEXIT_CRITICAL(&lock);
    }
}

static void read_task(void *argument)
{
    const i2s_chan_handle_t rx = argument;
    int32_t stereo[FRAMES_PER_READ][2];
    unsigned warmup = WARMUP_BLOCKS;
    bool had_error = false;
    for (;;) {
        portENTER_CRITICAL(&lock);
        recording_t *before_read = capture;
        portEXIT_CRITICAL(&lock);
        size_t bytes = 0;
        const esp_err_t err = i2s_channel_read(rx, stereo, sizeof(stereo), &bytes, 100);
        const bool valid = err == ESP_OK && bytes == sizeof(stereo);

        portENTER_CRITICAL(&lock);
        recording_t *record = capture;
        const bool finished = record && released;
        const bool overrun = dma_overruns != overruns_at_press;
        // The reader owns this slot until it hands it to the uploader.
        if (finished) capture = NULL;
        if (warmup && valid && --warmup == 0) ready = true;
        portEXIT_CRITICAL(&lock);

        if (record && record->samples < AUDIO_MAX_SAMPLES) {
            if (overrun || (before_read == record && !valid)) record->data_lost = true;
            if (before_read == record && valid && !finished && !record->data_lost) {
                // L/R grounded selects the left slot, with the sample MSB first.
                for (size_t i = 0; i < FRAMES_PER_READ && record->samples < AUDIO_MAX_SAMPLES; ++i) {
                    record->pcm[record->samples++] = (int16_t)((uint32_t)stereo[i][0] >> 16);
                }
            }
        }
        if (finished) xQueueSend(uploads, &record, portMAX_DELAY);
        if (!valid) {
            if (!had_error) ESP_LOGW(TAG, "I2S read failed: %s (%u bytes)", esp_err_to_name(err), (unsigned)bytes);
            vTaskDelay(pdMS_TO_TICKS(100));
        }
        had_error = !valid;
    }
}

esp_err_t mic_recorder_start(void)
{
    if (uploads) return ESP_ERR_INVALID_STATE;
    const size_t slot_count = sizeof(slots) / sizeof(slots[0]);
    int16_t *pcm = heap_caps_malloc(slot_count * AUDIO_MAX_SAMPLES * sizeof(*pcm),
                                    MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (!pcm) return ESP_ERR_NO_MEM;
    for (size_t i = 0; i < slot_count; ++i) slots[i].pcm = pcm + i * AUDIO_MAX_SAMPLES;
    session = (uint64_t)esp_random() << 32;
    esp_err_t err = ESP_ERR_NO_MEM;
    i2s_chan_handle_t rx = NULL;
    TaskHandle_t uploader = NULL;
    bool enabled = false;
    uploads = xQueueCreate(slot_count, sizeof(recording_t *));
    if (!uploads) goto fail;

    // The I2S driver owns its internal DMA descriptors and receive buffers.
    i2s_chan_config_t channel = I2S_CHANNEL_DEFAULT_CONFIG(I2S_NUM_0, I2S_ROLE_MASTER);
    channel.dma_frame_num = FRAMES_PER_READ;
    err = i2s_new_channel(&channel, NULL, &rx);
    if (err != ESP_OK) goto fail;
    const i2s_std_config_t config = {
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
    err = i2s_channel_init_std_mode(rx, &config);
    if (err != ESP_OK) goto fail;
    err = gpio_set_pull_mode(config.gpio_cfg.din, GPIO_PULLDOWN_ONLY);
    if (err != ESP_OK) goto fail;
    const i2s_event_callbacks_t callbacks = {.on_recv_q_ovf = on_overrun};
    err = i2s_channel_register_event_callback(rx, &callbacks, NULL);
    if (err != ESP_OK) goto fail;
    err = i2s_channel_enable(rx);
    if (err != ESP_OK) goto fail;
    enabled = true;
    err = ESP_ERR_NO_MEM;
    if (xTaskCreate(upload_task, "mic_upload", 6144, NULL, 3, &uploader) != pdPASS) goto fail;
    if (xTaskCreate(read_task, "mic_read", 4096, rx, 5, NULL) != pdPASS) goto fail;
    ESP_LOGI(TAG, "I2S microphone at %d Hz, up to %d seconds per press", AUDIO_RATE_HZ, AUDIO_MAX_SECONDS);
    return ESP_OK;

fail:
    if (uploader) vTaskDelete(uploader);
    if (enabled) i2s_channel_disable(rx);
    if (rx) i2s_del_channel(rx);
    if (uploads) vQueueDelete(uploads);
    uploads = NULL;
    heap_caps_free(pcm);
    return err;
}
