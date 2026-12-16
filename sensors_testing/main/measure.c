#include "measure.h"
#include "normalize.h"
#include "gsm.h"
#include "button.h"
#include "esp_timer.h" 

#include <math.h> 
#include <string.h> 
#include <stdatomic.h>

#include "h3lis331dl_reg.h"
#include "lsm6dsv16x_reg.h"
#include "driver/spi_master.h"
#include "driver/gpio.h"
#include "esp_log.h"
#include "esp_event.h"     
#include "nmea_parser.h"
#include "esp_sleep.h"
#include "esp_wifi.h"
#include "freertos/queue.h"
#include "driver/uart.h"



// test - wybudzenie po zakonczeniu timera
#define IMU_WAKE_TEST_TIMER 0
// 1 - minimalny prog testowy, 0 - prog ze zmiennej
#define IMU_WAKE_TEST_THRESHOLD 0

#define CRASH_DEBOUNCE_MS 2  // Wymagany czas trwania przeciazenia w ms

static const char *TAG = "Sensors_Engine";

static bool imu_wake_ready = false;

static atomic_bool keep_awake = false;

#define BUF_SIZE (1024)

#define GPS_UART_NUM UART_NUM_2 

bool config_enable_sleep = true;

bool is_gps_connected = false;

//stm struct
static stmdev_ctx_t accel_ctx;
static stmdev_ctx_t imu_ctx;

//SPI device handle + cs pin
static sensor_spi_handle_t accel_hardware;
static sensor_spi_handle_t imu_hardware;

//latest gps data
static float current_lat = 0.0f;
static float current_lon = 0.0f;
//czy gps polaczyl sie z satelita
static bool current_fix = false;

//bufor kolowy - przechowuje ostatnie pomiary
static global_data_t pre_hit_buffer[PRE_HIT_BUFFER_SIZE];

//indeks pozycji, ktora zaraz zaktualizujemy
static int pre_hit_index = 0;
static int pre_hit_count = 0;

static TaskHandle_t sensors_task_handle = NULL;
static bool h3lis_valid = false, h3lis_fresh = false;
static bool imu_valid = false, imu_fresh = false;
static bool imu_sflp_ready = false;
static bool h3lis_configured = false, imu_configured = false;
static bool imu_reset_cache = false;
static unsigned h3lis_sample_count = 0, h3lis_overrun_count = 0;

// Orientacyjne wartosci awaryjne z telemetry_data(1).csv PO odwroceniu X.
// Przy kazdym starcie zastepuje je kalibracja w bezruchu, jesli sie powiedzie.
static vector3d_t h3lis_bias = {0.444f, -0.368f, 2.059f};
static void accel_calibrate(void);



// zmienne konfiguracyjne
float crash_threshold_g = 2.0f;   // prog zderzenia
float config_wake_ths_g = 1.5f;   // prog wybudzenia 
float config_sleep_ths_g = 1.1f;  // prog uspiennia
int config_idle_time_s = 60;      // Wymagany czas bezruchu w sekundach

//jak czesto mierzymy czujniki
int config_sensor_loop_ms = 1;

// Zmienne stanu zasilania i liczników
static int seconds_in_immobility = 0;
//dzielnik czestotliwosci
static int loop_counter_1s = 0;

bool get_gps_hardware_status(void) {
    return is_gps_connected;
}

//latest data from gps
void get_last_gps_data(float *lat, float *lon, bool *fix) {
    *lat = current_lat;
    *lon = current_lon;
    *fix = current_fix;
}



void set_keep_awake(bool enabled)
{
    atomic_store(&keep_awake, enabled);

    ESP_LOGI(TAG, "AWAKE: %s",  enabled ? "ON" : "OFF");
}

bool get_keep_awake(void)
{
    return atomic_load(&keep_awake);
}





static int32_t sensor_write(void *handle, uint8_t header, const uint8_t *bufp, uint16_t len)
{
    sensor_spi_handle_t *sensor = (sensor_spi_handle_t *)handle;

    if (sensor->cs_pin == PIN_ACCEL_CS && len > 1) {
        header |= 0x40; 
    }

    if (len > 16) return -1;
    uint8_t tx_data[1 + 16]; 
    tx_data[0] = header;

    //desc, src, bytes
    memcpy(&tx_data[1], bufp, len);

    spi_transaction_t trans ={
        .length = (1 + len) * 8, 
        .tx_buffer = tx_data,
        .rx_buffer = NULL 
    };

    return spi_device_polling_transmit(sensor->spi_handle, &trans) == ESP_OK ? 0 : -1;
}


static int32_t sensor_read(void *handle, uint8_t reg, uint8_t *bufp, uint16_t len)
{

    //reg - adres rejestru(w czujniku), z ktorego czytamy dane
    sensor_spi_handle_t *sensor = (sensor_spi_handle_t *)handle;
    //najstarszy bit w bajcie adresowym - odczyt danych

    //header - adres rejestru + polecenie, co chcemy zrobic z rejestrem
    uint8_t header = reg | 0x80;

    if (sensor->cs_pin == PIN_ACCEL_CS && len > 1) {
        header |= 0x40; //auto increment address while reading
    }
    //header + 16 bytes
    if (len > 16) return -1;
    uint8_t tx_data[16+1] = {0};
    uint8_t rx_data[16+1] = {0};
    tx_data[0] = header;

    spi_transaction_t trans= {
        .length = (1 + len)*8,
        .tx_buffer = tx_data,
        .rx_buffer = rx_data
    };

    if(spi_device_polling_transmit(sensor->spi_handle, &trans) != ESP_OK) {
        return -1;
    }

    //rx_data[0] - rubbish, because device didn't read header yet
    memcpy(bufp, &rx_data[1], len);
    return 0;
}

