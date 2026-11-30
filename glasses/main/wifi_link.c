#include "wifi_link.h"

#include <stdatomic.h>
#include <string.h>

#include "config.h"
#include "esp_check.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_wifi.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "lwip/inet.h"
#include "nvs_flash.h"
#include "wifi_setup.h"

enum {
    RETRY_MS = 3000,
    CONNECT_TIMEOUT_MS = 15000,
    DISCONNECT_TIMEOUT_MS = 1000,
    SETUP_POLL_MS = 200,
};

typedef struct {
    esp_netif_ip_info_t ip;
    uint8_t disconnect_reason;
} station_event_t;

static const char *TAG = "wifi_link";
static const char wifi_key[] = "wifi_ok";
static EventGroupHandle_t link_events;
static QueueHandle_t station_events;
static nvs_handle_t settings;
static uint32_t fixed_receiver;
static _Atomic uint32_t receiver;

EventGroupHandle_t wifi_link_events(void)
{
    return link_events;
}

uint32_t wifi_link_receiver_ipv4(void)
{
    return atomic_load(&receiver);
}

static void wifi_event(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    (void)arg;
    (void)id;
    station_event_t event = {0};
    if (base == WIFI_EVENT) {
        const wifi_event_sta_disconnected_t *disconnected = data;
        event.disconnect_reason = disconnected->reason;
        xEventGroupClearBits(link_events, WIFI_LINK_CONNECTED_BIT);
    } else {
        const ip_event_got_ip_t *connected = data;
        event.ip = connected->ip_info;
    }
    xQueueOverwrite(station_events, &event);
}

static void disconnect_station(void)
{
    if (esp_wifi_disconnect() != ESP_OK) return;

    TimeOut_t started;
    vTaskSetTimeOutState(&started);
    TickType_t remaining = pdMS_TO_TICKS(DISCONNECT_TIMEOUT_MS);
    station_event_t event;
    do {
        if (xQueueReceive(station_events, &event, remaining) != pdTRUE || !event.ip.ip.addr) return;
    } while (!xTaskCheckForTimeOut(&started, &remaining));
}

static station_event_t connect_station(const wifi_credentials_t *credentials, bool replacing)
{
    wifi_config_t config = {0};
    memcpy(config.sta.ssid, credentials->ssid, sizeof(config.sta.ssid));
    memcpy(config.sta.password, credentials->password, sizeof(config.sta.password));

    xQueueReset(station_events);
    esp_err_t result = esp_wifi_set_config(WIFI_IF_STA, &config);
    if (result == ESP_OK) result = esp_wifi_connect();
    if (result != ESP_OK) {
        ESP_LOGW(TAG, "Cannot start Wi-Fi connection: %s", esp_err_to_name(result));
        return (station_event_t){0};
    }

    TimeOut_t started;
    vTaskSetTimeOutState(&started);
    TickType_t remaining = pdMS_TO_TICKS(CONNECT_TIMEOUT_MS);
    const TickType_t poll = pdMS_TO_TICKS(SETUP_POLL_MS);
    station_event_t event;
    do {
        const TickType_t wait = !replacing && remaining > poll ? poll : remaining;
        if (xQueueReceive(station_events, &event, wait) == pdTRUE) return event;
        if (!replacing && wifi_setup_has_request()) {
            disconnect_station();
            return (station_event_t){0};
        }
    } while (!xTaskCheckForTimeOut(&started, &remaining));
    ESP_LOGW(TAG, "Wi-Fi did not obtain an IPv4 address");
    disconnect_station();
    return (station_event_t){0};
}

static wifi_prov_sta_fail_reason_t provisioning_failure(uint8_t reason)
{
    switch (reason) {
    case WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_AUTH_FAIL:
    case WIFI_REASON_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_MIC_FAILURE:
        return WIFI_PROV_STA_AUTH_ERROR;
    default:
        return WIFI_PROV_STA_AP_NOT_FOUND;
    }
}

static void save_credentials(const wifi_credentials_t *credentials)
{
    esp_err_t result = nvs_set_blob(settings, wifi_key, credentials, sizeof(*credentials));
    if (result == ESP_OK) result = nvs_commit(settings);
    if (result == ESP_OK) ESP_LOGI(TAG, "Wi-Fi credentials saved");
    else ESP_LOGE(TAG, "Cannot save Wi-Fi credentials: %s", esp_err_to_name(result));
}

static void publish_link(const esp_netif_ip_info_t *ip)
{
    const esp_ip4_addr_t destination = {.addr = fixed_receiver ? fixed_receiver : ip->gw.addr};
    atomic_store(&receiver, destination.addr);
    ESP_LOGI(TAG, "Wi-Fi connected, ESP32 IP: " IPSTR ", receiver: " IPSTR,
             IP2STR(&ip->ip), IP2STR(&destination));
    if (!destination.addr) ESP_LOGW(TAG, "DHCP did not provide a receiver gateway");
    xEventGroupSetBits(link_events, WIFI_LINK_CONNECTED_BIT);
}

static void finish_setup(const station_event_t *event, bool provisioned)
{
    if (provisioned) {
        wifi_prov_sta_conn_info_t info = {0};
        esp_ip4addr_ntoa(&event->ip.ip, info.ip_addr, sizeof(info.ip_addr));
        wifi_ap_record_t ap;
        if (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) {
            memcpy(info.ssid, ap.ssid, sizeof(info.ssid));
            memcpy(info.bssid, ap.bssid, sizeof(info.bssid));
            info.channel = ap.primary;
            info.auth_mode = ap.authmode;
        }
        wifi_setup_report_success(&info);
        wifi_setup_wait_for_result_read();
    }
    wifi_setup_stop();
}

