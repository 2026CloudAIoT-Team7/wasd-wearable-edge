#pragma once

#include "esp_err.h"

esp_err_t vibration_init(void);
esp_err_t vibration_apply(unsigned int duration_ms, unsigned int intensity);
esp_err_t vibration_apply_with_startup(unsigned int duration_ms, unsigned int intensity, unsigned int startup_ms);
esp_err_t vibration_stop(void);
