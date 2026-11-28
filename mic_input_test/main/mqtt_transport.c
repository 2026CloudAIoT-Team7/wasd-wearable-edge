#include "mqtt_transport.h"
#include "vibration.h"

#include <ctype.h>
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "sdkconfig.h"
#include "cJSON.h"
#include "esp_check.h"
#include "esp_crc.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_netif.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "mqtt_client.h"
#include "nvs_flash.h"
#include "freertos/event_groups.h"
#include "freertos/queue.h"
#include "freertos/task.h"

#define MQTT_CONNECTED BIT0
#define TOPIC_SIZE 96
#define PUBACK_TIMEOUT_MS 5000
#define RECEIPT_TIMEOUT_MS 10000
#define AUDIO_ATTEMPTS 3
#define COMMAND_SIZE 1024

typedef struct {
    uint64_t audio_id;
    bool ok;
} audio_ack_t;

typedef struct {
    char request_id[49];
    uint16_t duration_ms;
    uint8_t intensity;
    bool applied;
} vibration_command_t;

static const char *TAG = "wasd_mqtt";
static esp_mqtt_client_handle_t client;
static EventGroupHandle_t connection;
static QueueHandle_t published_ids;
static QueueHandle_t audio_acks;
static char device_id[33];
static char root[64];
static char status_topic[TOPIC_SIZE];
static char ack_topic[TOPIC_SIZE];
static char vibration_topic[TOPIC_SIZE];
static char command_data[COMMAND_SIZE + 1];
static int command_kind;
static int command_received;
static int command_total;
static vibration_command_t vibration_history[8];
static unsigned int vibration_id_cursor;
// 한 번에 한 녹음만 전송하므로 패킷 버퍼를 공유할 수 있습니다.
static uint8_t audio_packet[16 + AUDIO_CHUNK_BYTES];

bool mqtt_transport_connected(void)
{
    return connection && (xEventGroupGetBits(connection) & MQTT_CONNECTED) != 0;
}

static void topic_for(char *topic, const char *suffix)
{
    snprintf(topic, TOPIC_SIZE, "%s/%s", root, suffix);
}

static cJSON *new_object(void)
{
    cJSON *object = cJSON_CreateObject();
    if (object) {
        cJSON_AddNumberToObject(object, "v", 1);
        cJSON_AddNumberToObject(object, "uptime_ms", esp_timer_get_time() / 1000);
    }
    return object;
}

static esp_err_t publish_object(const char *suffix, cJSON *object, bool retain)
{
    if (!object) {
        return ESP_ERR_NO_MEM;
    }
    char *text = cJSON_PrintUnformatted(object);
    cJSON_Delete(object);
    if (!text) {
        return ESP_ERR_NO_MEM;
    }
    char topic[TOPIC_SIZE];
    topic_for(topic, suffix);
    const int id = mqtt_transport_connected()
                       ? esp_mqtt_client_enqueue(client, topic, text, (int)strlen(text), 1, retain, true)
                       : -1;
    cJSON_free(text);
    if (id < 0) {
        ESP_LOGW(TAG, "Cannot queue %s (offline or outbox full)", topic);
    }
    return id >= 0 ? ESP_OK : ESP_FAIL;
}

void mqtt_publish_button(const button_event_t *event, uint64_t event_id,
                         bool accepted, const char *reason)
{
    cJSON *object = new_object();
    if (!object) {
        return;
    }
    char id[17];
    snprintf(id, sizeof(id), "%016" PRIx64, event_id);
    cJSON_AddStringToObject(object, "event_id", id);
    cJSON_AddStringToObject(object, "kind", event->is_long ? "long" : "short");
    cJSON_AddNumberToObject(object, "duration_ticks", event->duration_ticks);
    cJSON_AddNumberToObject(object, "threshold_ticks", BUTTON_LONG_TICKS);
    cJSON_AddNumberToObject(object, "tick_hz", CONFIG_FREERTOS_HZ);
    cJSON_AddBoolToObject(object, "accepted", accepted);
    if (accepted) {
        cJSON_AddStringToObject(object, "audio_id", id);
    } else {
        cJSON_AddNullToObject(object, "audio_id");
    }
    if (reason) {
        cJSON_AddStringToObject(object, "reason", reason);
    }
    publish_object("events/button", object, false);
}