static void wifi_task(void *arg)
{
    (void)arg;
    wifi_credentials_t saved = {0};
    size_t length = sizeof(saved);
    const esp_err_t loaded = nvs_get_blob(settings, wifi_key, &saved, &length);
    if (loaded != ESP_OK || length != sizeof(saved)) {
        memset(&saved, 0, sizeof(saved));
        if (loaded != ESP_ERR_NVS_NOT_FOUND) {
            ESP_LOGW(TAG, "Stored Wi-Fi credentials unavailable: %s", esp_err_to_name(loaded));
        }
    }

    wifi_credentials_t candidate;
    bool have_candidate = false;
    bool offline_setup = !saved.ssid[0];
    for (;;) {
        if (offline_setup) {
            ESP_ERROR_CHECK_WITHOUT_ABORT(wifi_setup_start(settings));
            if (!have_candidate) {
                have_candidate = wifi_setup_take(&candidate, pdMS_TO_TICKS(RETRY_MS));
            }
        }
        if (!have_candidate && !saved.ssid[0]) continue;

        station_event_t event = connect_station(have_candidate ? &candidate : &saved, have_candidate);
        if (!event.ip.ip.addr) {
            if (!wifi_setup_has_request()) {
                ESP_LOGW(TAG, "Wi-Fi connection failed (reason %u)", event.disconnect_reason);
            }
            if (have_candidate) wifi_setup_report_failure(provisioning_failure(event.disconnect_reason));
            have_candidate = false;
            offline_setup = true;
            continue;
        }

        // Give an already accepted BLE request priority over a simultaneous old-network recovery.
        wifi_credentials_t queued;
        if (wifi_setup_finish(&queued)) {
            disconnect_station();
            candidate = queued;
            have_candidate = true;
            continue;
        }

        if (have_candidate && memcmp(&candidate, &saved, sizeof(saved)) != 0) {
            saved = candidate;
            save_credentials(&saved);
        }
        finish_setup(&event, have_candidate);
        wifi_ap_record_t ap;
        if (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) publish_link(&event.ip);
        have_candidate = false;

        do {
            xQueueReceive(station_events, &event, portMAX_DELAY);
            if (event.ip.ip.addr) publish_link(&event.ip);
        } while (event.ip.ip.addr);
        xEventGroupClearBits(link_events, WIFI_LINK_CONNECTED_BIT);
        ESP_LOGW(TAG, "Wi-Fi disconnected (reason %u), restarting BLE and retrying", event.disconnect_reason);
        offline_setup = true;
    }
}

esp_err_t wifi_link_start(void)
{
#if !CONFIG_WASD_RECEIVER_USE_GATEWAY
    struct in_addr address;
    ESP_RETURN_ON_FALSE(inet_pton(AF_INET, RECEIVER_IP, &address) == 1 && address.s_addr,
                        ESP_ERR_INVALID_ARG, TAG, "Invalid receiver IPv4 in WASD Camera Configuration");
    fixed_receiver = address.s_addr;
#endif

    ESP_RETURN_ON_ERROR(nvs_flash_init(), TAG, "Cannot initialize NVS");
    ESP_RETURN_ON_ERROR(nvs_open("wasd_wifi", NVS_READWRITE, &settings), TAG, "Cannot open Wi-Fi settings");
    link_events = xEventGroupCreate();
    station_events = xQueueCreate(1, sizeof(station_event_t));
    ESP_RETURN_ON_FALSE(link_events && station_events, ESP_ERR_NO_MEM, TAG, "Cannot allocate Wi-Fi events");
    ESP_RETURN_ON_ERROR(wifi_setup_init(), TAG, "Cannot allocate BLE setup state");

    ESP_RETURN_ON_ERROR(esp_netif_init(), TAG, "Cannot initialize TCP/IP");
    ESP_RETURN_ON_ERROR(esp_event_loop_create_default(), TAG, "Cannot create event loop");
    ESP_RETURN_ON_FALSE(esp_netif_create_default_wifi_sta(), ESP_ERR_NO_MEM, TAG, "Cannot create Wi-Fi station");
    wifi_init_config_t config = WIFI_INIT_CONFIG_DEFAULT();
    ESP_RETURN_ON_ERROR(esp_wifi_init(&config), TAG, "Cannot initialize Wi-Fi");
    ESP_RETURN_ON_ERROR(esp_wifi_set_storage(WIFI_STORAGE_RAM), TAG, "Cannot set Wi-Fi storage");
    ESP_RETURN_ON_ERROR(esp_event_handler_register(WIFI_EVENT, WIFI_EVENT_STA_DISCONNECTED, wifi_event, NULL),
                        TAG, "Cannot register Wi-Fi disconnect handler");
    ESP_RETURN_ON_ERROR(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, wifi_event, NULL),
                        TAG, "Cannot register Wi-Fi IPv4 handler");
    ESP_RETURN_ON_ERROR(esp_wifi_set_mode(WIFI_MODE_STA), TAG, "Cannot set station mode");
    ESP_RETURN_ON_ERROR(esp_wifi_start(), TAG, "Cannot start Wi-Fi station");
    ESP_RETURN_ON_ERROR(esp_wifi_set_ps(WIFI_PS_NONE), TAG, "Cannot configure Wi-Fi power save");
    return xTaskCreate(wifi_task, "wasd_wifi", 6144, NULL, 4, NULL) == pdPASS ? ESP_OK : ESP_ERR_NO_MEM;
}
