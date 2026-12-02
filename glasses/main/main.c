#include <errno.h>
#include <stdint.h>
#include <string.h>

#include "esp_camera.h"
#include "esp_log.h"
#include "esp_psram.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "freertos/task.h"
#include "lwip/sockets.h"
#include "boot_button.h"
#include "config.h"
#include "mic_recorder.h"
#include "stream_protocol.h"
#include "vibration.h"
#include "vibration_mqtt.h"
#include "wifi_link.h"

static const char *TAG = "camera_udp";
#if CONFIG_WASD_VIBRATION_MQTT
static bool motor_available;

static void handle_record_button(void *arg)
{
    QueueHandle_t buttons = arg;
    bool recording = false;
    for (;;) {
        button_event_t event;
        if (xQueueReceive(buttons, &event, portMAX_DELAY) != pdTRUE) continue;

        if (event.pressed) {
            esp_err_t result = mic_recorder_press();
            recording = result == ESP_OK;
            if (!recording) {
                ESP_LOGW(TAG, "Recording not started: %s", esp_err_to_name(result));
                continue;
            }
            ESP_LOGI(TAG, "BOOT pressed: recording");
            if (motor_available) ESP_ERROR_CHECK_WITHOUT_ABORT(vibration_mqtt_local_pulse(250, 100));
        } else if (recording) {
            mic_recorder_release();
            recording = false;
            ESP_LOGI(TAG, "BOOT released: finishing recording for upload");
        }
    }
}

static esp_err_t start_record_button(void)
{
    QueueHandle_t events = xQueueCreate(8, sizeof(button_event_t));
    if (!events) return ESP_ERR_NO_MEM;
    TaskHandle_t handler = NULL;
    if (xTaskCreate(handle_record_button, "record_button", 3072, events, 5, &handler) != pdPASS) {
        vQueueDelete(events);
        return ESP_ERR_NO_MEM;
    }
    esp_err_t err = boot_button_init(events);
    if (err != ESP_OK) {
        vTaskDelete(handler);
        vQueueDelete(events);
    }
    return err;
}
#endif

static void start_phone_features(void)
{
#if CONFIG_WASD_VIBRATION_MQTT
    esp_err_t err = vibration_mqtt_start(wifi_link_events(), WIFI_LINK_CONNECTED_BIT);
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "MQTT setup failed (%s); CAM2 remains active.", esp_err_to_name(err));
        return;
    }
    err = mic_recorder_start();
    if (err == ESP_OK) err = start_record_button();
    if (err != ESP_OK) ESP_LOGE(TAG, "Button recording unavailable: %s", esp_err_to_name(err));
#endif
}

static bool camera_pins_configured(void)
{
    const int required[] = {
        CAM_PIN_XCLK, CAM_PIN_SIOD, CAM_PIN_SIOC,
        CAM_PIN_D0, CAM_PIN_D1, CAM_PIN_D2, CAM_PIN_D3,
        CAM_PIN_D4, CAM_PIN_D5, CAM_PIN_D6, CAM_PIN_D7,
        CAM_PIN_VSYNC, CAM_PIN_HREF, CAM_PIN_PCLK,
    };
    for (size_t i = 0; i < sizeof(required) / sizeof(required[0]); ++i) {
        if (required[i] < 0) {
            return false;
        }
    }
    return true;
}

static void camera_init(void)
{
    if (!esp_psram_is_initialized()) {
        ESP_LOGE(TAG, "PSRAM unavailable: use Octal PSRAM settings for Freenove R8.");
        ESP_ERROR_CHECK(ESP_ERR_INVALID_STATE);
    }
    ESP_LOGI(TAG, "PSRAM: %u bytes", (unsigned)esp_psram_get_size());
    camera_config_t camera = {
        .pin_pwdn = CAM_PIN_PWDN,
        .pin_reset = CAM_PIN_RESET,
        .pin_xclk = CAM_PIN_XCLK,
        .pin_sccb_sda = CAM_PIN_SIOD,
        .pin_sccb_scl = CAM_PIN_SIOC,
        .pin_d0 = CAM_PIN_D0, .pin_d1 = CAM_PIN_D1,
        .pin_d2 = CAM_PIN_D2, .pin_d3 = CAM_PIN_D3,
        .pin_d4 = CAM_PIN_D4, .pin_d5 = CAM_PIN_D5,
        .pin_d6 = CAM_PIN_D6, .pin_d7 = CAM_PIN_D7,
        .pin_vsync = CAM_PIN_VSYNC,
        .pin_href = CAM_PIN_HREF,
        .pin_pclk = CAM_PIN_PCLK,
        .xclk_freq_hz = 20000000,
        .ledc_timer = LEDC_TIMER_0,
        .ledc_channel = LEDC_CHANNEL_0,
        .pixel_format = PIXFORMAT_JPEG,
        .frame_size = FRAMESIZE_VGA,       // 640x480
        .jpeg_quality = JPEG_QUALITY,
        .fb_count = 2,
        .fb_location = CAMERA_FB_IN_PSRAM,
        .grab_mode = CAMERA_GRAB_LATEST,
    };
    ESP_ERROR_CHECK(esp_camera_init(&camera));
    ESP_LOGI(TAG, "Camera ready: VGA 640x480 JPEG, quality %d, buffers 2", JPEG_QUALITY);
}