void mqtt_publish_recording(uint64_t audio_id, const char *state, const char *reason)
{
    cJSON *object = new_object();
    if (!object) {
        return;
    }
    char id[17];
    snprintf(id, sizeof(id), "%016" PRIx64, audio_id);
    cJSON_AddStringToObject(object, "audio_id", id);
    cJSON_AddStringToObject(object, "state", state);
    if (reason) {
        cJSON_AddStringToObject(object, "reason", reason);
    }
    publish_object("events/recording", object, false);
}

static bool parse_id(const cJSON *value, uint64_t *id)
{
    if (!cJSON_IsString(value) || strlen(value->valuestring) != 16) {
        return false;
    }
    for (int i = 0; i < 16; ++i) {
        if (!isxdigit((unsigned char)value->valuestring[i])) {
            return false;
        }
    }
    *id = strtoull(value->valuestring, NULL, 16);
    return true;
}

static bool safe_name(const char *text, size_t maximum)
{
    const size_t length = strlen(text);
    if (!length || length > maximum) {
        return false;
    }
    for (size_t i = 0; i < length; ++i) {
        const unsigned char ch = (unsigned char)text[i];
        if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') ||
              (ch >= '0' && ch <= '9') || ch == '-' || ch == '_')) {
            return false;
        }
    }
    return true;
}

static void handle_vibration(const cJSON *object)
{
    const cJSON *request = cJSON_GetObjectItemCaseSensitive(object, "request_id");
    const cJSON *duration = cJSON_GetObjectItemCaseSensitive(object, "duration_ms");
    const cJSON *intensity = cJSON_GetObjectItemCaseSensitive(object, "intensity");
    if (!cJSON_IsString(request) || !safe_name(request->valuestring, 48)) {
        ESP_LOGW(TAG, "Rejected vibration command with invalid request_id");
        return;
    }
    const bool valid_parameters = cJSON_IsNumber(duration) && duration->valuedouble == duration->valueint &&
                                  duration->valueint >= 1 && duration->valueint <= 10000 &&
                                  cJSON_IsNumber(intensity) && intensity->valuedouble == intensity->valueint &&
                                  intensity->valueint >= 0 && intensity->valueint <= 100;
    bool duplicate = false;
    const char *reason = "invalid_command";
    if (valid_parameters) {
        vibration_command_t *command = NULL;
        for (size_t i = 0; i < sizeof(vibration_history) / sizeof(vibration_history[0]); ++i) {
            if (strcmp(vibration_history[i].request_id, request->valuestring) == 0) {
                command = &vibration_history[i];
                break;
            }
        }
        if (command != NULL) {
            duplicate = command->duration_ms == duration->valueint && command->intensity == intensity->valueint;
            reason = duplicate ? (command->applied ? NULL : "driver_error") : "id_conflict";
        } else {
            const esp_err_t result = vibration_apply(duration->valueint, intensity->valueint);
            command = &vibration_history[vibration_id_cursor++ %
                       (sizeof(vibration_history) / sizeof(vibration_history[0]))];
            strlcpy(command->request_id, request->valuestring, sizeof(command->request_id));
            command->duration_ms = duration->valueint;
            command->intensity = intensity->valueint;
            command->applied = result == ESP_OK;
            reason = command->applied ? NULL : "driver_error";
            ESP_LOGI(TAG, "Vibration %s: %d ms, intensity=%d, %s", command->request_id,
                     duration->valueint, intensity->valueint, esp_err_to_name(result));
        }
    }
    cJSON *response = new_object();
    if (response) {
        cJSON_AddStringToObject(response, "request_id", request->valuestring);
        cJSON_AddStringToObject(response, "status", reason ? "rejected" : "applied");
        cJSON_AddBoolToObject(response, "duplicate", duplicate);
        if (valid_parameters) {
            cJSON_AddNumberToObject(response, "duration_ms", duration->valueint);
            cJSON_AddNumberToObject(response, "intensity", intensity->valueint);
        }
        if (reason) {
            cJSON_AddStringToObject(response, "reason", reason);
        }
        publish_object("events/vibration", response, false);
    }
}

