idf_component_register(SRCS "main.c" "mic_recorder.c" "boot_button.c" "mqtt_transport.c" "vibration.c"
                       INCLUDE_DIRS "."
                       PRIV_REQUIRES esp_driver_i2s esp_driver_gpio esp_driver_ledc
                                     esp_hw_support esp_timer esp_wifi esp_netif esp_event
                                     nvs_flash mqtt json)
