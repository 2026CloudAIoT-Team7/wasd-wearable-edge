#pragma once

#include <stdint.h>

#include "esp_err.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"

#define WIFI_LINK_CONNECTED_BIT BIT0

esp_err_t wifi_link_start(void);
EventGroupHandle_t wifi_link_events(void);
// The address is in network byte order and is refreshed when DHCP changes it.
uint32_t wifi_link_receiver_ipv4(void);
