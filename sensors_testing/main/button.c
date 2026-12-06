#include "button.h"
#include "ble_config.h"

#include <stdint.h>
#include <stdatomic.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_err.h"
#include "esp_system.h"
#include "esp_log.h"
#include "esp_timer.h"

#define BUTTON_POLL_MS     10
#define DEBOUNCE_MS        30
#define MIN_PRESS_MS       50
#define SHORT_PRESS_MAX_MS  500
#define PAIR_DOUBLE_CLICK_MS 600
#define RESET_WARNING_MS   2000
#define LONG_PRESS_MS      5000
#define RESET_CONFIRM_MS   1000

static const char *TAG = "BUTTON";
static atomic_bool leds_sleeping = false;
static atomic_bool wake_pending = false;
static atomic_uint wake_generation = 0;

void button_set_wake_pending(bool pending)
{
    atomic_store(&wake_pending, pending);
    atomic_fetch_add(&wake_generation, 1);
}

static void led_set(bool bt_on, bool pair_on)
{
    gpio_set_level(LED_BT_PIN, bt_on ? LED_ON : LED_OFF);
    gpio_set_level(LED_PAIR_PIN, pair_on ? LED_ON : LED_OFF);
}

static void led_init(void)
{
    gpio_config_t io_conf = {
        .pin_bit_mask = (1ULL << LED_BT_PIN) | (1ULL << LED_PAIR_PIN),
        .mode = GPIO_MODE_OUTPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_DISABLE
    };

    gpio_set_level(LED_BT_PIN, LED_OFF);
    gpio_set_level(LED_PAIR_PIN, LED_OFF);
    ESP_ERROR_CHECK(gpio_config(&io_conf));
    led_set(false, false);
}

void button_init(void)
{
    gpio_config_t io_conf = {
        .pin_bit_mask = (1ULL << BUTTON_PIN),
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_ENABLE,
        .intr_type = GPIO_INTR_DISABLE
    };
    ESP_ERROR_CHECK(gpio_config(&io_conf));
    led_init();
    ESP_LOGI(TAG, "Przycisk GPIO %d (aktywny HIGH), LED GPIO %d i %d (LOW)",
             BUTTON_PIN, LED_BT_PIN, LED_PAIR_PIN);
}

void button_leds_set_sleep(bool sleeping)
{
    atomic_store(&leds_sleeping, sleeping);
    if (sleeping) {
        led_set(false, false);
    }
}

static void led_update(ble_ui_state_t state, bool reset_warning, int64_t phase_ms)
{
    if (atomic_load(&leds_sleeping)) {
        led_set(false, false);
        return;
    }

    // Potwierdzenie resetu ma najwyższy priorytet.
    if (state == BLE_UI_RESET_OK) {
        led_set(true, true);
        return;
    }
    if (state == BLE_UI_RESETTING || reset_warning) {
        led_set(false, (phase_ms / 100) % 2 == 0); // 5 Hz
        return;
    }

    switch (state) {
    case BLE_UI_PAIRING:
        led_set(false, (phase_ms / 250) % 2 == 0); // 2 Hz
        break;
    case BLE_UI_WAITING:
        led_set((phase_ms / 1000) % 2 == 0, false); // 0,5 Hz
        break;
    case BLE_UI_CONNECTED:
        led_set(true, false);
        break;
    case BLE_UI_ERROR:
        
        led_set((phase_ms / 250) % 2 == 0, (phase_ms / 250) % 2 != 0);
        break;
    default:
        led_set(false, false);
        break;
    }
}

