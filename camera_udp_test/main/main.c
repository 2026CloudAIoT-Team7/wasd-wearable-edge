#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <string.h>
#include <sys/time.h>
#include <unistd.h>

#include "esp_camera.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "freertos/task.h"
#include "lwip/sockets.h"
#include "nvs_flash.h"
#include "config.h"

#define CONNECTED_BIT BIT0
#define PACKET_SIZE   1400
#define HEADER_SIZE   16
#define CHUNK_SIZE    (PACKET_SIZE - HEADER_SIZE)
#define MAX_FRAME_SIZE (1024 * 1024)

static const char *TAG = "camera_udp";
static EventGroupHandle_t wifi_events;

// 네트워크 바이트 순서: magic[4], frame_id:u32, frame_size:u32, index:u16, count:u16
typedef struct __attribute__((packed)) {
    char magic[4];
    uint32_t frame_id;
    uint32_t frame_size;
    uint16_t index;
    uint16_t count;
} packet_header_t;

_Static_assert(sizeof(packet_header_t) == HEADER_SIZE, "UDP header size");

static void wifi_event(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        ESP_ERROR_CHECK(esp_wifi_connect());
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        xEventGroupClearBits(wifi_events, CONNECTED_BIT);
        esp_wifi_connect();
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        xEventGroupSetBits(wifi_events, CONNECTED_BIT);
    }
}

static void wifi_init(void)
{
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        err = nvs_flash_init();
    }
    ESP_ERROR_CHECK(err);
    wifi_events = xEventGroupCreate();
    assert(wifi_events);
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    esp_netif_create_default_wifi_sta();

    wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&init));
    ESP_ERROR_CHECK(esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID,
                                             wifi_event, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP,
                                             wifi_event, NULL));
    wifi_config_t wifi = {
        .sta = {
            .ssid = WIFI_SSID,
            .password = WIFI_PASSWORD,
        },
    };
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
    ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_STA, &wifi));
    ESP_ERROR_CHECK(esp_wifi_start());
    ESP_ERROR_CHECK(esp_wifi_set_ps(WIFI_PS_NONE));
    ESP_LOGI(TAG, "Waiting for Wi-Fi...");
    xEventGroupWaitBits(wifi_events, CONNECTED_BIT, pdFALSE, pdTRUE, portMAX_DELAY);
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
}

static bool send_frame(int sock, const struct sockaddr_in *destination,
                       const camera_fb_t *fb, uint32_t frame_id)
{
    if (fb->format != PIXFORMAT_JPEG || fb->len == 0 || fb->len > MAX_FRAME_SIZE) {
        return false;
    }

    uint8_t packet[PACKET_SIZE];
    uint16_t count = (fb->len + CHUNK_SIZE - 1) / CHUNK_SIZE;
    packet_header_t header = {
        .magic = {'C', 'A', 'M', '1'},
        .frame_id = htonl(frame_id),
        .frame_size = htonl((uint32_t)fb->len),
        .count = htons(count),
    };

    for (uint16_t index = 0; index < count; ++index) {
        size_t offset = (size_t)index * CHUNK_SIZE;
        size_t length = fb->len - offset;
        if (length > CHUNK_SIZE) {
            length = CHUNK_SIZE;
        }
        header.index = htons(index);
        memcpy(packet, &header, HEADER_SIZE);
        memcpy(packet + HEADER_SIZE, fb->buf + offset, length);
        int sent = sendto(sock, packet, HEADER_SIZE + length, 0,
                          (const struct sockaddr *)destination, sizeof(*destination));
        if (sent < 0 || (size_t)sent != HEADER_SIZE + length) {
            return false;  // 재전송 대신 이 프레임을 포기합니다.
        }
    }
    return true;
}

void app_main(void)
{
    if (!camera_pins_configured()) {
        ESP_LOGE(TAG, "Set camera GPIO pins in main/config.h first.");
        return;
    }
    if (strcmp(WIFI_SSID, "YOUR_WIFI_SSID") == 0) {
        ESP_LOGE(TAG, "Set Wi-Fi credentials and RECEIVER_IP in main/config.h.");
        return;
    }

    struct sockaddr_in destination = {
        .sin_family = AF_INET,
        .sin_port = htons(RECEIVER_PORT),
    };
    if (inet_pton(AF_INET, RECEIVER_IP, &destination.sin_addr) != 1) {
        ESP_LOGE(TAG, "Invalid RECEIVER_IP");
        return;
    }

    wifi_init();
    camera_init();
    int sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (sock < 0) {
        ESP_LOGE(TAG, "socket failed: %d", errno);
        return;
    }
    struct timeval timeout = {.tv_usec = 20000};
    if (setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) != 0) {
        ESP_LOGE(TAG, "setsockopt failed: %d", errno);
        close(sock);
        return;
    }

    uint32_t frame_id = 0, sent_frames = 0, dropped_frames = 0;
    int64_t last_log = esp_timer_get_time();
    ESP_LOGI(TAG, "VGA JPEG -> %s:%d", RECEIVER_IP, RECEIVER_PORT);
    while (1) {
        xEventGroupWaitBits(wifi_events, CONNECTED_BIT, pdFALSE, pdTRUE, portMAX_DELAY);
        camera_fb_t *fb = esp_camera_fb_get();
        if (fb == NULL) {
            ESP_LOGW(TAG, "Camera capture failed");
            vTaskDelay(pdMS_TO_TICKS(10));
            continue;
        }
        bool sent = send_frame(sock, &destination, fb, frame_id++);
        esp_camera_fb_return(fb);
        if (sent) {
            ++sent_frames;
        } else {
            ++dropped_frames;
            vTaskDelay(1);  // 송신 버퍼가 찼다면 잠깐 양보합니다.
        }

        int64_t now = esp_timer_get_time();
        if (now - last_log >= 1000000) {
            ESP_LOGI(TAG, "TX %.1f FPS, dropped %lu (receiver FPS is separate)",
                     sent_frames * 1000000.0 / (now - last_log),
                     (unsigned long)dropped_frames);
            sent_frames = dropped_frames = 0;
            last_log = now;
        }
    }
}
