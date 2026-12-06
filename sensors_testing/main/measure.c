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

#define BUF_SIZE (1024)

// 1: test z awaryjnym wybudzeniem po 15 s; 0: IMU lub przycisk.
#define IMU_WAKE_TEST_TIMER 0
// 1: czuly prog testowy 0.25 g; 0: prog z config_wake_ths_g.
#define IMU_WAKE_TEST_THRESHOLD 0
static bool imu_wake_ready = false;

static const char *TAG = "Sensors_Engine";

#define GPS_UART_NUM UART_NUM_2 

bool config_enable_sleep = true;


//stm struct
static stmdev_ctx_t accel_ctx;
static stmdev_ctx_t imu_ctx;

//SPI device handle + cs pin
static sensor_spi_handle_t accel_hardware;
static sensor_spi_handle_t imu_hardware;

//latest gps data
static float current_lat = 0.0f;
static float current_lon = 0.0f;
//czy gps polaczyc sie z satelita
static bool  current_fix = false;

//bufor kolowy - przechowuje ostatnie pomiary
static global_data_t pre_hit_buffer[PRE_HIT_BUFFER_SIZE];
//indeks pozycji, ktora zaraz zaktualizujemy
static int pre_hit_index = 0;
static int pre_hit_count = 0;

//static nmea_parser_handle_t nmea_hdl = NULL;

static TaskHandle_t sensors_task_handle = NULL;

// zmienne konfiguracyjne
float crash_threshold_g = 2.0f;   // prog zderzenia
float config_wake_ths_g = 1.5f;   // prog wybudzenia 
float config_sleep_ths_g = 1.1f; // prog uspiennia
int config_idle_time_s = 60;      // Wymagany czas bezruchu w sekundach

//how often we measure sensors
int config_sensor_loop_ms = 30;

bool is_gps_connected = false;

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

static atomic_bool keep_awake = false;

void set_keep_awake(bool enabled)
{
    atomic_store(&keep_awake, enabled);

    ESP_LOGI(TAG, "AWAKE: %s",
             enabled ? "ON" : "OFF");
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
        .clock_speed_hz = 1 * 1000 * 1000, 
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

    // settings of ACCEL
    h3lis331dl_data_rate_set(&accel_ctx, H3LIS331DL_ODR_100Hz); 
    h3lis331dl_full_scale_set(&accel_ctx, H3LIS331DL_200g);

    uint8_t reg_val = 0;

    h3lis331dl_read_reg(&accel_ctx, 0x22, &reg_val, 1);
    reg_val |= 0x82; 
    h3lis331dl_write_reg(&accel_ctx, 0x22, &reg_val, 1);

    uint8_t ths_val = (uint8_t)(config_wake_ths_g / 1.57f); 
    if (ths_val == 0) ths_val = 1; 
    if (ths_val > 127) ths_val = 127; 
    h3lis331dl_write_reg(&accel_ctx, 0x32, &ths_val, 1);

    reg_val = 0x00; 
    h3lis331dl_write_reg(&accel_ctx, 0x33, &reg_val, 1);

    reg_val = 0x2A; 
    h3lis331dl_write_reg(&accel_ctx, 0x30, &reg_val, 1);

     //Accel wakeup interrupt
    gpio_config_t io_conf = {
        .intr_type = GPIO_INTR_DISABLE,            
        .pin_bit_mask = (1ULL << PIN_ACCEL_INT1),  
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_ENABLE       
    };
    gpio_config(&io_conf);
}

// Konfiguracja dla starszego API ST uzywanego w projekcie.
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
        lsm6dsv16x_interrupt_enable_set(&imu_ctx, irq) != 0) {
        ESP_LOGE(TAG, "Blad konfiguracji Wake-Up IMU (SPI)");
        return false;
    }

    ESP_LOGI(TAG, "Wake-Up IMU: prog %.4f g, INT1 GPIO%d, latch",
             wu.threshold * step_g, PIN_IMU_INT1);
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

    // imu settings
    lsm6dsv16x_xl_data_rate_set(&imu_ctx, LSM6DSV16X_ODR_AT_960Hz);
    lsm6dsv16x_gy_data_rate_set(&imu_ctx, LSM6DSV16X_ODR_AT_960Hz);
    lsm6dsv16x_xl_full_scale_set(&imu_ctx, LSM6DSV16X_16g);       
    lsm6dsv16x_gy_full_scale_set(&imu_ctx, LSM6DSV16X_4000dps);
    lsm6dsv16x_sflp_data_rate_set(&imu_ctx, LSM6DSV16X_SFLP_120Hz);
    lsm6dsv16x_sflp_game_rotation_set(&imu_ctx, PROPERTY_ENABLE);
    
    gpio_config_t io_conf = {
        .pin_bit_mask = (1ULL << PIN_IMU_INT1),
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_ENABLE,
        .intr_type = GPIO_INTR_DISABLE
    };
    ESP_ERROR_CHECK(gpio_config(&io_conf));

    // Konfiguracja Wake-Up jest ponawiana przed snem (aktualny prog BLE/NVS).
    imu_wake_ready = imu_configure_wakeup();

}

