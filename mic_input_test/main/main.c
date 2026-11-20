#include <inttypes.h>

#include "sdkconfig.h"
#include "boot_button.h"
#include "mic_recorder.h"
#include "mqtt_transport.h"
#include "esp_check.h"
#include "esp_log.h"
#include "esp_random.h"
#include "freertos/task.h"

static const char *TAG = "wasd_device";

void app_main(void)
{
    const esp_err_t network_result = mqtt_transport_init();
    if (network_result == ESP_ERR_INVALID_ARG) {
        ESP_LOGE(TAG, "Run idf.py menuconfig -> WASD MQTT device, then rebuild and flash.");
        return;
    }
    ESP_ERROR_CHECK(network_result);
    ESP_ERROR_CHECK(mic_recorder_init());
    QueueHandle_t buttons = xQueueCreate(8, sizeof(button_event_t));
    if (!buttons) {
        ESP_LOGE(TAG, "Cannot allocate button queue");
        return;
    }
    ESP_ERROR_CHECK(boot_button_init(buttons));

    // 부팅 nonce + 증가 번호로 재전송된 이벤트를 식별합니다.
    const uint64_t session = (uint64_t)esp_random() << 32;
    uint32_t sequence = 0;
    ESP_LOGI(TAG, "BOOT: short < %d ticks; long >= %d ticks; tick_hz=%d",
             BUTTON_LONG_TICKS, BUTTON_LONG_TICKS, CONFIG_FREERTOS_HZ);
    for (;;) {
        button_event_t event;
        if (xQueueReceive(buttons, &event, portMAX_DELAY) != pdTRUE) {
            continue;
        }
        const uint64_t event_id = session | ++sequence;
        bool accepted = true;
        const char *reason = NULL;
        if (!mqtt_transport_connected()) {
            accepted = false;
            reason = "mqtt_disconnected";
        } else if (!event.is_long && mic_recorder_request(event_id) != ESP_OK) {
            accepted = false;
            reason = "recorder_busy";
        }
        ESP_LOGI(TAG, "BOOT %s: ticks=%lu, accepted=%d%s%s",
                 event.is_long ? "long" : "short", (unsigned long)event.duration_ticks,
                 accepted, reason ? ", reason=" : "", reason ? reason : "");
        mqtt_publish_button(&event, event_id, accepted, reason);
    }
}