void accel_set()
{

    esp_err_t ret;
    spi_device_handle_t spi_accel_handle;

    spi_device_interface_config_t devcfg_accel = {
        .clock_speed_hz = 5 * 1000 * 1000, 
        .mode = 3, 
        .spics_io_num = PIN_ACCEL_CS, 
        .queue_size = 7
    };
    ret = spi_bus_add_device(SPI2_HOST, &devcfg_accel, &spi_accel_handle);
    ESP_ERROR_CHECK(ret);

    accel_hardware.spi_handle = spi_accel_handle;
    accel_hardware.cs_pin = PIN_ACCEL_CS;
    accel_ctx.handle = (void*)&accel_hardware;
    accel_ctx.write_reg = sensor_write;
    accel_ctx.read_reg = sensor_read;

    uint8_t whoamI = 0;
    h3lis331dl_device_id_get(&accel_ctx, &whoamI);
    if(whoamI != H3LIS331DL_ID) { 
        ESP_LOGE(TAG, "Akcelerometr nie został znaleziony! Odczytane ID: 0x%02X", whoamI);
    } else {
        ESP_LOGI(TAG, "Akcelerometr H3LIS331DL wykryty poprawnie.");
    }

    // Zaladuj fabryczne trymowanie przed konfiguracja.
    h3lis331dl_boot_set(&accel_ctx, PROPERTY_ENABLE);
    vTaskDelay(pdMS_TO_TICKS(10) > 0 ? pdMS_TO_TICKS(10) : 1);

    // Wymagany zakres +/-200 g i ODR 1 kHz.
    h3lis_configured =
        h3lis331dl_data_rate_set(&accel_ctx, H3LIS331DL_ODR_1kHz) == 0 &&
        h3lis331dl_full_scale_set(&accel_ctx, H3LIS331DL_200g) == 0 &&
        h3lis331dl_block_data_update_set(&accel_ctx, PROPERTY_ENABLE) == 0;
    h3lis331dl_dr_t configured_odr;
    h3lis331dl_fs_t configured_fs;
    if (h3lis_configured) {
        h3lis_configured =
            h3lis331dl_data_rate_get(&accel_ctx, &configured_odr) == 0 &&
            h3lis331dl_full_scale_get(&accel_ctx, &configured_fs) == 0 &&
            configured_odr == H3LIS331DL_ODR_1kHz &&
            configured_fs == H3LIS331DL_200g;
    }
    if (!h3lis_configured)
        ESP_LOGE(TAG, "H3LIS 1 kHz / 200 g configuration failed");

    uint8_t reg_val = 0;

    h3lis331dl_read_reg(&accel_ctx, 0x22, &reg_val, 1);
    reg_val |= 0x82; 
    h3lis331dl_write_reg(&accel_ctx, 0x22, &reg_val, 1);

  }

static bool imu_configure_wakeup(void)
{
    const float step_g = 0.0625f;
    float threshold_g = IMU_WAKE_TEST_THRESHOLD ? 0.25f : config_wake_ths_g;
    if (!isfinite(threshold_g) || threshold_g <= 0.0f) {
        ESP_LOGE(TAG, "Nieprawidlowy prog Wake-Up");
        return false;
    }

    lsm6dsv16x_act_thresholds_t wu = {0};
    wu.inactivity_cfg.wu_inact_ths_w = 3;
    wu.threshold = (uint8_t)roundf(fminf(63.0f, fmaxf(1.0f, threshold_g / step_g)));
    wu.duration = 0;

    lsm6dsv16x_interrupt_mode_t irq = {0};
    irq.enable = 1;
    irq.lir = 1;

    lsm6dsv16x_pin_int_route_t pin_int = {0};
    pin_int.wakeup = PROPERTY_ENABLE;

    if (lsm6dsv16x_filt_wkup_act_feed_set(&imu_ctx, LSM6DSV16X_WK_FEED_HIGH_PASS) != 0 ||
        lsm6dsv16x_act_thresholds_set(&imu_ctx, &wu) != 0 ||
        lsm6dsv16x_pin_int1_route_set(&imu_ctx, &pin_int) != 0 ||
        lsm6dsv16x_interrupt_enable_set(&imu_ctx, irq) != 0) 
    {
        ESP_LOGE(TAG, "Blad konfiguracji Wake-Up IMU (SPI)");
        return false;
    }

    ESP_LOGI(TAG, "Wake-Up IMU: prog %.4f g, INT1 GPIO%d, latch", wu.threshold * step_g, PIN_IMU_INT1);
    return true;
}

