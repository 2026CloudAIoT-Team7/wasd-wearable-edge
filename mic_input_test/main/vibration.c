#include "vibration.h"

#include <stdint.h>
#include "sdkconfig.h"
#include "driver/gpio.h"
#include "driver/ledc.h"
#include "esp_check.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

#define PWM_MODE LEDC_LOW_SPEED_MODE
#define PWM_CHANNEL LEDC_CHANNEL_0
#define PWM_TIMER LEDC_TIMER_0
#define PWM_BITS LEDC_TIMER_10_BIT
#define PWM_FREQUENCY_HZ 1000
#ifndef CONFIG_WASD_VIBRATION_GPIO
#define CONFIG_WASD_VIBRATION_GPIO 10
#endif

static const char *TAG = "vibration";
static SemaphoreHandle_t output_lock;
static esp_timer_handle_t stop_timer;

static void stop_on_timeout(void *argument)
{
    (void)argument;
    xSemaphoreTake(output_lock, portMAX_DELAY);
    // 만료 콜백을 기다리던 중 새 명령이 타이머를 다시 걸었다면 새 진동을 유지합니다.
    if (!esp_timer_is_active(stop_timer)) {
        const esp_err_t result = ledc_stop(PWM_MODE, PWM_CHANNEL, 0);
        if (result != ESP_OK) {
            ESP_LOGE(TAG, "Motor auto-stop failed: %s", esp_err_to_name(result));
        }
    }
    xSemaphoreGive(output_lock);
}

esp_err_t vibration_init(void)
{
    const int pin = CONFIG_WASD_VIBRATION_GPIO;
    ESP_RETURN_ON_FALSE(GPIO_IS_VALID_OUTPUT_GPIO(pin) && pin != CONFIG_WASD_BOOT_GPIO &&
                        pin != CONFIG_WASD_MIC_BCLK_GPIO && pin != CONFIG_WASD_MIC_WS_GPIO &&
                        pin != CONFIG_WASD_MIC_DATA_GPIO,
                        ESP_ERR_INVALID_ARG, TAG, "Invalid or shared vibration GPIO: %d", pin);

    const ledc_timer_config_t timer = {
        .speed_mode = PWM_MODE,
        .duty_resolution = PWM_BITS,
        .timer_num = PWM_TIMER,
        .freq_hz = PWM_FREQUENCY_HZ,
        .clk_cfg = LEDC_AUTO_CLK,
    };
    ESP_RETURN_ON_ERROR(ledc_timer_config(&timer), TAG, "Motor PWM timer setup failed");

    const ledc_channel_config_t channel = {
        .gpio_num = pin,
        .speed_mode = PWM_MODE,
        .channel = PWM_CHANNEL,
        .intr_type = LEDC_INTR_DISABLE,
        .timer_sel = PWM_TIMER,
        .duty = 0,
    };
    ESP_RETURN_ON_ERROR(ledc_channel_config(&channel), TAG, "Motor PWM channel setup failed");

    output_lock = xSemaphoreCreateMutex();
    if (!output_lock) {
        return ESP_ERR_NO_MEM;
    }
    const esp_timer_create_args_t stop_config = {
        .callback = stop_on_timeout,
        .dispatch_method = ESP_TIMER_TASK,
        .name = "vibration_stop",
    };
    const esp_err_t result = esp_timer_create(&stop_config, &stop_timer);
    if (result != ESP_OK) {
        vSemaphoreDelete(output_lock);
        output_lock = NULL;
        return result;
    }
    ESP_LOGI(TAG, "Motor PWM ready: GPIO %d, %d Hz, active high", pin, PWM_FREQUENCY_HZ);
    return ESP_OK;
}

esp_err_t vibration_stop(void)
{
    if (!stop_timer) {
        return ESP_ERR_INVALID_STATE;
    }
    xSemaphoreTake(output_lock, portMAX_DELAY);
    (void)esp_timer_stop(stop_timer);
    const esp_err_t result = ledc_stop(PWM_MODE, PWM_CHANNEL, 0);
    xSemaphoreGive(output_lock);
    return result;
}

esp_err_t vibration_apply(unsigned int duration_ms, unsigned int intensity)
{
    if (duration_ms < 1 || duration_ms > 10000 || intensity > 100) {
        return ESP_ERR_INVALID_ARG;
    }
    if (intensity == 0) {
        return vibration_stop();
    }
    if (!stop_timer) {
        return ESP_ERR_INVALID_STATE;
    }

    const uint32_t duty = ((1U << PWM_BITS) * intensity + 50U) / 100U;
    xSemaphoreTake(output_lock, portMAX_DELAY);
    (void)esp_timer_stop(stop_timer);
    esp_err_t result = ledc_set_duty(PWM_MODE, PWM_CHANNEL, duty);
    if (result == ESP_OK) {
        result = ledc_update_duty(PWM_MODE, PWM_CHANNEL);
    }
    if (result == ESP_OK) {
        result = esp_timer_start_once(stop_timer, (uint64_t)duration_ms * 1000U);
    }
    if (result != ESP_OK) {
        (void)ledc_stop(PWM_MODE, PWM_CHANNEL, 0);
    }
    xSemaphoreGive(output_lock);
    return result;
}
