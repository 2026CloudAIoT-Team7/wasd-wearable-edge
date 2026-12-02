#include "wifi_setup.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "esp_check.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_random.h"
#include "esp_srp.h"
#include "freertos/event_groups.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "protocomm.h"
#include "protocomm_ble.h"
#include "protocomm_security2.h"

#define RESULT_READ_BIT BIT0

static const char *TAG = "wifi_setup";
static const char setup_user[] = "wasd";
static const char setup_code_key[] = "ble_code";
static QueueHandle_t requests;
static SemaphoreHandle_t lock;
static EventGroupHandle_t responses;
static protocomm_t *service;
static protocomm_security2_params_t security;
static wifi_credentials_t staged;
static bool accepting;
static wifi_prov_config_get_data_t status;

static esp_err_t set_credentials(const wifi_prov_config_set_data_t *data, wifi_prov_ctx_t **ctx)
{
    (void)ctx;
    const size_t length = strnlen(data->password, sizeof(data->password));
    if (!data->ssid[0] || (length != 0 && length < 8)) return ESP_ERR_INVALID_ARG;

    xSemaphoreTake(lock, portMAX_DELAY);
    const bool accepted = accepting;
    if (accepted) {
        memcpy(staged.ssid, data->ssid, sizeof(staged.ssid));
        memcpy(staged.password, data->password, sizeof(staged.password));
    }
    xSemaphoreGive(lock);
    return accepted ? ESP_OK : ESP_ERR_INVALID_STATE;
}

static esp_err_t apply_credentials(wifi_prov_ctx_t **ctx)
{
    (void)ctx;
    xSemaphoreTake(lock, portMAX_DELAY);
    const bool accepted = accepting && staged.ssid[0] &&
                          xQueueSend(requests, &staged, 0) == pdTRUE;
    if (accepted) {
        accepting = false;
        memset(&staged, 0, sizeof(staged));
        status = (wifi_prov_config_get_data_t) {
            .wifi_state = WIFI_PROV_STA_CONNECTING,
            .connecting_info.attempts_remaining = 1,
        };
    }
    xSemaphoreGive(lock);
    return accepted ? ESP_OK : ESP_ERR_INVALID_STATE;
}

static esp_err_t get_status(wifi_prov_config_get_data_t *result, wifi_prov_ctx_t **ctx)
{
    (void)ctx;
    xSemaphoreTake(lock, portMAX_DELAY);
    *result = status;
    xSemaphoreGive(lock);
    if (result->wifi_state == WIFI_PROV_STA_CONNECTED) {
        xEventGroupSetBits(responses, RESULT_READ_BIT);
    }
    return ESP_OK;
}

static wifi_prov_config_handlers_t handlers = {
    .set_config_handler = set_credentials,
    .apply_config_handler = apply_credentials,
    .get_status_handler = get_status,
};

static esp_err_t prepare_security(nvs_handle_t settings)
{
    if (security.verifier) return ESP_OK;

    char code[33];
    size_t size = sizeof(code);
    esp_err_t result = nvs_get_str(settings, setup_code_key, code, &size);
    if (result == ESP_ERR_NVS_NOT_FOUND) {
        uint8_t random[16];
        esp_fill_random(random, sizeof(random));
        for (size_t i = 0; i < sizeof(random); ++i) {
            snprintf(code + 2 * i, 3, "%02x", random[i]);
        }
        ESP_RETURN_ON_ERROR(nvs_set_str(settings, setup_code_key, code), TAG, "Cannot store BLE code");
        result = nvs_commit(settings);
    }
    ESP_RETURN_ON_ERROR(result, TAG, "Cannot load BLE code");

    char *salt = NULL;
    char *verifier = NULL;
    int verifier_len = 0;
    const int salt_len = 16;
    result = esp_srp_gen_salt_verifier(setup_user, strlen(setup_user), code, strlen(code),
                                       &salt, salt_len, &verifier, &verifier_len);
    if (result == ESP_OK) {
        security = (protocomm_security2_params_t) {
            .salt = salt,
            .salt_len = salt_len,
            .verifier = verifier,
            .verifier_len = verifier_len,
        };
        ESP_LOGI(TAG, "BLE setup username: %s, setup code: %s", setup_user, code);
    }
    memset(code, 0, sizeof(code));
    return result;
}

esp_err_t wifi_setup_init(void)
{
    requests = xQueueCreate(1, sizeof(wifi_credentials_t));
    lock = xSemaphoreCreateMutex();
    responses = xEventGroupCreate();
    return requests && lock && responses ? ESP_OK : ESP_ERR_NO_MEM;
}