void imu_set()
{

    esp_err_t ret;
    spi_device_handle_t spi_imu_handle;

    spi_device_interface_config_t devcfg_imu = {
        .clock_speed_hz = 5 * 1000 * 1000, 
        .mode = 3,                         
        .spics_io_num = PIN_IMU_CS,        
        .queue_size = 7
    };

    ret = spi_bus_add_device(SPI2_HOST, &devcfg_imu, &spi_imu_handle);
    ESP_ERROR_CHECK(ret);

    imu_hardware.spi_handle = spi_imu_handle;
    imu_hardware.cs_pin = PIN_IMU_CS;
    imu_ctx.handle = (void*)&imu_hardware;
    imu_ctx.write_reg = sensor_write;
    imu_ctx.read_reg = sensor_read;

    uint8_t whoamI = 0;
    lsm6dsv16x_device_id_get(&imu_ctx, &whoamI);
    if(whoamI != LSM6DSV16X_ID) {
        ESP_LOGE(TAG, "IMU nie zostało znalezione! Odczytane ID: 0x%02X", whoamI);
    } else {
        ESP_LOGI(TAG, "IMU LSM6DSV16X wykryte poprawnie.");
    }

    // ustawienia imu
    imu_configured =
        lsm6dsv16x_xl_data_rate_set(&imu_ctx, LSM6DSV16X_ODR_AT_960Hz) == 0 &&
        lsm6dsv16x_gy_data_rate_set(&imu_ctx, LSM6DSV16X_ODR_AT_960Hz) == 0 &&
        lsm6dsv16x_xl_full_scale_set(&imu_ctx, LSM6DSV16X_16g) == 0 &&
        lsm6dsv16x_gy_full_scale_set(&imu_ctx, LSM6DSV16X_4000dps) == 0 &&
        lsm6dsv16x_block_data_update_set(&imu_ctx, PROPERTY_ENABLE) == 0;

    // W funkcji imu_set() po ustawieniu ODR i FS:
    lsm6dsv16x_filt_settling_mask_t mask = {0};
    mask.drdy = PROPERTY_ENABLE;
    lsm6dsv16x_filt_settling_mask_set(&imu_ctx, mask);

    // Wlaczenie LPF2 dla akcelerometru z odcieciem ODR/20 (~48 Hz)
    lsm6dsv16x_filt_xl_lp2_set(&imu_ctx, PROPERTY_ENABLE);
    lsm6dsv16x_filt_xl_lp2_bandwidth_set(&imu_ctx, LSM6DSV16X_XL_MEDIUM); // lub LSM6DSV16X_XL_MEDIUM


    if (!imu_configured)
        ESP_LOGE(TAG, "IMU 960 Hz / 16 g configuration failed");
    lsm6dsv16x_fifo_sflp_raw_t sflp = {0};
    sflp.game_rotation = 1;
    imu_sflp_ready =
        imu_configured &&
        lsm6dsv16x_fifo_sflp_batch_set(&imu_ctx, sflp) == 0 &&
        lsm6dsv16x_fifo_mode_set(&imu_ctx, LSM6DSV16X_STREAM_MODE) == 0 &&
        lsm6dsv16x_sflp_data_rate_set(&imu_ctx, LSM6DSV16X_SFLP_120Hz) == 0 &&
        lsm6dsv16x_sflp_game_rotation_set(&imu_ctx, PROPERTY_ENABLE) == 0;
    if (!imu_sflp_ready)
        ESP_LOGE(TAG, "SFLP FIFO configuration failed");
    
    gpio_config_t io_conf = {
        .pin_bit_mask = (1ULL << PIN_IMU_INT1),
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_ENABLE,
        .intr_type = GPIO_INTR_DISABLE
    };
    ESP_ERROR_CHECK(gpio_config(&io_conf));

    imu_wake_ready = imu_configure_wakeup();

}

void sensors_set(bool GPS_on)
{
    ESP_LOGI(TAG, "Konfiguracja czujników");
    esp_err_t ret;
    
    //magistrala spi
    spi_bus_config_t buscfg = {
        .miso_io_num = PIN_MISO,
        .mosi_io_num = PIN_MOSI,
        .sclk_io_num = PIN_SCLK,
        .quadwp_io_num = -1, 
        .quadhd_io_num = -1, 
        .max_transfer_sz = 32
    };

    ret = spi_bus_initialize(SPI2_HOST, &buscfg, SPI_DMA_CH_AUTO);
    ESP_ERROR_CHECK(ret); 

    accel_set();
    imu_set();
    accel_calibrate();


    if(GPS_on) {
        gps_start();
    }

}

static bool wake_other_requested(void)
{
    return (imu_wake_ready && gpio_get_level(PIN_IMU_INT1)) || get_keep_awake() || is_phone_connected || !config_enable_sleep;
}

void sensors_enter_light_sleep(void)
{
    if (get_keep_awake() || is_phone_connected || !config_enable_sleep) {
        return;
    }

    if (!gsm_suspend()) {
        ESP_LOGI(TAG, "Sleep odroczony: GSM zajety");
        return;
    }

    bool imu_armed = false;
    bool button_armed = false;
    bool timer_armed = false;
    bool slept = false;

    esp_err_t err;
    lsm6dsv16x_all_sources_t sources = {0};

    button_set_wake_pending(true);
    button_leds_set_sleep(true);

    do {
        if (get_keep_awake() || is_phone_connected || !config_enable_sleep) {
            break;
        }

        // Awaria konfiguracji IMU nie blokuje wybudzania przyciskiem.
        imu_wake_ready = imu_configure_wakeup();

        if (imu_wake_ready &&
            lsm6dsv16x_all_sources_get(&imu_ctx, &sources) != 0) {
            ESP_LOGE(TAG, "Nie mozna wyczyscic przerwania IMU");
            imu_wake_ready = false;
        }

        if (imu_wake_ready) {
            err = gpio_wakeup_enable(
                PIN_IMU_INT1, GPIO_INTR_HIGH_LEVEL
            );

            if (err == ESP_OK) {
                imu_armed = true;
            } else {
                ESP_LOGE(TAG, "IMU wake: %s", esp_err_to_name(err));
            }
        }

        err = gpio_wakeup_enable( BUTTON_PIN, GPIO_INTR_HIGH_LEVEL );

        if (err != ESP_OK) {
            ESP_LOGE(TAG, "Button wake: %s", esp_err_to_name(err));
            break;
        }

        button_armed = true;

        err = esp_sleep_enable_gpio_wakeup();

        if (err != ESP_OK) {
            ESP_LOGE(TAG, "GPIO wake: %s", esp_err_to_name(err));
            break;
        }

#if IMU_WAKE_TEST_TIMER
        err = esp_sleep_enable_timer_wakeup(15000000ULL);

        if (err != ESP_OK) {
            ESP_LOGE(TAG, "Timer wake: %s", esp_err_to_name(err));
            break;
        }

        timer_armed = true;
#endif

        // Nie zasypiaj z aktywnym wejsciem przycisku.
        if (gpio_get_level(BUTTON_PIN) || wake_other_requested()) {
            break;
        }

        ESP_LOGI(TAG, "LIGHT SLEEP: IMU GPIO39 lub przycisk GPIO19");

        uart_wait_tx_idle_polling(CONFIG_ESP_CONSOLE_UART_NUM);

        err = esp_light_sleep_start();

        if (err == ESP_OK) {
            slept = true;
            esp_sleep_wakeup_cause_t cause = esp_sleep_get_wakeup_cause();

            int imu_level = gpio_get_level(PIN_IMU_INT1);
            int button_level = gpio_get_level(BUTTON_PIN);

            ESP_LOGI(TAG, "WYBUDZENIE: cause=%d, IMU=%d, BUTTON=%d",
                     (int)cause, imu_level, button_level);

            if (cause == ESP_SLEEP_WAKEUP_GPIO && button_level) {
                ESP_LOGI(TAG, "WYBUDZENIE: przycisk GPIO19");
            }
        } else {
            ESP_LOGW(TAG, "Light sleep: %s", esp_err_to_name(err));
        }

    } while (0);

    // Czyszczenie zasobow niezaleznie od wyniku usypiania.
    if (imu_armed) {
        gpio_wakeup_disable(PIN_IMU_INT1);
    }

    if (button_armed) {
        gpio_wakeup_disable(BUTTON_PIN);
    }

    if (imu_armed || button_armed) {
        esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_GPIO);
    }

    if (timer_armed) {
        esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_TIMER);
    }

    if (imu_wake_ready) {
        lsm6dsv16x_all_sources_get(&imu_ctx, &sources);
    }

    // Nie stosuj orientacji zapisanej w FIFO podczas uspienia.
    if (slept && imu_sflp_ready) {
        if (lsm6dsv16x_fifo_mode_set(&imu_ctx, LSM6DSV16X_BYPASS_MODE) != 0 ||
            lsm6dsv16x_fifo_mode_set(&imu_ctx, LSM6DSV16X_STREAM_MODE) != 0)
            imu_sflp_ready = false;
        imu_reset_cache = true;
    }

    button_leds_set_sleep(false);
    button_set_wake_pending(false);

    gsm_resume();
}