void sensors_set(bool GPS_on)
{
    ESP_LOGW(TAG, "SMARTBALL MEASURE V2.1");
    ESP_LOGW(TAG, "BUILD: %s %s", __DATE__, __TIME__);

    ESP_LOGI(TAG, "Konfiguracja czujników");
    esp_err_t ret;
    
    //spi bus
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

    if(GPS_on) {
        gps_start();
    }

}

static bool wake_other_requested(void)
{
    return (imu_wake_ready && gpio_get_level(PIN_IMU_INT1)) || get_keep_awake() ||
           is_phone_connected || !config_enable_sleep;
}

void sensors_enter_light_sleep(void)
{
    if (get_keep_awake() || is_phone_connected || !config_enable_sleep) return;
    if (!gsm_suspend()) {
        ESP_LOGI(TAG, "Sleep odroczony: GSM zajety");
        return;
    }

    bool imu_armed = false;
    bool button_armed = false;
    bool timer_armed = false;
    esp_err_t err;
    lsm6dsv16x_all_sources_t sources = {0};

    button_set_wake_pending(true);
    button_leds_set_sleep(true);
    if (get_keep_awake() || is_phone_connected || !config_enable_sleep) goto cleanup;

    // Awaria konfiguracji IMU nie blokuje zapasowego wybudzania przyciskiem.
    imu_wake_ready = imu_configure_wakeup();
    if (imu_wake_ready && lsm6dsv16x_all_sources_get(&imu_ctx, &sources) != 0) {
        ESP_LOGE(TAG, "Nie mozna wyczyscic przerwania IMU");
        imu_wake_ready = false;
    }
    if (imu_wake_ready) {
        err = gpio_wakeup_enable(PIN_IMU_INT1, GPIO_INTR_HIGH_LEVEL);
        if (err == ESP_OK) imu_armed = true;
        else ESP_LOGE(TAG, "IMU wake: %s", esp_err_to_name(err));
    }
    err = gpio_wakeup_enable(BUTTON_PIN, GPIO_INTR_HIGH_LEVEL);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Button wake: %s", esp_err_to_name(err));
        goto cleanup;
    }
    button_armed = true;
    err = esp_sleep_enable_gpio_wakeup();
    if (err != ESP_OK) goto cleanup;
#if IMU_WAKE_TEST_TIMER
    err = esp_sleep_enable_timer_wakeup(15000000ULL);
    if (err != ESP_OK) goto cleanup;
    timer_armed = true;
#endif

    // Nie zasypiaj z aktywnym wejsciem przycisku.
    if (gpio_get_level(BUTTON_PIN) || wake_other_requested()) goto cleanup;

    ESP_LOGI(TAG, "LIGHT SLEEP: IMU GPIO39 lub przycisk GPIO19");
    uart_wait_tx_idle_polling(CONFIG_ESP_CONSOLE_UART_NUM);
    err = esp_light_sleep_start();
    if (err == ESP_OK) {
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

cleanup:
    if (imu_armed) gpio_wakeup_disable(PIN_IMU_INT1);
    if (button_armed) gpio_wakeup_disable(BUTTON_PIN);
    if (imu_armed || button_armed) esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_GPIO);
    if (timer_armed) esp_sleep_disable_wakeup_source(ESP_SLEEP_WAKEUP_TIMER);
    if (imu_wake_ready) lsm6dsv16x_all_sources_get(&imu_ctx, &sources);
    button_leds_set_sleep(false);
    button_set_wake_pending(false);
    gsm_resume();
}


