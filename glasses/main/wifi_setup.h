#pragma once

#include <stdbool.h>
#include <stdint.h>

#include "esp_err.h"
#include "freertos/FreeRTOS.h"
#include "nvs.h"
#include "wifi_provisioning/wifi_config.h"

typedef struct {
    uint8_t ssid[32];
    uint8_t password[64];
} wifi_credentials_t;

esp_err_t wifi_setup_init(void);
esp_err_t wifi_setup_start(nvs_handle_t settings);
void wifi_setup_stop(void);
bool wifi_setup_take(wifi_credentials_t *credentials, TickType_t wait);
bool wifi_setup_has_request(void);
bool wifi_setup_finish(wifi_credentials_t *queued);
void wifi_setup_report_failure(wifi_prov_sta_fail_reason_t reason);
void wifi_setup_report_success(const wifi_prov_sta_conn_info_t *connection);
void wifi_setup_wait_for_result_read(void);