// Surowe dane H3LIS pozostaja w g; brak komunikacji -> (0,0,0).
// Brak nowej probki nie jest awaria. Krotko przechowujemy ostatnia.
vector3d_t accel_get(void)
{
    static vector3d_t last_data = {0};
    static int64_t last_sample_us = 0;
    int16_t raw[3] = {0};
    h3lis331dl_status_reg_t status = {0};

    const int64_t now = esp_timer_get_time();

    h3lis_fresh = false;

    if (!h3lis_configured ||
        h3lis331dl_status_reg_get(&accel_ctx, &status) != 0)
    {
        goto communication_error;
    }

    if (!status.zyxda) {
        if (!h3lis_valid || now - last_sample_us > 20000)
            goto communication_error;
        return last_data;
    }

    if (h3lis331dl_acceleration_raw_get(&accel_ctx, raw) != 0)
        goto communication_error;

    last_data.x = h3lis331dl_from_fs200_to_mg(raw[0]) / 1000.0f;
    last_data.y = h3lis331dl_from_fs200_to_mg(raw[1]) / 1000.0f;
    last_data.z = h3lis331dl_from_fs200_to_mg(raw[2]) / 1000.0f;
    last_sample_us = now;
    h3lis_valid = true;
    h3lis_fresh = true;
    ++h3lis_sample_count;
    if (status.zyxor)
        ++h3lis_overrun_count;
    return last_data;

communication_error:
    h3lis_valid = false;
    last_data = (vector3d_t){0};
    last_sample_us = 0;
    return last_data;
}

// Korekta fizycznego ulozenia osi, przed kalibracja i obrotem.
// Zakladamy, ze jedynie os X H3LIS ma przeciwny znak do IMU.
vector3d_t h3lis_align_axes(vector3d_t data)
{
    data.x = -data.x;
    return data;
}

vector3d_t accel_get_calibrated(void)
{
    vector3d_t data = accel_get();
    if (!h3lis_valid)
        return (vector3d_t){0};

    data = h3lis_align_axes(data);
    data.x -= h3lis_bias.x;
    data.y -= h3lis_bias.y;
    data.z -= h3lis_bias.z;
    return data;
}

bool h3lis_sample_is_valid(void)
{
    return h3lis_valid;
}

bool imu_accel_is_valid(void)
{
    return imu_valid;
}

// IEEE 754 binary16 -> float, format skladowych SFLP w FIFO.
static float decode_fp16(uint16_t word)
{
    const unsigned exponent = (word >> 10) & 31u;
    const unsigned fraction = word & 1023u;
    if (exponent == 31u)
        return NAN;
    float value = exponent == 0u
        ? ldexpf((float)fraction, -24)
        : ldexpf((float)(1024u + fraction), (int)exponent - 25);
    return (word & 0x8000u) ? -value : value;
}

static bool decode_quaternion(const uint8_t bytes[6], imu_data *data)
{
    float x = decode_fp16((uint16_t)bytes[0] | ((uint16_t)bytes[1] << 8));
    float y = decode_fp16((uint16_t)bytes[2] | ((uint16_t)bytes[3] << 8));
    float z = decode_fp16((uint16_t)bytes[4] | ((uint16_t)bytes[5] << 8));
    float sum = x*x + y*y + z*z;
    // Niewielki blad zaokraglenia FP16 jest dopuszczalny.
    if (!isfinite(sum) || sum > 1.02f)
        return false;
    if (sum > 1.0f) {
        const float k = 1.0f / sqrtf(sum);
        x *= k;
        y *= k;
        z *= k;
        sum = 1.0f;
    }
    data->quat.x = x;
    data->quat.y = y;
    data->quat.z = z;
    data->quat.w = sqrtf(fmaxf(0.0f, 1.0f - sum));
    return true;
}

