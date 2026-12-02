#include "vibration.h"

#include <stdbool.h>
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
// Keep motor PWM independent of the LEDC timer/channel in camera_config_t.
#define PWM_CHANNEL LEDC_CHANNEL_1
#define PWM_TIMER LEDC_TIMER_1
#define PWM_BITS LEDC_TIMER_10_BIT
#define PWM_FREQUENCY_HZ 1000

static const char *TAG = "vibration";
static SemaphoreHandle_t output_lock;
static esp_timer_handle_t phase_timer;
static uint32_t pending_hold_duty;
static int64_t stop_at_us;

static esp_err_t set_duty(uint32_t duty)
{
    const esp_err_t result = ledc_set_duty(PWM_MODE, PWM_CHANNEL, duty);
    return result == ESP_OK ? ledc_update_duty(PWM_MODE, PWM_CHANNEL) : result;
}

static void advance_on_timeout(void *argument)
{
    (void)argument;
    xSemaphoreTake(output_lock, portMAX_DELAY);
    // A newer request can rearm the timer while an expired callback is waiting for the lock.
    if (!esp_timer_is_active(phase_timer)) {
        const uint32_t hold_duty = pending_hold_duty;
        pending_hold_duty = 0;
        const int64_t remaining_us = stop_at_us - esp_timer_get_time();
        if (hold_duty > 0 && remaining_us > 0) {
            esp_err_t result = set_duty(hold_duty);
            if (result == ESP_OK) {
                result = esp_timer_start_once(phase_timer, (uint64_t)remaining_us);
            }
            if (result == ESP_OK) {
                xSemaphoreGive(output_lock);
                return;
            }
            ESP_LOGE(TAG, "Motor hold failed: %s", esp_err_to_name(result));
        }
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

    const gpio_config_t idle_output = {
        .pin_bit_mask = 1ULL << pin,
        .mode = GPIO_MODE_OUTPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_ENABLE,
        .intr_type = GPIO_INTR_DISABLE,
    };
    ESP_RETURN_ON_ERROR(gpio_set_level(pin, 0), TAG, "Motor idle level setup failed");
    ESP_RETURN_ON_ERROR(gpio_config(&idle_output), TAG, "Motor idle output setup failed");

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
    const esp_timer_create_args_t phase_config = {
        .callback = advance_on_timeout,
        .dispatch_method = ESP_TIMER_TASK,
        .name = "vibration_phase",
    };
    const esp_err_t result = esp_timer_create(&phase_config, &phase_timer);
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
    if (!phase_timer) {
        return ESP_ERR_INVALID_STATE;
    }
    xSemaphoreTake(output_lock, portMAX_DELAY);
    (void)esp_timer_stop(phase_timer);
    pending_hold_duty = 0;
    stop_at_us = 0;
    const esp_err_t result = ledc_stop(PWM_MODE, PWM_CHANNEL, 0);
    xSemaphoreGive(output_lock);
    return result;
}

esp_err_t vibration_apply(unsigned int duration_ms, unsigned int intensity)
{
    return vibration_apply_with_startup(duration_ms, intensity, 0);
}

esp_err_t vibration_apply_with_startup(unsigned int duration_ms, unsigned int intensity, unsigned int startup_ms)
{
    if (duration_ms < 1 || duration_ms > 10000 || intensity > 100 || startup_ms > duration_ms) {
        return ESP_ERR_INVALID_ARG;
    }
    if (intensity == 0) {
        return vibration_stop();
    }
    if (!phase_timer) {
        return ESP_ERR_INVALID_STATE;
    }

    const uint32_t duty = ((1U << PWM_BITS) * intensity + 50U) / 100U;
    const bool use_startup = startup_ms > 0 && intensity < 100;
    xSemaphoreTake(output_lock, portMAX_DELAY);
    (void)esp_timer_stop(phase_timer);
    pending_hold_duty = use_startup && startup_ms < duration_ms ? duty : 0;
    esp_err_t result = set_duty(use_startup ? (1U << PWM_BITS) : duty);
    if (result == ESP_OK) {
        stop_at_us = esp_timer_get_time() + (int64_t)duration_ms * 1000;
        const unsigned int first_phase_ms = use_startup ? startup_ms : duration_ms;
        result = esp_timer_start_once(phase_timer, (uint64_t)first_phase_ms * 1000U);
    }
    if (result != ESP_OK) {
        pending_hold_duty = 0;
        (void)ledc_stop(PWM_MODE, PWM_CHANNEL, 0);
    }
    xSemaphoreGive(output_lock);
    return result;
}
