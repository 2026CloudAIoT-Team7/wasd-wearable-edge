#include "vibration_mqtt.h"

#include "vibration.h"

#if CONFIG_WASD_VIBRATION_MQTT

#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "cJSON.h"
#include "esp_crt_bundle.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_netif_sntp.h"
#include "freertos/semphr.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "mqtt_client.h"

#if CONFIG_WASD_VIBRATION_PHONE_BROKER
#include "esp_netif_ip_addr.h"
#include "esp_tls.h"
#include "mbedtls/md.h"
#include "wifi_link.h"
#endif

enum {
    BROKER_PORT = 8883,
    TOPIC_SIZE = 80,
    MAX_REQUEST_ID = 48,
    MAX_COMMAND_BYTES = 256,
    HISTORY_SIZE = 8,
    PULSE_MS = 1200,
    STARTUP_MS = 250,
    AUDIO_ID_BYTES = 8,
    AUDIO_ACK_BYTES = AUDIO_ID_BYTES + 1,
    AUDIO_READY_BIT = BIT0,
};

static const unsigned int pulse_duties[] = {0, CONFIG_WASD_VIBRATION_WEAK_INTENSITY,
                                             CONFIG_WASD_VIBRATION_STRONG_INTENSITY};

struct command_result {
    char request_id[MAX_REQUEST_ID + 1];
    int level;
    bool applied;
};

static const char *TAG = "vibration_mqtt";
static const char online[] = "{\"v\":2,\"online\":true}";
static const char offline[] = "{\"v\":2,\"online\":false}";
static char command_topic[TOPIC_SIZE];
static char ack_topic[TOPIC_SIZE];
static char status_topic[TOPIC_SIZE];
static char audio_topic[TOPIC_SIZE];
static char audio_ack_topic[TOPIC_SIZE];
static char client_id[36];
static struct command_result history[HISTORY_SIZE];
static unsigned int next_result;
static char payload[MAX_COMMAND_BYTES + 1];
static int payload_size;
static int received;
static int subscription_id = -1;
static int audio_subscription_id = -1;
static bool audio_payload;
static bool ready;
static SemaphoreHandle_t motor_lock;
static bool remote_pulse;
static EventGroupHandle_t wifi_events;
static EventBits_t wifi_has_ip;
static EventGroupHandle_t mqtt_events;
static QueueHandle_t audio_receipts;
static esp_mqtt_client_handle_t mqtt_client;

#if CONFIG_WASD_VIBRATION_PHONE_BROKER
static uint8_t phone_psk_bytes[32];
static uint32_t broker_ipv4;
static const psk_hint_key_t phone_psk = {
    .key = phone_psk_bytes,
    .key_size = sizeof(phone_psk_bytes),
    .hint = client_id,
};

static int hex_value(char ch)
{
    if (ch >= '0' && ch <= '9') return ch - '0';
    if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
    if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
    return -1;
}

static bool derive_phone_psk(void)
{
    const char *text = CONFIG_WASD_AUDIO_KEY;
    uint8_t pairing_key[32];
    if (strlen(text) != 2 * sizeof(pairing_key)) return false;
    for (size_t i = 0; i < sizeof(pairing_key); ++i) {
        const int high = hex_value(text[2 * i]);
        const int low = hex_value(text[2 * i + 1]);
        if (high < 0 || low < 0) return false;
        pairing_key[i] = (uint8_t)((high << 4) | low);
    }
    char label[sizeof("wasd/v2/mqtt/tls-psk/") + sizeof(client_id)];
    int size = snprintf(label, sizeof(label), "wasd/v2/mqtt/tls-psk/%s", client_id);
    const mbedtls_md_info_t *sha256 = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
    return sha256 && size > 0 && (size_t)size < sizeof(label) &&
           mbedtls_md_hmac(sha256, pairing_key, sizeof(pairing_key), (const uint8_t *)label,
                           (size_t)size, phone_psk_bytes) == 0;
}
#endif

static bool valid_name(const char *text, size_t max_length, const char *extra)
{
    if (!text || !text[0] || strlen(text) > max_length) return false;
    for (const char *ch = text; *ch; ++ch) {
        if (!((*ch >= 'a' && *ch <= 'z') || (*ch >= 'A' && *ch <= 'Z') ||
              (*ch >= '0' && *ch <= '9') || strchr(extra, *ch))) return false;
    }
    return true;
}

