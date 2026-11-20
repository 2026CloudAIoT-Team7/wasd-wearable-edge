#pragma once

#include "sdkconfig.h"

// Environment settings: idf.py menuconfig -> WASD Camera Configuration
#define WIFI_SSID CONFIG_WASD_WIFI_SSID
#define WIFI_PASSWORD CONFIG_WASD_WIFI_PASSWORD
#define RECEIVER_IP CONFIG_WASD_RECEIVER_IP
#define RECEIVER_PORT CONFIG_WASD_RECEIVER_PORT
#define JPEG_QUALITY CONFIG_WASD_JPEG_QUALITY

// Freenove ESP32-S3 WROOM + OV2640 (공식 ESP32S3_EYE 핀맵)
// 센서의 Y2~Y9가 ESP32 카메라 입력 D0~D7에 대응합니다.
#define CAM_PIN_PWDN    -1
#define CAM_PIN_RESET   -1
#define CAM_PIN_XCLK    15
#define CAM_PIN_SIOD    4
#define CAM_PIN_SIOC    5
#define CAM_PIN_D0      11
#define CAM_PIN_D1      9
#define CAM_PIN_D2      8
#define CAM_PIN_D3      10
#define CAM_PIN_D4      12
#define CAM_PIN_D5      18
#define CAM_PIN_D6      17
#define CAM_PIN_D7      16
#define CAM_PIN_VSYNC   6
#define CAM_PIN_HREF    7
#define CAM_PIN_PCLK    13
