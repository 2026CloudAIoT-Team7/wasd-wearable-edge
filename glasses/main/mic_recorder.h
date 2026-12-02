#pragma once

#include "esp_err.h"

esp_err_t mic_recorder_start(void);
// Returns ESP_ERR_NOT_FINISHED while the microphone is warming up.
esp_err_t mic_recorder_press(void);
void mic_recorder_release(void);
