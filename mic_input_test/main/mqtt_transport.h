#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "esp_err.h"
#include "boot_button.h"

#define AUDIO_RATE_HZ       16000
#define AUDIO_MAX_SECONDS   5
#define AUDIO_MAX_SAMPLES   (AUDIO_RATE_HZ * AUDIO_MAX_SECONDS)
#define AUDIO_CHUNK_BYTES   4096

esp_err_t mqtt_transport_init(void);
bool mqtt_transport_connected(void);
void mqtt_publish_button(const button_event_t *event, uint64_t event_id,
                         bool accepted, const char *reason);
void mqtt_publish_recording(uint64_t audio_id, const char *state, const char *reason);
esp_err_t mqtt_send_audio(uint64_t audio_id, const int16_t *pcm, size_t samples);