static void handle_command(void)
{
    cJSON *object = cJSON_Parse(command_data);
    const cJSON *version = cJSON_GetObjectItemCaseSensitive(object, "v");
    if (!object || !cJSON_IsNumber(version) || version->valuedouble != 1) {
        cJSON_Delete(object);
        ESP_LOGW(TAG, "Rejected malformed MQTT JSON/version");
        return;
    }
    if (command_kind == 1) {
        audio_ack_t ack;
        const cJSON *status = cJSON_GetObjectItemCaseSensitive(object, "status");
        if (parse_id(cJSON_GetObjectItemCaseSensitive(object, "audio_id"), &ack.audio_id) &&
            cJSON_IsString(status) &&
            (strcmp(status->valuestring, "ok") == 0 || strcmp(status->valuestring, "error") == 0)) {
            ack.ok = strcmp(status->valuestring, "ok") == 0;
            if (xQueueSend(audio_acks, &ack, 0) != pdTRUE) {
                ESP_LOGW(TAG, "Audio receipt queue full");
            }
        }
    } else if (command_kind == 2) {
        handle_vibration(object);
    }
    cJSON_Delete(object);
}

static void receive_data(esp_mqtt_event_handle_t event)
{
    if (event->current_data_offset == 0) {
        command_kind = 0;
        command_received = 0;
        command_total = event->total_data_len;
        if (event->retain || command_total <= 0 || command_total > COMMAND_SIZE || !event->topic) {
            return;
        }
        if (event->topic_len == (int)strlen(ack_topic) &&
            memcmp(event->topic, ack_topic, event->topic_len) == 0) {
            command_kind = 1;
        } else if (event->topic_len == (int)strlen(vibration_topic) &&
                   memcmp(event->topic, vibration_topic, event->topic_len) == 0) {
            command_kind = 2;
        }
    }
    if (!command_kind || event->data_len < 0 || event->current_data_offset != command_received ||
        event->total_data_len != command_total || command_received + event->data_len > command_total) {
        command_kind = 0;
        return;
    }
    memcpy(command_data + command_received, event->data, event->data_len);
    command_received += event->data_len;
    if (command_received == command_total) {
        command_data[command_received] = '\0';
        handle_command();
        command_kind = 0;
    }
}

static void mqtt_event(void *argument, esp_event_base_t base, int32_t event_id, void *data)
{
    (void)argument;
    (void)base;
    esp_mqtt_event_handle_t event = data;
    switch ((esp_mqtt_event_id_t)event_id) {
    case MQTT_EVENT_CONNECTED: {
        xEventGroupSetBits(connection, MQTT_CONNECTED);
        esp_mqtt_client_subscribe(client, ack_topic, 1);
        esp_mqtt_client_subscribe(client, vibration_topic, 1);
        cJSON *status = new_object();
        if (status) {
            cJSON_AddBoolToObject(status, "online", true);
            cJSON_AddStringToObject(status, "device_id", device_id);
            cJSON_AddNumberToObject(status, "tick_hz", CONFIG_FREERTOS_HZ);
            publish_object("status", status, true);
        }
        ESP_LOGI(TAG, "MQTT connected; root=%s", root);
        break;
    }
    case MQTT_EVENT_DISCONNECTED:
        xEventGroupClearBits(connection, MQTT_CONNECTED);
        command_kind = 0;
        ESP_LOGW(TAG, "MQTT disconnected; reconnecting automatically");
        break;
    case MQTT_EVENT_PUBLISHED:
        xQueueSend(published_ids, &event->msg_id, 0);
        break;
    case MQTT_EVENT_DATA:
        receive_data(event);
        break;
    case MQTT_EVENT_ERROR:
        ESP_LOGW(TAG, "MQTT connection error; check hotspot PC IP, broker and port 1883");
        break;
    default:
        break;
    }
}