static esp_err_t apply_remote_level(int level)
{
    xSemaphoreTake(motor_lock, portMAX_DELAY);
    const esp_err_t result = level == 0 ? vibration_stop() :
        vibration_apply_with_startup(PULSE_MS, pulse_duties[level], STARTUP_MS);
    remote_pulse = result == ESP_OK && level > 0;
    xSemaphoreGive(motor_lock);
    return result;
}

static void stop_remote_pulse(void)
{
    xSemaphoreTake(motor_lock, portMAX_DELAY);
    if (remote_pulse) {
        ESP_ERROR_CHECK_WITHOUT_ABORT(vibration_stop());
        remote_pulse = false;
    }
    xSemaphoreGive(motor_lock);
}

static void send_ack(esp_mqtt_client_handle_t client, const char *id, bool duplicate, const char *reason)
{
    char message[160];
    if (reason) {
        snprintf(message, sizeof(message), "{\"request_id\":\"%s\",\"status\":\"rejected\",\"duplicate\":%s,\"reason\":\"%s\"}",
                 id, duplicate ? "true" : "false", reason);
    } else {
        snprintf(message, sizeof(message), "{\"request_id\":\"%s\",\"status\":\"applied\",\"duplicate\":%s}",
                 id, duplicate ? "true" : "false");
    }
    if (esp_mqtt_client_enqueue(client, ack_topic, message, 0, 1, false, true) < 0) {
        ESP_LOGW(TAG, "Vibration ACK enqueue failed: %s", id);
    }
}

static void process_command(esp_mqtt_client_handle_t client)
{
    if (memchr(payload, '\0', (size_t)payload_size)) return;
    cJSON *command = cJSON_ParseWithLengthOpts(payload, (size_t)payload_size + 1, NULL, true);
    const cJSON *id = cJSON_GetObjectItemCaseSensitive(command, "request_id");
    const cJSON *level = cJSON_GetObjectItemCaseSensitive(command, "level");
    if (!cJSON_IsString(id) || !valid_name(id->valuestring, MAX_REQUEST_ID, "_-")) goto end;

    if (!cJSON_IsNumber(level) || level->valuedouble != level->valueint ||
        level->valueint < 0 || level->valueint > 2) {
        send_ack(client, id->valuestring, false, "invalid_command");
        goto end;
    }

    for (size_t i = 0; i < HISTORY_SIZE; ++i) {
        const struct command_result *entry = &history[i];
        if (strcmp(entry->request_id, id->valuestring) != 0) continue;
        if (entry->level != level->valueint) {
            send_ack(client, id->valuestring, false, "id_conflict");
        } else {
            send_ack(client, id->valuestring, true, entry->applied ? NULL : "driver_error");
        }
        goto end;
    }

    struct command_result *entry = &history[next_result++ % HISTORY_SIZE];
    snprintf(entry->request_id, sizeof(entry->request_id), "%s", id->valuestring);
    entry->level = level->valueint;
    const esp_err_t result = apply_remote_level(entry->level);
    entry->applied = result == ESP_OK;
    ESP_LOGI(TAG, "Vibration %s level=%d duration_ms=%u hold_duty=%u%%: %s", entry->request_id, entry->level,
             entry->level ? (unsigned int)PULSE_MS : 0U, pulse_duties[entry->level], esp_err_to_name(result));
    send_ack(client, entry->request_id, false, entry->applied ? NULL : "driver_error");

end:
    cJSON_Delete(command);
}

static bool matches_topic(esp_mqtt_event_handle_t event, const char *topic)
{
    const size_t length = strlen(topic);
    return event->topic && event->topic_len == (int)length && memcmp(event->topic, topic, length) == 0;
}

static void receive_message(esp_mqtt_event_handle_t event)
{
    if (event->current_data_offset == 0) {
        payload_size = 0;
        received = 0;
        if (event->retain || event->qos != 1) return;
        audio_payload = matches_topic(event, audio_ack_topic);
        if (audio_payload) {
            if (event->total_data_len != AUDIO_ACK_BYTES) return;
        } else if (!ready || !matches_topic(event, command_topic) ||
                   event->total_data_len <= 0 || event->total_data_len > MAX_COMMAND_BYTES) {
            return;
        }
        payload_size = event->total_data_len;
    }
    if (!payload_size || !event->data || event->data_len <= 0 || event->current_data_offset != received ||
        event->total_data_len != payload_size || event->data_len > payload_size - received) {
        payload_size = 0;
        return;
    }
    memcpy(payload + received, event->data, (size_t)event->data_len);
    received += event->data_len;
    if (received == payload_size) {
        payload[received] = '\0';
        if (audio_payload) xQueueOverwrite(audio_receipts, payload);
        else process_command(event->client);
        payload_size = 0;
    }
}

