set(button_driver "${CMAKE_CURRENT_LIST_DIR}/../../glasses/main")

idf_component_register(SRCS "main.c" "mic_recorder.c" "mqtt_transport.c" "vibration.c"
                            "${button_driver}/boot_button.c"
                       INCLUDE_DIRS "."
                       PRIV_INCLUDE_DIRS "${button_driver}"
                       PRIV_REQUIRES esp_driver_i2s esp_driver_gpio esp_driver_ledc
                                     esp_hw_support esp_timer esp_wifi esp_netif esp_event
                                     nvs_flash mqtt json)