vector3d_t accel_get(void)
{
    int16_t data_raw[3];
    h3lis331dl_status_reg_t reg;
    h3lis331dl_status_reg_get(&accel_ctx, &reg);

    vector3d_t received_data = {0};

    //if new data available
    if(reg.zyxda) {
        
        h3lis331dl_acceleration_raw_get(&accel_ctx, data_raw);

        // converting from mg to g
        received_data.x = h3lis331dl_from_fs200_to_mg(data_raw[0]) / 1000.0f;
        received_data.y = h3lis331dl_from_fs200_to_mg(data_raw[1]) / 1000.0f;
        received_data.z = h3lis331dl_from_fs200_to_mg(data_raw[2]) / 1000.0f;
    }
    return received_data;
}

imu_data imu_get(void)
{
    int16_t data_raw_xl[3] = {0};
    int16_t data_raw_gy[3] = {0};
    int16_t data_raw_quat[3] = {0}; 
    
    imu_data received_data = {0};
    lsm6dsv16x_all_sources_t all_status;

    if (lsm6dsv16x_all_sources_get(&imu_ctx, &all_status) == 0) 
    {
        if (all_status.drdy_xl) {
            lsm6dsv16x_acceleration_raw_get(&imu_ctx, data_raw_xl);

            //mg
            received_data.accel.x = lsm6dsv16x_from_fs16_to_mg(data_raw_xl[0]) / 1000.0f;
            received_data.accel.y = lsm6dsv16x_from_fs16_to_mg(data_raw_xl[1]) / 1000.0f;
            received_data.accel.z = lsm6dsv16x_from_fs16_to_mg(data_raw_xl[2]) / 1000.0f;
        }

        if (all_status.drdy_gy) {
            lsm6dsv16x_angular_rate_raw_get(&imu_ctx, data_raw_gy);
            //degrees per second
            received_data.gyro.x = lsm6dsv16x_from_fs4000_to_mdps(data_raw_gy[0]) / 1000.0f;
            received_data.gyro.y = lsm6dsv16x_from_fs4000_to_mdps(data_raw_gy[1]) / 1000.0f;
            received_data.gyro.z = lsm6dsv16x_from_fs4000_to_mdps(data_raw_gy[2]) / 1000.0f;
        }

        if (all_status.drdy_gy) {
            //getting internall quaternion
            if (lsm6dsv16x_ln_pg_read(&imu_ctx, 0x6EU, (uint8_t *)data_raw_quat, 6) == 0) {

                
                //scalling to -1, 1
                received_data.quat.x = (float)data_raw_quat[0] / 16384.0f;
                received_data.quat.y = (float)data_raw_quat[1] / 16384.0f;
                received_data.quat.z = (float)data_raw_quat[2] / 16384.0f;

                float sum_sq = (received_data.quat.x * received_data.quat.x) +
                               (received_data.quat.y * received_data.quat.y) +
                               (received_data.quat.z * received_data.quat.z);
                //calculating w
                if (sum_sq < 1.0f) {
                    received_data.quat.w = sqrtf(1.0f - sum_sq);
                } else {
                    received_data.quat.w = 0.0f;
                    
                    float norm = sqrtf(sum_sq);
                    //normalize vector
                    received_data.quat.x /= norm;
                    received_data.quat.y /= norm;
                    received_data.quat.z /= norm;
                }
            }
        }
    }
    /*
    ESP_LOGI(ImuTAG,"Imu measured");

    ESP_LOGI(ImuTAG, "=== SENSOR MEASUREMENT ===");
    ESP_LOGI(ImuTAG, "Accel [g]:   X: %6.3f | Y: %6.3f | Z: %6.3f", 
             received_data.accel.x, received_data.accel.y, received_data.accel.z);*/
    /*ESP_LOGI(ImuTAG, "Gyro [dps]:  X: %6.3f | Y: %6.3f | Z: %6.3f", 
             received_data.gyro.x,  received_data.gyro.y,  received_data.gyro.z);
    ESP_LOGI(ImuTAG, "Quat [SFLP]: X: %6.4f | Y: %6.4f | Z: %6.4f | W: %6.4f", 
             received_data.quat.x,  received_data.quat.y,  received_data.quat.z, received_data.quat.w);*/

    return received_data;
}