static void mqtt_event(void *argument, esp_event_base_t base, int32_t event_id, void *data)
{
    (void)argument;
    (void)base;
    esp_mqtt_event_handle_t event = data;
    switch ((esp_mqtt_event_id_t)event_id) {
#if CONFIG_WASD_VIBRATION_PHONE_BROKER
    case MQTT_EVENT_BEFORE_CONNECT: {
        const esp_ip4_addr_t receiver = {.addr = wifi_link_receiver_ipv4()};
        if (receiver.addr && receiver.addr != broker_ipv4) {
            char uri[32];
            snprintf(uri, sizeof(uri), "mqtts://" IPSTR ":%d", IP2STR(&receiver), BROKER_PORT);
            if (esp_mqtt_client_set_uri(event->client, uri) == ESP_OK) broker_ipv4 = receiver.addr;
        }
        break;
    }
#endif
    case MQTT_EVENT_CONNECTED:
        ready = false;
        subscription_id = esp_mqtt_client_subscribe(event->client, command_topic, 1);
        audio_subscription_id = esp_mqtt_client_subscribe(event->client, audio_ack_topic, 1);
        if (subscription_id < 0) ESP_LOGW(TAG, "Could not subscribe to vibration commands");
        if (audio_subscription_id < 0) ESP_LOGW(TAG, "Could not subscribe to recording receipts");
        break;
    case MQTT_EVENT_SUBSCRIBED:
        if (audio_subscription_id >= 0 && event->msg_id == audio_subscription_id) {
            if (event->data_len == 1 && event->data && (uint8_t)event->data[0] == 1) {
                xEventGroupSetBits(mqtt_events, AUDIO_READY_BIT);
                ESP_LOGI(TAG, "MQTT recording ready");
            } else {
                ESP_LOGW(TAG, "Broker denied the QoS 1 recording receipt subscription");
            }
            break;
        }
        if (subscription_id < 0 || event->msg_id != subscription_id) break;
        if (event->data_len != 1 || !event->data || (uint8_t)event->data[0] != 1) {
            ESP_LOGW(TAG, "Broker denied the QoS 1 vibration subscription");
            break;
        }
        ready = esp_mqtt_client_enqueue(event->client, status_topic, online, 0, 1, true, true) >= 0;
        if (ready) ESP_LOGI(TAG, "MQTT vibration ready: %s", command_topic);
        else ESP_LOGW(TAG, "Could not publish the online status");
        break;
    case MQTT_EVENT_DISCONNECTED:
        ready = false;
        subscription_id = -1;
        audio_subscription_id = -1;
        xEventGroupClearBits(mqtt_events, AUDIO_READY_BIT);
        payload_size = 0;
        stop_remote_pulse();
        ESP_LOGW(TAG, "MQTT vibration disconnected; reconnecting");
        break;
    case MQTT_EVENT_DATA:
        receive_message(event);
        break;
    case MQTT_EVENT_ERROR:
        ESP_LOGW(TAG, "MQTT vibration connection error; check TLS, broker access and credentials");
        break;
    default:
        break;
    }
}

static void start_on_wifi(void *argument)
{
    const esp_mqtt_client_handle_t client = argument;
    xEventGroupWaitBits(wifi_events, wifi_has_ip, pdFALSE, pdTRUE, portMAX_DELAY);
#if CONFIG_WASD_VIBRATION_PHONE_BROKER
    esp_err_t result = ESP_OK;
#else
    const esp_sntp_config_t config = ESP_NETIF_SNTP_DEFAULT_CONFIG(CONFIG_WASD_VIBRATION_NTP_HOST);
    esp_err_t result = esp_netif_sntp_init(&config);
    const bool sntp_ready = result == ESP_OK;
    if (result == ESP_OK) {
        while (esp_netif_sntp_sync_wait(pdMS_TO_TICKS(30000)) != ESP_OK) {
            ESP_LOGW(TAG, "Waiting for NTP before establishing TLS");
        }
    }
#endif
    if (result == ESP_OK) result = esp_mqtt_client_start(client);
    if (result != ESP_OK) {
        ESP_LOGE(TAG, "MQTT vibration startup failed: %s", esp_err_to_name(result));
#if !CONFIG_WASD_VIBRATION_PHONE_BROKER
        if (sntp_ready) esp_netif_sntp_deinit();
#endif
        esp_mqtt_client_destroy(client);
    }
    vTaskDelete(NULL);
}