imu_data imu_get(void)
{
    static imu_data last_data = {0};
    static int64_t last_xl_us = 0, last_gy_us = 0;
    static int64_t last_fifo_poll_us = 0, last_quat_us = 0;
    lsm6dsv16x_all_sources_t status = {0};
    int16_t raw_xl[3] = {0}, raw_gy[3] = {0};
    const int64_t now = esp_timer_get_time();

    imu_fresh = false;

    if (imu_reset_cache) {
        imu_reset_cache = false;
        last_data = (imu_data){0};

        last_xl_us = last_gy_us =
            last_quat_us = last_fifo_poll_us = 0;

        imu_valid = false;
    }
    
    if (!imu_configured ||
        lsm6dsv16x_all_sources_get(&imu_ctx, &status) != 0)
    {
        goto communication_error;
    }

    if (status.drdy_xl) {
        if (lsm6dsv16x_acceleration_raw_get(&imu_ctx, raw_xl) != 0)
            goto communication_error;
        last_data.accel.x = lsm6dsv16x_from_fs16_to_mg(raw_xl[0]) / 1000.0f;
        last_data.accel.y = lsm6dsv16x_from_fs16_to_mg(raw_xl[1]) / 1000.0f;
        last_data.accel.z = lsm6dsv16x_from_fs16_to_mg(raw_xl[2]) / 1000.0f;
        last_xl_us = now;
        imu_fresh = true;
    }
    if (status.drdy_gy) {
        if (lsm6dsv16x_angular_rate_raw_get(&imu_ctx, raw_gy) != 0)
            goto communication_error;
        last_data.gyro.x = lsm6dsv16x_from_fs4000_to_mdps(raw_gy[0]) / 1000.0f;
        last_data.gyro.y = lsm6dsv16x_from_fs4000_to_mdps(raw_gy[1]) / 1000.0f;
        last_data.gyro.z = lsm6dsv16x_from_fs4000_to_mdps(raw_gy[2]) / 1000.0f;
        last_gy_us = now;
    }

    // SFLP 120 Hz, FIFO kontrolujemy co ok. 4 ms. Przy opoznieniu
    // oprozniamy maks. 4 rekordy na petle, aby nie blokowac akwizycji.
    if (imu_sflp_ready && now - last_fifo_poll_us >= 4000) {
        last_fifo_poll_us = now;
        lsm6dsv16x_fifo_status_t fifo_status = {0};
        if (lsm6dsv16x_fifo_status_get(&imu_ctx, &fifo_status) != 0)
            goto communication_error;
        unsigned n = fifo_status.fifo_level;
        if (n > 4)
            n = 4;
        for (unsigned i = 0; i < n; ++i) {
            lsm6dsv16x_fifo_out_raw_t record = {0};
            if (lsm6dsv16x_fifo_out_raw_get(&imu_ctx, &record) != 0)
                goto communication_error;
            if (record.tag == LSM6DSV16X_SFLP_GAME_ROTATION_VECTOR_TAG &&
                decode_quaternion(record.data, &last_data))
                last_quat_us = now;
        }
    }

    imu_valid = last_xl_us != 0 && now - last_xl_us <= 20000;
    if (!imu_valid) {
        last_data.accel.x = 0;
        last_data.accel.y = 0;
        last_data.accel.z = 0;
    }
    if (last_gy_us == 0 || now - last_gy_us > 20000) {
        last_data.gyro.x = 0;
        last_data.gyro.y = 0;
        last_data.gyro.z = 0;
    }
    if (!imu_valid || last_quat_us == 0 || now - last_quat_us > 100000) {
        last_data.quat.x = 0;
        last_data.quat.y = 0;
        last_data.quat.z = 0;
        last_data.quat.w = 0;
    }
    return last_data;

communication_error:
    imu_valid = false;
    imu_fresh = false;
    last_data = (imu_data){0};
    last_xl_us = last_gy_us = last_quat_us = 0;
    return last_data;
}

// Kalibracja jednopunktowa 256 par swiezych probek w bezruchu.
// Oba wektory musza byc w TYCH SAMYCH lokalnych osiach.
static void accel_calibrate(void)
{
    vector3d_t total = {0}, first_imu = {0};
    unsigned samples = 0;
    const TickType_t delay = pdMS_TO_TICKS(2) > 0 ? pdMS_TO_TICKS(2) : 1;

    for (unsigned attempt = 0; samples < 256 && attempt < 1200; ++attempt) {
        vTaskDelay(delay);
        vector3d_t h = h3lis_align_axes(accel_get());
        imu_data imu_raw = imu_get();
        vector3d_t i = {imu_raw.accel.x, imu_raw.accel.y, imu_raw.accel.z};
        if (!h3lis_valid || !imu_valid || !h3lis_fresh || !imu_fresh)
            continue;
        const float i2 = i.x*i.x + i.y*i.y + i.z*i.z;
        const float g2 = imu_raw.gyro.x*imu_raw.gyro.x +
                         imu_raw.gyro.y*imu_raw.gyro.y +
                         imu_raw.gyro.z*imu_raw.gyro.z;
        if (i2 < 0.85f*0.85f || i2 > 1.15f*1.15f || g2 > 9.0f) {
            samples = 0;
            total = (vector3d_t){0};
            continue;
        }
        if (samples == 0)
            first_imu = i;
        float dx = i.x - first_imu.x, dy = i.y - first_imu.y, dz = i.z - first_imu.z;
        if (dx*dx + dy*dy + dz*dz > 0.01f) {
            total = (vector3d_t){0};
            samples = 0;
            continue;
        }
        total.x += h.x - i.x;
        total.y += h.y - i.y;
        total.z += h.z - i.z;
        ++samples;
    }

    if (samples == 256) {
        h3lis_bias.x = total.x / samples;
        h3lis_bias.y = total.y / samples;
        h3lis_bias.z = total.z / samples;
        ESP_LOGI(TAG, "H3LIS bias (aligned) X=%.3f Y=%.3f Z=%.3f g",
                 h3lis_bias.x, h3lis_bias.y, h3lis_bias.z);
    } else {
        ESP_LOGW(TAG, "H3LIS calibration failed - fallback offset from previous CSV");
    }
}