esp_err_t wifi_setup_start(nvs_handle_t settings)
{
    if (service) return ESP_OK;
    ESP_RETURN_ON_ERROR(prepare_security(settings), TAG, "BLE security setup failed");

    static protocomm_ble_name_uuid_t endpoints[] = {
        {"prov-session", 0xff51},
        {"prov-config", 0xff52},
        {"proto-ver", 0xff53},
    };
    protocomm_ble_config_t config = {
        .service_uuid = {
            0x07, 0xed, 0x9b, 0x2d, 0x0f, 0x06, 0x7c, 0x87,
            0x9b, 0x43, 0x43, 0x6b, 0x4d, 0x24, 0x75, 0x17,
        },
        .nu_lookup = endpoints,
        .nu_lookup_count = sizeof(endpoints) / sizeof(endpoints[0]),
    };
    uint8_t mac[6];
    ESP_RETURN_ON_ERROR(esp_read_mac(mac, ESP_MAC_BT), TAG, "Cannot read Bluetooth address");
    snprintf(config.device_name, sizeof(config.device_name), "PROV_WASD_%02X%02X%02X",
             mac[3], mac[4], mac[5]);

    protocomm_t *next = protocomm_new();
    if (!next) return ESP_ERR_NO_MEM;
    char version[80];
    snprintf(version, sizeof(version), "{\"prov\":{\"ver\":\"v1.1\",\"sec_ver\":2,"
             "\"sec_patch_ver\":%u,\"cap\":[]}}", protocomm_security2.patch_ver);
    esp_err_t result = protocomm_set_version(next, "proto-ver", version);
    if (result == ESP_OK) result = protocomm_set_security(next, "prov-session", &protocomm_security2, &security);
    if (result == ESP_OK) result = protocomm_add_endpoint(next, "prov-config", wifi_prov_config_data_handler, &handlers);
    if (result == ESP_OK) {
        wifi_setup_report_failure(WIFI_PROV_STA_AP_NOT_FOUND);
        result = protocomm_ble_start(next, &config);
    }
    if (result != ESP_OK) {
        protocomm_delete(next);
        return result;
    }
    service = next;
    ESP_LOGI(TAG, "BLE Wi-Fi setup on: %s", config.device_name);
    return ESP_OK;
}

void wifi_setup_stop(void)
{
    if (!service) return;

    const esp_err_t result = protocomm_ble_stop(service);
    if (result != ESP_OK) ESP_LOGE(TAG, "BLE shutdown failed: %s", esp_err_to_name(result));
    protocomm_delete(service);
    service = NULL;
    if (result == ESP_OK) ESP_LOGI(TAG, "BLE Wi-Fi setup off");
}

bool wifi_setup_take(wifi_credentials_t *credentials, TickType_t wait)
{
    return xQueueReceive(requests, credentials, wait) == pdTRUE;
}

bool wifi_setup_has_request(void)
{
    return uxQueueMessagesWaiting(requests) != 0;
}

bool wifi_setup_finish(wifi_credentials_t *queued)
{
    xSemaphoreTake(lock, portMAX_DELAY);
    accepting = false;
    memset(&staged, 0, sizeof(staged));
    const bool pending = wifi_setup_take(queued, 0);
    xSemaphoreGive(lock);
    return pending;
}

void wifi_setup_report_failure(wifi_prov_sta_fail_reason_t reason)
{
    xSemaphoreTake(lock, portMAX_DELAY);
    accepting = true;
    status = (wifi_prov_config_get_data_t) {
        .wifi_state = WIFI_PROV_STA_DISCONNECTED,
        .fail_reason = reason,
    };
    xSemaphoreGive(lock);
}

void wifi_setup_report_success(const wifi_prov_sta_conn_info_t *connection)
{
    xEventGroupClearBits(responses, RESULT_READ_BIT);
    xSemaphoreTake(lock, portMAX_DELAY);
    status = (wifi_prov_config_get_data_t) {
        .wifi_state = WIFI_PROV_STA_CONNECTED,
        .conn_info = *connection,
    };
    xSemaphoreGive(lock);
}

void wifi_setup_wait_for_result_read(void)
{
    const EventBits_t result = xEventGroupWaitBits(responses, RESULT_READ_BIT, pdTRUE, pdTRUE,
                                                  pdMS_TO_TICKS(4000));
    // Leave time for the final status response to be read over GATT.
    if (result & RESULT_READ_BIT) vTaskDelay(pdMS_TO_TICKS(500));
}