esp_err_t vibration_mqtt_start(EventGroupHandle_t wifi_ready, EventBits_t have_ip)
{
    const char *device = CONFIG_WASD_VIBRATION_DEVICE_ID;
    if (!wifi_ready || !have_ip || !valid_name(device, 32, "_-") ||
#if !CONFIG_WASD_VIBRATION_PHONE_BROKER
        !valid_name(CONFIG_WASD_VIBRATION_MQTT_HOST, 253, ".-") ||
        !valid_name(CONFIG_WASD_VIBRATION_NTP_HOST, 253, ".-") ||
        !CONFIG_WASD_VIBRATION_MQTT_USERNAME[0] || !CONFIG_WASD_VIBRATION_MQTT_PASSWORD[0] ||
#endif
        CONFIG_WASD_VIBRATION_WEAK_INTENSITY >= CONFIG_WASD_VIBRATION_STRONG_INTENSITY) {
        ESP_LOGW(TAG, "Complete WASD MQTT vibration settings in menuconfig (weak PWM must be less than strong PWM)");
        return ESP_ERR_INVALID_ARG;
    }
    snprintf(command_topic, sizeof(command_topic), "wasd/v2/%s/commands/vibration", device);
    snprintf(ack_topic, sizeof(ack_topic), "wasd/v2/%s/events/vibration", device);
    snprintf(status_topic, sizeof(status_topic), "wasd/v2/%s/status", device);
    snprintf(audio_topic, sizeof(audio_topic), "wasd/v2/%s/audio/recording", device);
    snprintf(audio_ack_topic, sizeof(audio_ack_topic), "wasd/v2/%s/audio/ack", device);
    // The Android broker uses the same identity for TLS-PSK and MQTT CONNECT.
    snprintf(client_id, sizeof(client_id), "c6-%s", device);

#if CONFIG_WASD_VIBRATION_PHONE_BROKER
    if (!derive_phone_psk()) {
        ESP_LOGW(TAG, "Configure the phone pairing key in WASD phone link");
        return ESP_ERR_INVALID_ARG;
    }
    const esp_ip4_addr_t receiver = {.addr = wifi_link_receiver_ipv4()};
    char hostname[IP4ADDR_STRLEN_MAX];
    snprintf(hostname, sizeof(hostname), IPSTR, IP2STR(&receiver));
    broker_ipv4 = receiver.addr;
#endif

    const esp_mqtt_client_config_t config = {
#if CONFIG_WASD_VIBRATION_PHONE_BROKER
        .broker.address.hostname = hostname,
        .broker.verification.psk_hint_key = &phone_psk,
#else
        .broker.address.hostname = CONFIG_WASD_VIBRATION_MQTT_HOST,
        .broker.verification.crt_bundle_attach = esp_crt_bundle_attach,
        .credentials.username = CONFIG_WASD_VIBRATION_MQTT_USERNAME,
        .credentials.authentication.password = CONFIG_WASD_VIBRATION_MQTT_PASSWORD,
#endif
        .broker.address.port = BROKER_PORT,
        .broker.address.transport = MQTT_TRANSPORT_OVER_SSL,
        .credentials.client_id = client_id,
        .session.last_will = {.topic = status_topic, .msg = offline, .qos = 1, .retain = 1},
        .session.keepalive = 15,
        .session.protocol_ver = MQTT_PROTOCOL_V_3_1_1,
        .network.reconnect_timeout_ms = 3000,
        .network.timeout_ms = 5000,
        .buffer.size = 1024,
        .outbox.limit = AUDIO_MAX_SAMPLES * sizeof(int16_t) + 4096,
        .task.stack_size = 6144,
    };
    esp_mqtt_client_handle_t client = esp_mqtt_client_init(&config);
    if (!client) return ESP_ERR_NO_MEM;
    esp_err_t result = esp_mqtt_client_register_event(client, ESP_EVENT_ANY_ID, mqtt_event, NULL);
    if (result == ESP_OK) {
        motor_lock = xSemaphoreCreateMutex();
        mqtt_events = xEventGroupCreate();
        audio_receipts = xQueueCreate(1, AUDIO_ACK_BYTES);
        wifi_events = wifi_ready;
        wifi_has_ip = have_ip;
        mqtt_client = client;
        if (motor_lock && mqtt_events && audio_receipts &&
            xTaskCreate(start_on_wifi, "wasd_mqtt", 4096, client, 3, NULL) == pdPASS) {
            return ESP_OK;
        }
        result = ESP_ERR_NO_MEM;
    }

    mqtt_client = NULL;
    esp_mqtt_client_destroy(client);
    if (audio_receipts) vQueueDelete(audio_receipts);
    if (mqtt_events) vEventGroupDelete(mqtt_events);
    audio_receipts = NULL;
    mqtt_events = NULL;
    if (motor_lock) {
        vSemaphoreDelete(motor_lock);
        motor_lock = NULL;
    }
    return result;
}