static void process_inactivity_and_sleep(const global_data_t *frame, int loops_per_second)
{
    // Blokada usypiania
    if (get_keep_awake() ||  is_phone_connected || !config_enable_sleep) 
    {
        seconds_in_immobility = 0;
        loop_counter_1s = 0;
        return;
    }

    if (!imu_valid) {
        seconds_in_immobility = 0;
        loop_counter_1s = 0;
        return;
    }

    float imu_x = frame->accel_imu.x;
    float imu_y = frame->accel_imu.y;
    float imu_z = frame->accel_imu.z;

    float imu_total_g = sqrtf(
        imu_x * imu_x +
        imu_y * imu_y +
        imu_z * imu_z
    );


    loop_counter_1s++;

    if (loop_counter_1s >= loops_per_second) {

        loop_counter_1s = 0;

        if (imu_total_g < config_sleep_ths_g) {

            seconds_in_immobility++;

            ESP_LOGI(TAG, "Czas w bezruchu: %d / %d s", seconds_in_immobility, config_idle_time_s);

        } else {
            seconds_in_immobility = 0;
        }
    }

    if (seconds_in_immobility >= config_idle_time_s) {

        if (config_enable_sleep && !is_phone_connected &&  !get_keep_awake()) {

            ESP_LOGW(TAG, "BRAK RUCHU I BRAK BLE -> LIGHT SLEEP");

            sensors_enter_light_sleep();
        }

        seconds_in_immobility = 0;
        loop_counter_1s = 0;
    }
}

static bool queue_hit_sample(const global_data_t *frame)
{
    TickType_t wait = pdMS_TO_TICKS(10);
    if (wait == 0) wait = 1;
    return data_queue != NULL && xQueueSend(data_queue, frame, wait) == pdTRUE;
}


static void handle_crash_event(
    global_data_t *current_frame, float impact_g)
{
    static global_data_t post_hit_buffer[POST_HIT_SAMPLES];

    TickType_t last_wake_time = xTaskGetTickCount();
    TickType_t period_ticks = pdMS_TO_TICKS(config_sensor_loop_ms);
    if (period_ticks == 0) period_ticks = 1;

    seconds_in_immobility = 0;
    loop_counter_1s = 0;

    //natychmiastowa rejestracja POST-HIT
    for (int i = 0; i < POST_HIT_SAMPLES; i++) {

        if (xTaskDelayUntil(&last_wake_time, period_ticks) == pdFALSE)
        {
            // Przekroczono czas pojedynczej iteracji
            vTaskDelay(1);

            // Ponowna synchronizacja czasu
            last_wake_time = xTaskGetTickCount();
        }

        post_hit_buffer[i] = convert_to_global_frame();

        post_hit_buffer[i].packet_type = (i == POST_HIT_SAMPLES - 1) ? PACKET_HIT_END : PACKET_POST_HIT;
    }

    ESP_LOGW(TAG, "!!! DETEKCJA ZDERZENIA: Wykryto %.2f G !!!", impact_g);

    int lost_pre = 0;
    int lost_post = 0;

    // Kolejkowanie PRE-HIT
    int read_idx = (pre_hit_count < PRE_HIT_BUFFER_SIZE) ? 0 : pre_hit_index;

    for (int i = 0; i < pre_hit_count; i++) {

        global_data_t pre_frame = pre_hit_buffer[read_idx];

        pre_frame.packet_type = PACKET_PRE_HIT;

        if (!queue_hit_sample(&pre_frame))
            lost_pre++;

        read_idx = (read_idx + 1) % PRE_HIT_BUFFER_SIZE;
    }

    // Kolejkowanie HIT
    current_frame->packet_type = PACKET_HIT;

    bool hit_queued = queue_hit_sample(current_frame);

    // Kolejkowanie POST-HIT
    bool end_queued = false;

    for (int i = 0; i < POST_HIT_SAMPLES; i++) {

        bool queued = queue_hit_sample(&post_hit_buffer[i]);

        if (!queued)
            lost_post++;

        if (post_hit_buffer[i].packet_type == PACKET_HIT_END) {

            end_queued = queued;
        }
    }

    ESP_LOGI(TAG, "HIT QUEUE: PRE=%d/%d HIT=%d POST+END=%d/%d END=%d",
        pre_hit_count - lost_pre,
        pre_hit_count,
        (int)hit_queued,
        POST_HIT_SAMPLES - lost_post,
        POST_HIT_SAMPLES,
        (int)end_queued);

    if (lost_pre || lost_post || !hit_queued) {

        ESP_LOGW(TAG, "Utracone ramki HIT: PRE=%d HIT=%d POST+END=%d", lost_pre, !hit_queued, lost_post);
    }

    pre_hit_index = 0;
    pre_hit_count = 0;
}

static void handle_normal_event(const global_data_t *current_frame)
{
    pre_hit_buffer[pre_hit_index] = *current_frame;
    pre_hit_index = (pre_hit_index + 1) % PRE_HIT_BUFFER_SIZE;

    if (pre_hit_count < PRE_HIT_BUFFER_SIZE) {
        pre_hit_count++;
    }

    //downsampling
    static int normal_tx_divider = 0;
    if (++normal_tx_divider >=  (150 / config_sensor_loop_ms)) {
        normal_tx_divider = 0;
        if (data_queue != NULL) {
            xQueueSend(data_queue, current_frame, 0);
        }
    }

}



// Wybor czujnika dotyczy WYLACZNIE detekcji zderzenia.
// Wysylane struktury accel_h3lis i accel_imu nie sa modyfikowane.
#define IMU_SWITCH_G      15.5f


static float acceleration_magnitude(vector3d_t a)
{
    return sqrtf(a.x*a.x + a.y*a.y + a.z*a.z);
}

