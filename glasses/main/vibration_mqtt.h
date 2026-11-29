#pragma once

#include "esp_err.h"
#include "sdkconfig.h"
#include <stddef.h>
#include <stdint.h>

#define AUDIO_RATE_HZ 16000
#define AUDIO_MAX_SECONDS 5
#define AUDIO_MAX_SAMPLES (AUDIO_RATE_HZ * AUDIO_MAX_SECONDS)

#if CONFIG_WASD_VIBRATION_MQTT
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"

esp_err_t vibration_mqtt_start(EventGroupHandle_t wifi_ready, EventBits_t have_ip);
#endif

esp_err_t vibration_mqtt_send_recording(uint64_t id, const int16_t *pcm, size_t samples);
esp_err_t vibration_mqtt_local_pulse(unsigned int duration_ms, unsigned int intensity);
