#pragma once

#include <stdbool.h>
#include "esp_err.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"

#define BUTTON_LONG_TICKS 60

typedef struct {
    bool pressed;
    TickType_t duration_ticks;
    bool is_long;
} button_event_t;

esp_err_t boot_button_init(QueueHandle_t events);