static float select_impact_g(const global_data_t *frame,
                             bool imu_ok, bool h3lis_ok)
{
    const float imu_g =
        acceleration_magnitude(frame->accel_imu);

    const float h3lis_g =
        acceleration_magnitude(frame->accel_h3lis);

    if (!imu_ok)
        return h3lis_ok ? h3lis_g : 0.0f;

    if (!h3lis_ok)
        return imu_g;

    if (imu_g >= IMU_SWITCH_G)
        return h3lis_g;

    return imu_g;
}


static void sensors_reading_task(void *pvParameters)
{
    ESP_LOGI(TAG, "Sensors production task started with REAL Light Sleep Wakeup.");

    static int previous_level = -1;
    loop_counter_1s = 0;

    int log_counter_3s = 0;
    int crash_confirm_samples = 0;

    // config_sensor_loop_ms - co ile pomiar danych, ile trwa petla
    const int loops_per_second = 1000 / config_sensor_loop_ms;
    const int loops_per_3_seconds = 3000 / config_sensor_loop_ms;
    
    // Obliczenie liczby probek na podstawie czasu w ms (minimum 1 probka)
    int required_crash_samples = CRASH_DEBOUNCE_MS / config_sensor_loop_ms;
    if (required_crash_samples < 1) {
        required_crash_samples = 1;
    }

    TickType_t last_wake_time = xTaskGetTickCount();
    TickType_t period_ticks = pdMS_TO_TICKS(config_sensor_loop_ms);
    if (period_ticks == 0) period_ticks = 1;
    
    int64_t report_time = esp_timer_get_time();
    unsigned previous_samples = h3lis_sample_count;
    unsigned previous_overruns = h3lis_overrun_count;

    unsigned missed_deadlines = 0;
    while (1)
    {
        int level = gpio_get_level(PIN_IMU_INT1);
        if (level != previous_level) {
            previous_level = level;
            ESP_LOGW("GPIO", "IMU GPIO39 INT1 changed state -> %d", level);
        }

        // Pobranie danych ze znormalizowanymi osiami i odjętym offsetem H3LIS
        global_data_t current_frame = convert_to_global_frame();
        current_frame.packet_type = PACKET_NORMAL;

        // Logowanie okresowe (co 3 sekundy)
        if (++log_counter_3s >= loops_per_3_seconds) {
            log_counter_3s = 0;
            log_global_data(&current_frame);

            const int64_t now = esp_timer_get_time();
            const int64_t dt = now - report_time;

            if (dt > 0) {
                const float hz =
                    (float)(h3lis_sample_count - previous_samples)
                    * 1000000.0f / (float)dt;

                ESP_LOGI(TAG,
                    "H3LIS actual read rate: %.1f Hz, overrun indications: %u",
                    hz, h3lis_overrun_count - previous_overruns);
            }

            ESP_LOGI(TAG, "Missed deadlines: %u", missed_deadlines);
            missed_deadlines = 0;

            report_time = now;
            previous_samples = h3lis_sample_count;
            previous_overruns = h3lis_overrun_count;
        }

        const float impact_g = select_impact_g(&current_frame,
                                                imu_accel_is_valid(),
                                                h3lis_sample_is_valid());

        const bool threshold_exceeded =
            (imu_accel_is_valid() || h3lis_sample_is_valid()) &&
            impact_g >= crash_threshold_g;

        bool crash_confirmed = false;

        if (threshold_exceeded) {
            crash_confirm_samples++;
            if (crash_confirm_samples >= required_crash_samples) {
                crash_confirmed = true;
                crash_confirm_samples = 0;
            }
        } else {
            crash_confirm_samples = 0;
        }

        if (crash_confirmed) {
            handle_crash_event(&current_frame, impact_g);
            last_wake_time = xTaskGetTickCount();
        } else {
            // Ramki z okresu potwierdzania (debounce) trafiaja do pre_hit_buffer
            handle_normal_event(&current_frame);

            // Nie usypiaj urzadzenia w trakcie zliczania probek potencjalnego zderzenia
            if (crash_confirm_samples == 0) {
                TickType_t before_sleep = xTaskGetTickCount();

                process_inactivity_and_sleep(&current_frame, loops_per_second);

                if (xTaskGetTickCount() - before_sleep >= period_ticks) {
                    last_wake_time = xTaskGetTickCount();
                }
            }
        }

        if (xTaskDelayUntil(&last_wake_time, period_ticks) == pdFALSE)
        {
            missed_deadlines++;

            vTaskDelay(1);
            last_wake_time = xTaskGetTickCount();
        }
    }
}

void sensors_task_start(void)
{
    // Wymaganie: nominalna petla 1 ms bez dodatkowych przerwan/zadan.
    config_sensor_loop_ms = 1;
    if (configTICK_RATE_HZ != 1000)
        ESP_LOGW(TAG, "For 1 ms sampling use CONFIG_FREERTOS_HZ=1000");
    xTaskCreatePinnedToCore(
        sensors_reading_task,   
        "sensors_task",         
        4096,                   
        NULL,   //parameters                
        6,                      
        &sensors_task_handle,            
        0                       
    );
}