static void wifi_event(void *argument, esp_event_base_t base, int32_t id, void *data)
{
    (void)argument;
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        esp_wifi_connect();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        xEventGroupClearBits(connection, MQTT_CONNECTED);
        ESP_LOGW(TAG, "Hotspot disconnected; reconnecting");
        esp_wifi_connect();
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        const ip_event_got_ip_t *event = data;
        ESP_LOGI(TAG, "Hotspot connected, device IP=" IPSTR, IP2STR(&event->ip_info.ip));
    }
}

esp_err_t mqtt_transport_init(void)
{
    if (strlen(CONFIG_WASD_WIFI_SSID) == 0 || strlen(CONFIG_WASD_WIFI_SSID) > 32 ||
        strlen(CONFIG_WASD_WIFI_PASSWORD) > 63 ||
        strstr(CONFIG_WASD_BROKER_URI, "YOUR_PC_IP") ||
        strncmp(CONFIG_WASD_BROKER_URI, "mqtt://", 7) != 0) {
        ESP_LOGE(TAG, "Configure hotspot SSID/password and mqtt://PC_IP:1883 in menuconfig");
        return ESP_ERR_INVALID_ARG;
    }
    if (CONFIG_WASD_DEVICE_ID[0] && !safe_name(CONFIG_WASD_DEVICE_ID, 32)) {
        ESP_LOGE(TAG, "Device ID must contain 1..32 ASCII letters/digits, underscore or hyphen");
        return ESP_ERR_INVALID_ARG;
    }
    esp_err_t result = nvs_flash_init();
    if (result == ESP_ERR_NVS_NO_FREE_PAGES || result == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_RETURN_ON_ERROR(nvs_flash_erase(), TAG, "NVS erase failed");
        result = nvs_flash_init();
    }
    ESP_RETURN_ON_ERROR(result, TAG, "NVS init failed");
    ESP_RETURN_ON_ERROR(esp_netif_init(), TAG, "netif init failed");
    ESP_RETURN_ON_ERROR(esp_event_loop_create_default(), TAG, "event loop init failed");
    uint8_t mac[6];
    ESP_RETURN_ON_ERROR(esp_read_mac(mac, ESP_MAC_WIFI_STA), TAG, "MAC read failed");
    if (CONFIG_WASD_DEVICE_ID[0]) {
        strlcpy(device_id, CONFIG_WASD_DEVICE_ID, sizeof(device_id));
    } else {
        snprintf(device_id, sizeof(device_id), "c6-%02x%02x%02x%02x%02x%02x",
                 mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
    }
    snprintf(root, sizeof(root), "wasd/v1/%s", device_id);
    topic_for(status_topic, "status");
    topic_for(ack_topic, "audio/ack");
    topic_for(vibration_topic, "commands/vibration");
    connection = xEventGroupCreate();
    published_ids = xQueueCreate(64, sizeof(int));
    audio_acks = xQueueCreate(4, sizeof(audio_ack_t));
    if (!connection || !published_ids || !audio_acks) {
        return ESP_ERR_NO_MEM;
    }
    if (!esp_netif_create_default_wifi_sta()) {
        return ESP_ERR_NO_MEM;
    }
    const wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    ESP_RETURN_ON_ERROR(esp_wifi_init(&init), TAG, "Wi-Fi init failed");
    ESP_RETURN_ON_ERROR(esp_wifi_set_storage(WIFI_STORAGE_RAM), TAG, "Wi-Fi storage failed");
    ESP_RETURN_ON_ERROR(esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, wifi_event, NULL), TAG, "Wi-Fi event failed");
    ESP_RETURN_ON_ERROR(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, wifi_event, NULL), TAG, "IP event failed");
    wifi_config_t wifi = {0};
    memcpy(wifi.sta.ssid, CONFIG_WASD_WIFI_SSID, strlen(CONFIG_WASD_WIFI_SSID));
    strlcpy((char *)wifi.sta.password, CONFIG_WASD_WIFI_PASSWORD, sizeof(wifi.sta.password));
    wifi.sta.threshold.authmode = CONFIG_WASD_WIFI_PASSWORD[0] ? WIFI_AUTH_WPA2_PSK : WIFI_AUTH_OPEN;
    wifi.sta.sae_pwe_h2e = WPA3_SAE_PWE_BOTH;
    ESP_RETURN_ON_ERROR(esp_wifi_set_mode(WIFI_MODE_STA), TAG, "Wi-Fi mode failed");
    ESP_RETURN_ON_ERROR(esp_wifi_set_config(WIFI_IF_STA, &wifi), TAG, "Wi-Fi config failed");

    const esp_mqtt_client_config_t config = {
        .broker.address.uri = CONFIG_WASD_BROKER_URI,
        .credentials.client_id = device_id,
        .credentials.username = CONFIG_WASD_MQTT_USERNAME[0] ? CONFIG_WASD_MQTT_USERNAME : NULL,
        .credentials.authentication.password = CONFIG_WASD_MQTT_PASSWORD[0] ? CONFIG_WASD_MQTT_PASSWORD : NULL,
        .session.last_will = {.topic = status_topic, .msg = "{\"v\":1,\"online\":false}", .qos = 1, .retain = 1},
        .session.keepalive = 15,
        .session.protocol_ver = MQTT_PROTOCOL_V_3_1_1,
        .network.reconnect_timeout_ms = 3000,
        .network.timeout_ms = 3000,
        .buffer.size = 2048,
        .buffer.out_size = 6144,
        .outbox.limit = 16384,
        .task.stack_size = 6144,
    };
    client = esp_mqtt_client_init(&config);
    if (!client) {
        return ESP_ERR_NO_MEM;
    }
    ESP_RETURN_ON_ERROR(esp_mqtt_client_register_event(client, ESP_EVENT_ANY_ID, mqtt_event, NULL), TAG, "MQTT event failed");
    ESP_RETURN_ON_ERROR(esp_wifi_start(), TAG, "Wi-Fi start failed");
    ESP_RETURN_ON_ERROR(esp_wifi_set_ps(WIFI_PS_NONE), TAG, "Wi-Fi power mode failed");
    ESP_LOGI(TAG, "Device ID=%s; broker=%s", device_id, CONFIG_WASD_BROKER_URI);
    return esp_mqtt_client_start(client);
}