void button_task(void *pvParameters)
{
    (void)pvParameters;
    bool raw = gpio_get_level(BUTTON_PIN) == 1;
    bool stable = raw;
 
    bool armed = !stable;
    bool tracking = false;
    bool long_handled = false;
    int64_t now_ms = esp_timer_get_time() / 1000;
    int64_t raw_changed_ms = now_ms;
    int64_t press_started_ms = now_ms;
    int64_t phase_started_ms = now_ms;
    int64_t reset_ok_ms = -1;
    ble_ui_state_t prev_state = BLE_UI_OFF;
    bool prev_warning = false;
    TickType_t poll_ticks = pdMS_TO_TICKS(BUTTON_POLL_MS);
    if (poll_ticks == 0) poll_ticks = 1;

    int64_t first_click_ms = -1;
    bool wait_release = false;
    unsigned seen_generation = atomic_load(&wake_generation);

    while (1) {
        now_ms = esp_timer_get_time() / 1000;
        bool level = gpio_get_level(BUTTON_PIN) == 1;
        unsigned generation = atomic_load(&wake_generation);
        if (atomic_load(&wake_pending) || generation != seen_generation) {
            seen_generation = generation;
            raw = stable = level;
            raw_changed_ms = now_ms;
            tracking = false;
            long_handled = false;
            armed = false;
            wait_release = true;
            first_click_ms = -1;
            vTaskDelay(poll_ticks);
            continue;
        }
        if (level != raw) {
            raw = level;
            raw_changed_ms = now_ms;
        }

      
        // Klik wybudzajacy nie jest gestem BLE, nawet gdy nadal trwa.
        if (wait_release) {
            if (!raw && now_ms - raw_changed_ms >= DEBOUNCE_MS) {
                stable = false;
                armed = true;
                wait_release = false;
            }
        } else if (raw != stable && now_ms - raw_changed_ms >= DEBOUNCE_MS) {
            stable = raw;
            if (stable && armed) {
                tracking = true;
                long_handled = false;
                press_started_ms = raw_changed_ms;
            } else if (!stable) {
                int64_t held_ms = raw_changed_ms - press_started_ms;
                if (tracking && !long_handled) {
                    if (held_ms >= LONG_PRESS_MS) {
                        // Graniczny przypadek: puszczenie tuż po 5 s.
                        ESP_LOGW(TAG, "Reset parowań BLE");
                        first_click_ms = -1;
                        ble_reset_pairing();
                    } else if (held_ms >= MIN_PRESS_MS && held_ms <= SHORT_PRESS_MAX_MS) {
                        if (first_click_ms >= 0 && raw_changed_ms - first_click_ms <= PAIR_DOUBLE_CLICK_MS) {
                            first_click_ms = -1;
                            ESP_LOGI(TAG, "Dwuklik: tryb parowania BLE");
                            ble_enable_pairing_mode();
                        } else {
                            first_click_ms = raw_changed_ms;
                        }
                    } else {
                        first_click_ms = -1;
                    }
                }
                tracking = false;
                armed = true;
            }
        }

        int64_t held_ms = tracking ? now_ms - press_started_ms : 0;
        if (tracking && stable && raw && !long_handled && held_ms >= LONG_PRESS_MS) {
            long_handled = true;
            first_click_ms = -1;
            ESP_LOGW(TAG, "Reset parowań BLE");
            ble_reset_pairing();
        }

        if (first_click_ms >= 0 && now_ms - first_click_ms > PAIR_DOUBLE_CLICK_MS + DEBOUNCE_MS) {
            first_click_ms = -1;
        }

        ble_ui_state_t state = ble_get_ui_state();
        bool warning = tracking && stable && !long_handled && held_ms >= RESET_WARNING_MS;
        if (state != prev_state || warning != prev_warning) {
            phase_started_ms = now_ms;
            prev_state = state;
            prev_warning = warning;
        }
        led_update(state, warning, now_ms - phase_started_ms);

        if (state == BLE_UI_RESET_OK) {
            if (reset_ok_ms < 0) reset_ok_ms = now_ms;
            if (now_ms - reset_ok_ms >= RESET_CONFIRM_MS) {
                esp_restart();
            }
        } else {
            reset_ok_ms = -1;
        }
        vTaskDelay(poll_ticks);
    }
}