void log_global_data(const global_data_t *data)
{
    return;

    if (data == NULL) {
        ESP_LOGE(TAG, "log_global_data: Wskaźnik do danych jest NULL!");
        return;
    }
    
    ESP_LOGI(TAG, "polaczenie tel: %s", is_phone_connected ? "true" : "false");
    ESP_LOGI(TAG, "================ GLOBAL DATA FRAME ================");
    ESP_LOGI(TAG, "Typ pakietu (Packet Type): %u (%s)", 
             data->packet_type, 
             data->packet_type == 1 ? "ZDERZENIE / HIT" : "LOT / NORMAL");
    
    ESP_LOGI(TAG, "Accel H3LIS [g]:  X: %6.2f | Y: %6.2f | Z: %6.2f", 
             data->accel_h3lis.x, data->accel_h3lis.y, data->accel_h3lis.z);
    
    ESP_LOGI(TAG, "Accel IMU   [g]:  X: %6.2f | Y: %6.2f | Z: %6.2f", 
             data->accel_imu.x, data->accel_imu.y, data->accel_imu.z);
    
    ESP_LOGI(TAG, "Gyro IMU [dps]:  X: %6.2f | Y: %6.2f | Z: %6.2f", 
             data->gyro.x, data->gyro.y, data->gyro.z);
             
    ESP_LOGI(TAG, "Bateria: Napięcie = %.2f V | Naładowanie = %.1f %%", 
             data->battery_voltage, data->battery_percent);
    

    bool hardware_ok = get_gps_hardware_status();

    if (hardware_ok) {
        ESP_LOGI(TAG, "Komunikacja GPS (UART): POŁĄCZONO (Odebrano ramki NMEA)");
        if (data->gps_fix) {
            ESP_LOGI(TAG, "Status FIX GPS:        TAK (Pozycja aktualna)");
            ESP_LOGI(TAG, "GPS Pozycja:           Szerokość: %.6f° %c | Długość: %.6f° %c", 
                     fabsf(data->latitude),  data->latitude >= 0 ? 'N' : 'S',
                     fabsf(data->longitude), data->longitude >= 0 ? 'E' : 'W');
        } else {
            ESP_LOGW(TAG, "Status FIX GPS:        BRAK FIXA (Szukam satelitów...)");
            if (data->latitude != 0.0f || data->longitude != 0.0f) {
                ESP_LOGW(TAG, "Ostatnia znana poz.:   Szer: %.6f, Dł: %.6f", 
                         data->latitude, data->longitude);
            }
        }
    } else {
        ESP_LOGE(TAG, "Komunikacja GPS (UART): BRAK SYGNAŁU! ");
        ESP_LOGE(TAG, "Status FIX GPS:        NIEAKTYWNY");
    }

    ESP_LOGI(TAG, "===================================================");

}

///gps all

static void parse_nmea_sentence(const char *line)
{
    // Weryfikacja obecności sprzętowej na podstawie prefiksów NMEA
    if (line[0] == '$' && (strstr(line, "GP") || strstr(line, "GN") || 
                           strstr(line, "GA") || strstr(line, "GL") || 
                           strstr(line, "BD"))) {
        is_gps_connected = true;
    }

    // Obsługa ramki pozycji RMC
    if (strstr(line, "RMC")) {

        char status = 'V';
        float lat_raw = 0.0f, lon_raw = 0.0f;
        char lat_dir = 'N', lon_dir = 'E';

        // Format NMEA: $XXRMC,time,status,lat,N/S,lon,E/W,...
        int parsed = sscanf(line, "%*[^,],%*[^,],%c,%f,%c,%f,%c", 
                            &status, &lat_raw, &lat_dir, &lon_raw, &lon_dir);

        if (parsed >= 5 && status == 'A') {
            // Konwersja DDMM.MMMM na DD.DDDDDD (szerokosc)
            int lat_deg = (int)(lat_raw / 100.0f);
            float lat_min = lat_raw - (lat_deg * 100.0f);
            float lat_decimal = lat_deg + (lat_min / 60.0f);
            if (lat_dir == 'S') lat_decimal = -lat_decimal;

            // Konwersja DDMM.MMMM na DD.DDDDDD (dlugosc)
            int lon_deg = (int)(lon_raw / 100.0f);
            float lon_min = lon_raw - (lon_deg * 100.0f);
            float lon_decimal = lon_deg + (lon_min / 60.0f);
            if (lon_dir == 'W') lon_decimal = -lon_decimal;

            current_lat = lat_decimal;
            current_lon = lon_decimal;
            current_fix = true;
        } else {
            current_fix = false;
        }
    }
}

static void gps_read_task(void *pvParameters)
{
    uint8_t rx_buf[128]; 
    char line_buf[256];
    int line_idx = 0;
    int no_data_counter = 0;

    ESP_LOGI(TAG, "GPS Parser uruchomiony...");

    while (1) {

        int len = uart_read_bytes(GPS_UART_NUM, rx_buf, sizeof(rx_buf), pdMS_TO_TICKS(100));

        if (len > 0) {
            no_data_counter = 0;

            for (int i = 0; i < len; i++) {
                uint8_t rx_byte = rx_buf[i];

                if (rx_byte != '\r' && rx_byte != '\n') {
                    if (line_idx < sizeof(line_buf) - 1) {
                        line_buf[line_idx++] = (char)rx_byte;
                    }
                } else if (line_idx > 0) {
                    // Znaleziono koniec linii - parsujemy gotowy lancuch znakow
                    line_buf[line_idx] = '\0';
                    parse_nmea_sentence(line_buf);
                    line_idx = 0;
                }
            }
        } else {
            no_data_counter++;
            if (no_data_counter >= 30) {
                is_gps_connected = false;
                current_fix = false;
                no_data_counter = 30;
            }
        }
    }
}

void gps_start(void)
{
    uart_config_t uart_config = {
        .baud_rate = 115200,
        .data_bits = UART_DATA_8_BITS,
        .parity    = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT,
    };
    
    ESP_ERROR_CHECK(uart_driver_install(GPS_UART_NUM, BUF_SIZE * 2, 0, 0, NULL, 0));
    ESP_ERROR_CHECK(uart_param_config(GPS_UART_NUM, &uart_config));
    ESP_ERROR_CHECK(uart_set_pin(GPS_UART_NUM, GPS_TX_PIN, GPS_RX_PIN, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE));

    xTaskCreate(gps_read_task, "gps_read_task", 4096, NULL, 5, NULL);
    ESP_LOGI(TAG, "Parser danych GPS został pomyślnie uruchomiony.");
}