static bool wait_for_recording_receipt(const uint8_t *id)
{
    uint8_t receipt[AUDIO_ACK_BYTES];
    TickType_t remaining = pdMS_TO_TICKS(7000);
    TimeOut_t timeout;
    vTaskSetTimeOutState(&timeout);
    do {
        if (xQueueReceive(audio_receipts, receipt, remaining) != pdTRUE) return false;
        if (memcmp(receipt, id, AUDIO_ID_BYTES) == 0) return receipt[AUDIO_ID_BYTES] == 1;
    } while (!xTaskCheckForTimeOut(&timeout, &remaining));
    return false;
}

#endif

esp_err_t vibration_mqtt_send_recording(uint64_t id, const int16_t *pcm, size_t samples)
{
#if CONFIG_WASD_VIBRATION_MQTT
    if (!mqtt_events || !audio_receipts) return ESP_ERR_INVALID_STATE;
    if (!pcm || samples == 0 || samples > AUDIO_MAX_SAMPLES) return ESP_ERR_INVALID_ARG;

    const size_t pcm_bytes = samples * sizeof(*pcm);
    const size_t size = AUDIO_ID_BYTES + pcm_bytes;
    uint8_t *message = heap_caps_malloc(size, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (!message) return ESP_ERR_NO_MEM;
    // Use a big-endian ID and the S3's little-endian PCM16 samples.
    for (size_t i = 0; i < AUDIO_ID_BYTES; ++i) message[AUDIO_ID_BYTES - 1 - i] = (uint8_t)(id >> (8 * i));
    memcpy(message + AUDIO_ID_BYTES, pcm, pcm_bytes);

    esp_err_t result = ESP_ERR_TIMEOUT;
    xQueueReset(audio_receipts);
    for (unsigned int attempt = 0; attempt < 3; ++attempt) {
        const EventBits_t bits = xEventGroupWaitBits(mqtt_events, AUDIO_READY_BIT,
                                                    pdFALSE, pdTRUE, pdMS_TO_TICKS(5000));
        if (!(bits & AUDIO_READY_BIT)) continue;
        const int packet = esp_mqtt_client_enqueue(mqtt_client, audio_topic, (const char *)message,
                                                   (int)size, 1, false, true);
        if (packet > 0 && wait_for_recording_receipt(message)) {
            result = ESP_OK;
            break;
        }
        vTaskDelay(pdMS_TO_TICKS(500));
    }
    heap_caps_free(message);
    return result;
#else
    (void)id;
    (void)pcm;
    (void)samples;
    return ESP_ERR_NOT_SUPPORTED;
#endif
}

esp_err_t vibration_mqtt_local_pulse(unsigned int duration_ms, unsigned int intensity)
{
#if CONFIG_WASD_VIBRATION_MQTT
    if (motor_lock) {
        xSemaphoreTake(motor_lock, portMAX_DELAY);
        const esp_err_t result = vibration_apply(duration_ms, intensity);
        if (result == ESP_OK) remote_pulse = false;
        xSemaphoreGive(motor_lock);
        return result;
    }
#endif
    return vibration_apply(duration_ms, intensity);
}