static esp_err_t publish_confirmed(const char *suffix, const void *payload, size_t length)
{
    if (!mqtt_transport_connected()) {
        return ESP_ERR_INVALID_STATE;
    }
    char topic[TOPIC_SIZE];
    topic_for(topic, suffix);
    xQueueReset(published_ids);
    const int message_id = esp_mqtt_client_publish(client, topic, payload, (int)length, 1, 0);
    if (message_id < 0) {
        return ESP_FAIL;
    }
    const TickType_t started = xTaskGetTickCount();
    const TickType_t timeout = pdMS_TO_TICKS(PUBACK_TIMEOUT_MS);
    for (;;) {
        const TickType_t elapsed = xTaskGetTickCount() - started;
        if (elapsed >= timeout) {
            break;
        }
        const TickType_t remaining = timeout - elapsed;
        int acknowledged;
        if (xQueueReceive(published_ids, &acknowledged, remaining) == pdTRUE && acknowledged == message_id) {
            return ESP_OK;
        }
        if (!mqtt_transport_connected()) {
            return ESP_ERR_INVALID_STATE;
        }
    }
    return ESP_ERR_TIMEOUT;
}

esp_err_t mqtt_send_audio(uint64_t audio_id, const int16_t *pcm, size_t samples)
{
    if (!pcm || samples == 0 || samples > AUDIO_MAX_SAMPLES) {
        return ESP_ERR_INVALID_ARG;
    }
    const uint32_t length = samples * sizeof(*pcm);
    const uint32_t chunks = (length + AUDIO_CHUNK_BYTES - 1) / AUDIO_CHUNK_BYTES;
    const uint32_t duration_ms = (samples * 1000 + AUDIO_RATE_HZ - 1) / AUDIO_RATE_HZ;
    const uint32_t crc = esp_crc32_le(0, (const uint8_t *)pcm, length);
    char meta[384];
    char end[160];
    snprintf(meta, sizeof(meta), "{\"v\":1,\"audio_id\":\"%016" PRIx64
             "\",\"format\":\"pcm_s16le\",\"sample_rate\":%d,\"channels\":1,\"bits\":16,"
             "\"samples\":%zu,\"duration_ms\":%" PRIu32 ",\"bytes\":%" PRIu32 ",\"chunk_bytes\":%d,"
             "\"chunks\":%" PRIu32 ",\"crc32\":\"%08" PRIx32 "\"}",
             audio_id, AUDIO_RATE_HZ, samples, duration_ms, length, AUDIO_CHUNK_BYTES, chunks, crc);
    snprintf(end, sizeof(end), "{\"v\":1,\"audio_id\":\"%016" PRIx64
             "\",\"bytes\":%" PRIu32 ",\"chunks\":%" PRIu32 ",\"crc32\":\"%08" PRIx32 "\"}",
             audio_id, length, chunks, crc);
    xQueueReset(audio_acks);
    for (unsigned int attempt = 1; attempt <= AUDIO_ATTEMPTS; ++attempt) {
        if (!(xEventGroupWaitBits(connection, MQTT_CONNECTED, pdFALSE, pdTRUE, pdMS_TO_TICKS(10000)) & MQTT_CONNECTED)) {
            continue;
        }
        ESP_LOGI(TAG, "Audio %016" PRIx64 " upload attempt %u/%d", audio_id, attempt, AUDIO_ATTEMPTS);
        esp_err_t result = publish_confirmed("audio/meta", meta, strlen(meta));
        for (uint32_t index = 0; result == ESP_OK && index < chunks; ++index) {
            memcpy(audio_packet, "WAD1", 4);
            for (unsigned int i = 0; i < 8; ++i) {
                audio_packet[4 + i] = (uint8_t)(audio_id >> (56 - i * 8));
            }
            for (unsigned int i = 0; i < 4; ++i) {
                audio_packet[12 + i] = (uint8_t)(index >> (24 - i * 8));
            }
            const uint32_t offset = index * AUDIO_CHUNK_BYTES;
            const uint32_t count = length - offset < AUDIO_CHUNK_BYTES ? length - offset : AUDIO_CHUNK_BYTES;
            memcpy(audio_packet + 16, (const uint8_t *)pcm + offset, count);
            result = publish_confirmed("audio/chunk", audio_packet, 16 + count);
        }
        if (result == ESP_OK) {
            result = publish_confirmed("audio/end", end, strlen(end));
        }
        if (result == ESP_OK) {
            const TickType_t started = xTaskGetTickCount();
            const TickType_t timeout = pdMS_TO_TICKS(RECEIPT_TIMEOUT_MS);
            for (;;) {
                const TickType_t elapsed = xTaskGetTickCount() - started;
                if (elapsed >= timeout) {
                    break;
                }
                audio_ack_t ack;
                const TickType_t remaining = timeout - elapsed;
                if (xQueueReceive(audio_acks, &ack, remaining) != pdTRUE) {
                    break;
                }
                if (ack.audio_id == audio_id) {
                    if (ack.ok) {
                        return ESP_OK;
                    }
                    break;
                }
            }
        }
        vTaskDelay(pdMS_TO_TICKS(1000));
    }
    return ESP_ERR_TIMEOUT;
}
