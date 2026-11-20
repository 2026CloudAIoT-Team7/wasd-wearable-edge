#include "boot_button.h"

#include "sdkconfig.h"
#include "driver/gpio.h"
#include "esp_log.h"
#include "freertos/task.h"

static const char *TAG = "boot_button";

static void button_task(void *argument)
{
    QueueHandle_t events = argument;
    const TickType_t debounce_ticks = pdMS_TO_TICKS(30) ? pdMS_TO_TICKS(30) : 1;
    int stable = gpio_get_level(CONFIG_WASD_BOOT_GPIO);
    int candidate = stable;
    bool armed = stable == 1;
    bool pressed = false;
    TickType_t changed_at = xTaskGetTickCount();
    TickType_t pressed_at = 0;

    for (;;) {
        const TickType_t now = xTaskGetTickCount();
        const int level = gpio_get_level(CONFIG_WASD_BOOT_GPIO);
        if (level != candidate) {
            candidate = level;
            changed_at = now;
        }
        if (candidate != stable && (TickType_t)(now - changed_at) >= debounce_ticks) {
            stable = candidate;
            if (stable == 0 && armed) {
                pressed_at = changed_at;
                pressed = true;
            } else if (stable == 1) {
                if (pressed) {
                    const TickType_t elapsed = changed_at - pressed_at;
                    const button_event_t event = {
                        .duration_ticks = elapsed,
                        .is_long = elapsed >= BUTTON_LONG_TICKS,
                    };
                    if (xQueueSend(events, &event, 0) != pdTRUE) {
                        ESP_LOGW(TAG, "Button event queue full");
                    }
                }
                pressed = false;
                armed = true;
            }
        }
        vTaskDelay(pdMS_TO_TICKS(10) ? pdMS_TO_TICKS(10) : 1);
    }
}

esp_err_t boot_button_init(QueueHandle_t events)
{
    const gpio_config_t config = {
        .pin_bit_mask = 1ULL << CONFIG_WASD_BOOT_GPIO,
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_ENABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_DISABLE,
    };
    esp_err_t result = gpio_config(&config);
    if (result != ESP_OK) {
        return result;
    }
    return xTaskCreate(button_task, "boot_button", 3072, events, 8, NULL) == pdPASS
               ? ESP_OK : ESP_ERR_NO_MEM;
}