static bool send_frame(int sock, const struct sockaddr_in *destination,
                       const camera_fb_t *fb, uint32_t frame_id)
{
    if (fb->format != PIXFORMAT_JPEG || fb->len == 0 || fb->len > STREAM_MAX_FRAME_SIZE) {
        return false;
    }

    uint8_t packet[STREAM_PACKET_SIZE];
    uint16_t count = (fb->len + STREAM_CHUNK_SIZE - 1) / STREAM_CHUNK_SIZE;
    uint64_t capture_us = (uint64_t)fb->timestamp.tv_sec * 1000000ULL
                          + fb->timestamp.tv_usec;
    stream_header_t header = {
        .magic = STREAM_MAGIC,
        .frame_id = htonl(frame_id),
        .frame_size = htonl((uint32_t)fb->len),
        .capture_us_high = htonl((uint32_t)(capture_us >> 32)),
        .capture_us_low = htonl((uint32_t)capture_us),
        .count = htons(count),
    };
    unsigned buffer_retries = 0;

    for (uint16_t index = 0; index < count; ++index) {
        size_t offset = (size_t)index * STREAM_CHUNK_SIZE;
        size_t length = fb->len - offset;
        if (length > STREAM_CHUNK_SIZE) {
            length = STREAM_CHUNK_SIZE;
        }
        header.index = htons(index);
        memcpy(packet, &header, STREAM_HEADER_SIZE);
        memcpy(packet + STREAM_HEADER_SIZE, fb->buf + offset, length);
        int sent;
        while (1) {
            sent = sendto(sock, packet, STREAM_HEADER_SIZE + length, 0,
                          (const struct sockaddr *)destination, sizeof(*destination));
            if (sent >= 0 || (errno != ENOMEM && errno != ENOBUFS && errno != EAGAIN)
                || buffer_retries >= 2) {
                break;
            }
            // 로컬 송신 버퍼가 찬 경우에만 프레임당 최대 2회 양보합니다.
            ++buffer_retries;
            vTaskDelay(1);
        }
        if (sent < 0 || (size_t)sent != STREAM_HEADER_SIZE + length) {
            return false;  // 계속 실패하면 이 프레임을 포기합니다.
        }
    }
    return true;
}

void app_main(void)
{
#if CONFIG_WASD_VIBRATION_MQTT
    const esp_err_t motor_error = vibration_init();
    motor_available = motor_error == ESP_OK;
    if (!motor_available) {
        ESP_LOGE(TAG, "Motor setup failed: %s", esp_err_to_name(motor_error));
    }
#endif

    if (!camera_pins_configured()) {
        ESP_LOGE(TAG, "Set camera GPIO pins in main/config.h first.");
        return;
    }
    struct sockaddr_in destination = {
        .sin_family = AF_INET,
        .sin_port = htons(RECEIVER_PORT),
    };
    ESP_ERROR_CHECK(wifi_link_start());
    EventGroupHandle_t wifi_events = wifi_link_events();
    xEventGroupWaitBits(wifi_events, WIFI_LINK_CONNECTED_BIT, pdFALSE, pdTRUE, portMAX_DELAY);
    camera_init();
    int sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (sock < 0) {
        ESP_LOGE(TAG, "socket failed: %d", errno);
        return;
    }
    start_phone_features();
    uint32_t frame_id = 0, sent_frames = 0, dropped_frames = 0;
    uint64_t sent_bytes = 0;
    int64_t last_log = esp_timer_get_time();
    ESP_LOGI(TAG, "VGA JPEG UDP port: %d", RECEIVER_PORT);
    while (1) {
        xEventGroupWaitBits(wifi_events, WIFI_LINK_CONNECTED_BIT, pdFALSE, pdTRUE, portMAX_DELAY);
        destination.sin_addr.s_addr = wifi_link_receiver_ipv4();
        if (!destination.sin_addr.s_addr) {
            vTaskDelay(pdMS_TO_TICKS(1000));
            continue;
        }
        camera_fb_t *fb = esp_camera_fb_get();
        if (fb == NULL) {
            ESP_LOGW(TAG, "Camera capture failed");
            vTaskDelay(pdMS_TO_TICKS(10));
            continue;
        }
        bool sent = send_frame(sock, &destination, fb, frame_id++);
        if (sent) {
            ++sent_frames;
            sent_bytes += fb->len;
        } else {
            ++dropped_frames;
        }
        esp_camera_fb_return(fb);
        if (!sent) {
            vTaskDelay(1);  // 송신 버퍼가 찼다면 잠깐 양보합니다.
        }

        int64_t now = esp_timer_get_time();
        if (now - last_log >= 1000000) {
            ESP_LOGI(TAG, "TX %.1f FPS, JPEG %.2f Mbit/s, dropped %lu (local send only)",
                     sent_frames * 1000000.0 / (now - last_log),
                     sent_bytes * 8.0 / (now - last_log),
                     (unsigned long)dropped_frames);
            sent_frames = dropped_frames = 0;
            sent_bytes = 0;
            last_log = now;
        }
    }
}
