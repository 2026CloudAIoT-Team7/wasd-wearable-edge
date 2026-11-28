#pragma once

#include <stdint.h>
#include "esp_err.h"

esp_err_t mic_recorder_init(void);
esp_err_t mic_recorder_start(uint64_t audio_id);
void mic_recorder_stop(void);
