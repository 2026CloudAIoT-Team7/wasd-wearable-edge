set(button_driver "${CMAKE_CURRENT_LIST_DIR}/../../firmware-phone/main")

idf_component_register(
    SRCS "main.c" "mic_recorder.c" "vibration.c" "vibration_mqtt.c"
         "wifi_link.c" "wifi_setup.c"
         "${button_driver}/boot_button.c"
    PRIV_INCLUDE_DIRS "." "${button_driver}"
    PRIV_REQUIRES esp_driver_gpio esp_driver_i2s esp_driver_ledc esp_hw_support
                  esp_event esp_netif esp_psram esp_timer esp_wifi nvs_flash
                  lwip mbedtls esp-tls mqtt json protocomm wifi_provisioning
    REQUIRED_IDF_TARGETS esp32s3)
