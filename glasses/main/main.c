#include <stdio.h>
#include "driver/gpio.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

#define BUTTON_PIN GPIO_NUM_0  // BOOT 버튼

void app_main(void)
{
    gpio_config_t config = {
        .pin_bit_mask = 1ULL << BUTTON_PIN,
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_ENABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_DISABLE,
    };
    gpio_config(&config);

    int previous = 1;
    TickType_t pressed_tick = 0;

    while (1) {
        int current = gpio_get_level(BUTTON_PIN);
        TickType_t now = xTaskGetTickCount();

        if (previous == 1 && current == 0) {
            pressed_tick = now;
            printf("버튼 눌림\n");
        }

        if (previous == 0 && current == 1) {
            TickType_t duration = now - pressed_tick;

            printf("시작 Tick: %lu, 지속 Tick: %lu, 마지막 Tick: %lu\n",
                   (unsigned long)pressed_tick,
                   (unsigned long)duration,
                   (unsigned long)now);
            if ((unsigned long)duration >= 70) {
                printf("long\n");
            } else {
                printf("short\n");
            }
        }

        previous = current;
        vTaskDelay(pdMS_TO_TICKS(20));
    }
}