static void process_inactivity_and_sleep(
    const global_data_t *frame,
    int loops_per_second)
{
    // Blokada usypiania
    if (get_keep_awake() ||
        is_phone_connected ||
        !config_enable_sleep) {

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

            ESP_LOGI(TAG,
                "Czas w bezruchu: %d / %d s",
                seconds_in_immobility,
                config_idle_time_s);

        } else {
            seconds_in_immobility = 0;
        }
    }

    if (seconds_in_immobility >= config_idle_time_s) {

        if (config_enable_sleep &&
            !is_phone_connected &&
            !get_keep_awake()) {

            ESP_LOGW(TAG,
                "BRAK RUCHU I BRAK BLE -> LIGHT SLEEP");

            sensors_enter_light_sleep();
        }

        seconds_in_immobility = 0;
        loop_counter_1s = 0;
    }
}


// Kolejka przechowuje kopie ramki; nie zmieniamy formatu BLE.
static bool queue_hit_sample(const global_data_t *frame)
{
    TickType_t wait = pdMS_TO_TICKS(10);
    if (wait == 0) wait = 1;
    return data_queue != NULL &&
           xQueueSend(data_queue, frame, wait) == pdTRUE;
}

static void handle_crash_event(global_data_t *current_frame, float impact_g)
{
    ESP_LOGW(TAG, "!!! DETEKCJA ZDERZENIA: Wykryto %.2f G !!!", impact_g);

    seconds_in_immobility = 0;
    loop_counter_1s = 0;

    int lost_pre = 0;
    int lost_post = 0;

    // 1. PRE-HIT: od najstarszej probki.
    int read_idx = (pre_hit_count < PRE_HIT_BUFFER_SIZE) ? 0 : pre_hit_index;
    for (int i = 0; i < pre_hit_count; i++) {
        global_data_t pre_frame = pre_hit_buffer[read_idx];
        pre_frame.packet_type = PACKET_PRE_HIT;
        if (!queue_hit_sample(&pre_frame)) lost_pre++;
        read_idx = (read_idx + 1) % PRE_HIT_BUFFER_SIZE;
    }

    // 2. Dokladnie jeden znacznik HIT na zdarzenie.
    current_frame->packet_type = PACKET_HIT;
    bool hit_queued = queue_hit_sample(current_frame);

    // 3. POST-HIT: ostatnia probka jest rownoczesnie HIT_END.
    bool end_queued = false;
    for (int i = 0; i < POST_HIT_SAMPLES; i++) {
        vTaskDelay(pdMS_TO_TICKS(config_sensor_loop_ms));

        global_data_t post_frame = convert_to_global_frame();
        post_frame.packet_type = (i == POST_HIT_SAMPLES - 1)
            ? PACKET_HIT_END : PACKET_POST_HIT;

        bool queued = queue_hit_sample(&post_frame);
        if (!queued) lost_post++;
        if (post_frame.packet_type == PACKET_HIT_END) end_queued = queued;
    }

    ESP_LOGI(TAG, "HIT QUEUE: PRE=%d/%d HIT=%d POST+END=%d/%d END=%d",
             pre_hit_count - lost_pre, pre_hit_count, (int)hit_queued,
             POST_HIT_SAMPLES - lost_post, POST_HIT_SAMPLES, (int)end_queued);

    if (lost_pre || lost_post || !hit_queued) {
        ESP_LOGW(TAG, "Utracone ramki HIT: PRE=%d HIT=%d POST+END=%d",
                 lost_pre, !hit_queued, lost_post);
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
    if (++normal_tx_divider >= 5) {
        normal_tx_divider = 0;
        if (data_queue != NULL) {
            xQueueSend(data_queue, current_frame, 0);
        }
    }

    /*
    if (data_queue != NULL) {
        xQueueSend(data_queue, current_frame, 0);
    }*/
}

static void sensors_reading_task(void *pvParameters)
{
    ESP_LOGI(TAG, "Sensors production task started with REAL Light Sleep Wakeup.");

    static int previous_level = -1;
    loop_counter_1s = 0;

    int log_counter_3s = 0;

    //config_sensor_loop_ms - co ile pomiar danych, ile trwa petla
    const int loops_per_second = 1000 / config_sensor_loop_ms;
    const int loops_per_3_seconds = 3000 / config_sensor_loop_ms;

    while (1)
    {
      
        int level = gpio_get_level(PIN_IMU_INT1);
        if (level != previous_level) {
            previous_level = level;
            ESP_LOGW("GPIO", "IMU GPIO39 INT1 changed state -> %d", level);
        }

        // Pobranie danych ze znormalizowanymi osiami
        global_data_t current_frame = convert_to_global_frame();
        current_frame.packet_type = PACKET_NORMAL;

        // 2. Logowanie okresowe (co 3 sekundy)
        if (++log_counter_3s >= loops_per_3_seconds) {
            log_counter_3s = 0;
            log_global_data(&current_frame);
        }

        // 3. Detekcja zderzenia
       // Detekcja zderzenia na podstawie LSM6DSV16X
        float imu_x = current_frame.accel_imu.x;
        float imu_y = current_frame.accel_imu.y;
        float imu_z = current_frame.accel_imu.z;

        float imu_total_g = sqrtf(
            imu_x * imu_x +
            imu_y * imu_y +
            imu_z * imu_z
        );

        if (imu_total_g >= crash_threshold_g) {
            handle_crash_event(&current_frame, imu_total_g);
        } else {
            handle_normal_event(&current_frame);
            process_inactivity_and_sleep(&current_frame, loops_per_second);
        }
        vTaskDelay(pdMS_TO_TICKS(config_sensor_loop_ms));
    }
}

void sensors_task_start(void)
{
    xTaskCreatePinnedToCore(
        sensors_reading_task,   
        "sensors_task",         
        4096,                   
        NULL,   //parameters                
        6,                      
        &sensors_task_handle,            
        1                       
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

// === OBSŁUGA ODCZYTU I PARSOWANIA GPS ===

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
            // Konwersja DDMM.MMMM na DD.DDDDDD (Szerokość)
            int lat_deg = (int)(lat_raw / 100.0f);
            float lat_min = lat_raw - (lat_deg * 100.0f);
            float lat_decimal = lat_deg + (lat_min / 60.0f);
            if (lat_dir == 'S') lat_decimal = -lat_decimal;

            // Konwersja DDMM.MMMM na DD.DDDDDD (Długość)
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

/*
odczyt bit po bicie
static void gps_read_task(void *pvParameters)
{
    uint8_t rx_byte = 0;
    char line_buf[256];
    int line_idx = 0;
    int no_data_counter = 0;

    ESP_LOGI(TAG, "GPS Parser uruchomiony...");

    while (1) {
        int len = uart_read_bytes(GPS_UART_NUM, &rx_byte, 1, pdMS_TO_TICKS(100));

        if (len > 0) {
            no_data_counter = 0;

            if (rx_byte != '\r' && rx_byte != '\n') {
                if (line_idx < sizeof(line_buf) - 1) {
                    line_buf[line_idx++] = (char)rx_byte;
                }
            } else if (line_idx > 0) {
                line_buf[line_idx] = '\0';
                parse_nmea_sentence(line_buf);
                line_idx = 0;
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

    xTaskCreate(gps_read_task, "gps_read_task", 4096, NULL, 10, NULL);
    ESP_LOGI(TAG, "Parser danych GPS został pomyślnie uruchomiony.");
}

*/

static void gps_read_task(void *pvParameters)
{
    uint8_t rx_buf[128]; // Zmiana z pojedynczego bajtu na bufor 128-bajtowy
    char line_buf[256];
    int line_idx = 0;
    int no_data_counter = 0;

    ESP_LOGI(TAG, "GPS Parser uruchomiony...");

    while (1) {
        // Czytanie do 128 bajtów naraz z bufora sprzętowego UART
        int len = uart_read_bytes(GPS_UART_NUM, rx_buf, sizeof(rx_buf), pdMS_TO_TICKS(100));

        if (len > 0) {
            no_data_counter = 0;

            // Przetwarzanie całego odebranego bloku danych w pętli
            for (int i = 0; i < len; i++) {
                uint8_t rx_byte = rx_buf[i];

                if (rx_byte != '\r' && rx_byte != '\n') {
                    if (line_idx < sizeof(line_buf) - 1) {
                        line_buf[line_idx++] = (char)rx_byte;
                    }
                } else if (line_idx > 0) {
                    // Znaleziono koniec linii - parsujemy gotowy łańcuch znaków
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

    // ZMIANA: Zmniejszono priorytet z 10 na 5, dzięki zastosowaniu buforowania blokowego
    xTaskCreate(gps_read_task, "gps_read_task", 4096, NULL, 5, NULL);
    ESP_LOGI(TAG, "Parser danych GPS został pomyślnie uruchomiony.");
}