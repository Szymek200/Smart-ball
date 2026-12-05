#include "gsm.h"
#include "driver/uart.h"
#include "esp_log.h"
#include "mqtt_client.h"
#include "audio_player.h"
#include <string.h>
#include <stdatomic.h>
#include "freertos/semphr.h"
#include "freertos/task.h"

extern QueueHandle_t gps_queue;

static const char *TAG = "modem_gsm";
static esp_mqtt_client_handle_t mqtt_client = NULL;
static atomic_bool is_mqtt_connected = false;
static esp_netif_t *gsm_netif = NULL;
static esp_modem_dce_t *gsm_dce = NULL;
static SemaphoreHandle_t gsm_mutex;
static TaskHandle_t gsm_worker;
static bool gsm_requested;
static void gsm_cleanup_locked(void);

// --- FUNKCJE MQTT ---

static void mqtt_event_handler(void *handler_args, esp_event_base_t base, int32_t event_id, void *event_data) {
    esp_mqtt_event_handle_t event = (esp_mqtt_event_handle_t )event_data;
    
    switch ((esp_mqtt_event_id_t)event_id) {
        case MQTT_EVENT_CONNECTED:
            ESP_LOGI(TAG, "MQTT Połączono z brokerem! Subskrybuję kanał komend...");
            is_mqtt_connected = true;
            esp_mqtt_client_subscribe(event->client, "esp32/device/audio", 0);
            break;
            
        case MQTT_EVENT_DISCONNECTED:
            ESP_LOGW(TAG, "MQTT Rozłączono z brokerem.");
            is_mqtt_connected = false;
            break;
            
        case MQTT_EVENT_DATA:
            ESP_LOGI(TAG, "Otrzymano rozkaz z chmury. Temat: %.*s", event->topic_len, event->topic);
            if (strncmp(event->data, "PLAY", 4) == 0) {
                ESP_LOGW(TAG, "!!! ROZKAZ GSM: Uruchamiam lokalizator dźwiękowy !!!");
                play_raw("/spiffs/dzwonek.raw"); 
            } 
            else if (strncmp(event->data, "STOP", 4) == 0) {
                ESP_LOGW(TAG, "!!! ROZKAZ GSM: Zatrzymuję dźwięk !!!");
                stop_raw();
            }
            break;
        case MQTT_EVENT_ERROR:
            ESP_LOGE(TAG, "MQTT BŁĄD KRYTYCZNY! Typ błędu: %d", event->error_handle->error_type);
            break;

        default:
            break;
    }
}

static bool start_mqtt_client(void) {
    esp_mqtt_client_config_t mqtt_cfg = {
        .broker.address.uri = "mqtt://broker.emqx.io:1883",
    };
    mqtt_client = esp_mqtt_client_init(&mqtt_cfg);
    if (!mqtt_client) return false;
    if (esp_mqtt_client_register_event(mqtt_client, ESP_EVENT_ANY_ID, mqtt_event_handler, NULL) != ESP_OK) return false;
    return esp_mqtt_client_start(mqtt_client) == ESP_OK;
}

// --- FUNKCJE POMOCNICZE AT ---

#define UART_PORT_NUM UART_NUM_1
#define BUF_SIZE 1024

bool sim7070g_send_cmd_check(const char *cmd, const char *expected_resp, uint32_t timeout_ms) {
    char data[BUF_SIZE] = {0};
    size_t total = 0;

    ESP_LOGI(TAG, "Wysyłanie: %s", cmd);
    uart_flush_input(UART_PORT_NUM);
    uart_write_bytes(UART_PORT_NUM, cmd, strlen(cmd));
    uart_write_bytes(UART_PORT_NUM, "\r\n", 2);
    uart_wait_tx_done(UART_PORT_NUM, pdMS_TO_TICKS(100));

    TickType_t start = xTaskGetTickCount();
    TickType_t timeout_ticks = pdMS_TO_TICKS(timeout_ms);

    while ((xTaskGetTickCount() - start) < timeout_ticks) {
        uint8_t temp[128];
        int len = uart_read_bytes(UART_PORT_NUM, temp, sizeof(temp) - 1, pdMS_TO_TICKS(100));

        if (len > 0) {
            temp[len] = '\0';
            size_t available = sizeof(data) - 1 - total;
            if ((size_t)len > available) len = (int)available;

            if (len > 0) {
                memcpy(data + total, temp, len);
                total += len;
                data[total] = '\0'; 
            }

            if (strstr(data, expected_resp) != NULL) {
                ESP_LOGI(TAG, "Odpowiedź OK:\n%s", data);
                return true;
            }

            // NOWOŚĆ: Ulepszone wyłapywanie ERROR, od razu przerywa czekanie
            if (strstr(data, "ERROR") != NULL) {
                ESP_LOGE(TAG, "Modem natychmiast odrzucił komendę (zwrócił ERROR):\n%s", data);
                return false;
            }

            if (total >= sizeof(data) - 1) break;
        }
    }
    ESP_LOGE(TAG, "Timeout po %lu ms dla komendy: %s", timeout_ms, cmd);
    return false;
}

// --- GŁÓWNA INICJALIZACJA GSM ---

static void startGSMtwo(void) {


    ESP_LOGI(TAG, "Oczekiwanie na uruchomienie modemu SIM7070G...");
    vTaskDelay(pdMS_TO_TICKS(2000)); 



    // Konfiguracja UART 
    uart_config_t uart_config = {
        .baud_rate = 115200, // Zastąpienie Auto-Baudu sztywną prędkością
        .data_bits = UART_DATA_8_BITS,
        .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_APB
    };

    if (uart_driver_install(UART_PORT_NUM, BUF_SIZE, 0, 0, NULL, 0) != ESP_OK) goto fail;
    if (uart_param_config(UART_PORT_NUM, &uart_config) != ESP_OK ||
        uart_set_pin(UART_PORT_NUM, MODEM_UART_TX_PIN, MODEM_UART_RX_PIN, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE) != ESP_OK) {
        uart_driver_delete(UART_PORT_NUM);
        goto fail;
    }
    
    // Zabezpieczenie przed stanami nieustalonymi po włączeniu zasilania (krzaczki)
    gpio_pullup_en(MODEM_UART_RX_PIN); 

    //ESP_LOGI(TAG, "Synchronizacja z modemem...");
    //bool sync_ok = false;
    //synchronizacja start
    ESP_LOGI(TAG, "Synchronizacja z modemem...");
bool sync_ok = false;

// Najpierw sprawdzamy normalny tryb AT
for (int i = 0; i < 5; i++) {
    if (sim7070g_send_cmd_check("AT", "OK", 1000)) {
        sync_ok = true;
        break;
    }
}

// Modem może pozostać w trybie PPP po restarcie ESP32
if (!sync_ok) {
    ESP_LOGW(TAG, "Brak odpowiedzi AT. Próba wyjścia z PPP...");

    // Cisza przed sekwencją escape
    uart_flush_input(UART_PORT_NUM);
    vTaskDelay(pdMS_TO_TICKS(1500));

    // UWAGA: bez \r\n
    uart_write_bytes(UART_PORT_NUM, "+++", 3);
    uart_wait_tx_done(UART_PORT_NUM, pdMS_TO_TICKS(500));

    // Cisza po sekwencji escape
    vTaskDelay(pdMS_TO_TICKS(1500));

    // Sprawdzenie, czy wróciliśmy do trybu AT
    if (sim7070g_send_cmd_check("AT", "OK", 2000)) {
        ESP_LOGI(TAG, "Odzyskano komunikację AT!");

        // Próba zakończenia poprzedniej sesji danych
        sim7070g_send_cmd_check("ATH", "OK", 3000);

        sync_ok = true;
    } else {
        ESP_LOGE(TAG, "Nie udało się odzyskać modemu przez +++");
    }
}

if (sync_ok) {
    sim7070g_send_cmd_check("AT+IPR=115200", "OK", 1000);
}

//synchronizacja koniec



    for(int i = 0; i < 20; i++) {
        uart_flush(UART_PORT_NUM); 
        if (sim7070g_send_cmd_check("AT", "OK", 500)) {
            sim7070g_send_cmd_check("AT+IPR=115200", "OK", 1000); // Zablokowanie prędkości
            sync_ok = true;
            break;
        }
    }

    if (sync_ok) {
        ESP_LOGI(TAG, "Wstrzykiwanie sprawdzonej konfiguracji Orange IoT (w trybie samolotowym)...");
        
        sim7070g_send_cmd_check("AT+CFUN=0", "OK", 10000); 
        vTaskDelay(pdMS_TO_TICKS(1000));
        
        sim7070g_send_cmd_check("AT+CNMP=38", "OK", 2000); 
        sim7070g_send_cmd_check("AT+CMNB=3", "OK", 2000);  
        sim7070g_send_cmd_check("AT+CGDCONT=1,\"IP\",\"iot\"", "OK", 2000); 
        sim7070g_send_cmd_check("AT+CNCFG=0,1,\"iot\",\"iot\",\"\",1", "OK", 2000); // Usunięto AT+CGAUTH z uwagi na standard Orange IoT
        
        sim7070g_send_cmd_check("AT+CFUN=1", "OK", 10000); 
        
        ESP_LOGI(TAG, "Oczekiwanie na rejestrację w sieci (do kilkudziesięciu sekund)...");
        bool network_ok = false;
        for(int i = 0; i < 60; i++) {
            if (sim7070g_send_cmd_check("AT+CGATT?", "+CGATT: 1", 2000)) {
                ESP_LOGI(TAG, "Sukces! Moduł podłączony do sieci Orange!");
                network_ok = true;
                break;
            }
            vTaskDelay(pdMS_TO_TICKS(1000));
        }
        
        if(!network_ok) {
            ESP_LOGE(TAG, "Nie udało się połączyć z siecią. Przerywam.");
            uart_driver_delete(UART_PORT_NUM);
            goto fail;
        }
    } else {
        ESP_LOGE(TAG, "Brak komunikacji z modemem! Sprawdź piny RX/TX.");
        uart_driver_delete(UART_PORT_NUM);
        goto fail;
    }

    // 3. Twardy reset UART przed oddaniem go do esp_modem (PPP)
    ESP_LOGI(TAG, "Przekazywanie kontroli do systemowego stosu PPP (esp_modem)...");
    uart_driver_delete(UART_PORT_NUM);
    gpio_reset_pin(MODEM_UART_TX_PIN);
    gpio_reset_pin(MODEM_UART_RX_PIN);
    vTaskDelay(pdMS_TO_TICKS(500)); 

    // 4. Uruchomienie interfejsu sieciowego PPP
    esp_modem_dte_config_t dte_config = ESP_MODEM_DTE_DEFAULT_CONFIG();
    dte_config.uart_config.tx_io_num = MODEM_UART_TX_PIN; 
    dte_config.uart_config.rx_io_num = MODEM_UART_RX_PIN; 
    dte_config.uart_config.port_num = UART_PORT_NUM; 
    dte_config.uart_config.baud_rate = 115200;

    esp_netif_config_t netif_ppp_config = ESP_NETIF_DEFAULT_PPP();
    gsm_netif = esp_netif_new(&netif_ppp_config);
    if (!gsm_netif) goto fail;
    
    // Zmieniono wbudowany sterownik na uniwersalny SIM7070, który lepiej współgra z tą konfiguracją (zamiast SIM7000)
    esp_modem_dce_config_t dce_config = ESP_MODEM_DCE_DEFAULT_CONFIG("iot"); 
    gsm_dce = esp_modem_new_dev(ESP_MODEM_DCE_SIM7070, &dte_config, &dce_config, gsm_netif);
    if (!gsm_dce) goto fail;
    
    ESP_LOGI(TAG, "Przełączanie modemu w tryb DATA (PPP)...");
    esp_err_t err = esp_modem_set_mode(gsm_dce, ESP_MODEM_MODE_DATA);
    
    if (err == ESP_OK) {
        ESP_LOGI(TAG, "Połączenie PPP zestawione! Uruchamiam klienta MQTT...");
        vTaskDelay(pdMS_TO_TICKS(3000));
        if (!start_mqtt_client()) goto fail;
        return;
    } else {
        ESP_LOGE(TAG, "Błąd negocjacji PPP: %s", esp_err_to_name(err));
    }
fail:
    gsm_cleanup_locked();
}

static void gsm_cleanup_locked(void)
{
    atomic_store(&is_mqtt_connected, false);
    if (mqtt_client) {
        esp_mqtt_client_stop(mqtt_client);
        esp_mqtt_client_destroy(mqtt_client);
        mqtt_client = NULL;
    }
    if (gsm_dce) {
        esp_modem_set_mode(gsm_dce, ESP_MODEM_MODE_COMMAND);
        esp_modem_destroy(gsm_dce);
        gsm_dce = NULL;
    }
    if (gsm_netif) {
        esp_netif_destroy(gsm_netif);
        gsm_netif = NULL;
    }
    atomic_store(&is_mqtt_connected, false);
    // High impedance: ograniczenie zasilania wstecznego przez UART.
    gpio_config_t uart_off = {
        .pin_bit_mask = (1ULL << MODEM_UART_TX_PIN) | (1ULL << MODEM_UART_RX_PIN),
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_DISABLE
    };
    ESP_ERROR_CHECK(gpio_config(&uart_off));
    ESP_ERROR_CHECK(gpio_set_level(GSM_POWER_PIN, 0));
}

static void gsm_worker_task(void *arg)
{
    (void)arg;
    for (;;) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        xSemaphoreTake(gsm_mutex, portMAX_DELAY);
        if (gsm_requested && !gsm_dce) {
            startGSMtwo();
        }
        xSemaphoreGive(gsm_mutex);
    }
}

void gsm_init(void)
{
    gpio_config_t power = {
        .pin_bit_mask = 1ULL << GSM_POWER_PIN,
        .mode = GPIO_MODE_OUTPUT,
        .pull_up_en = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_DISABLE
    };
    ESP_ERROR_CHECK(gpio_config(&power));
    ESP_ERROR_CHECK(gpio_set_level(GSM_POWER_PIN, 0));
    gsm_mutex = xSemaphoreCreateMutex();
    ESP_ERROR_CHECK(gsm_mutex ? ESP_OK : ESP_ERR_NO_MEM);
    ESP_ERROR_CHECK(xTaskCreate(gsm_worker_task, "gsm_worker", 8192, NULL, 5,
                               &gsm_worker) == pdPASS ? ESP_OK : ESP_ERR_NO_MEM);
}

bool gsm_suspend(void)
{
    // Nie usypiaj w trakcie inicjalizacji lub publikacji MQTT.
    if (!gsm_mutex || xSemaphoreTake(gsm_mutex, 0) != pdTRUE) return false;
    gsm_requested = false;
    gsm_cleanup_locked();
    ESP_ERROR_CHECK(gpio_hold_en(GSM_POWER_PIN));
    xSemaphoreGive(gsm_mutex);
    return true;
}

void gsm_resume(void)
{
    xSemaphoreTake(gsm_mutex, portMAX_DELAY);
    ESP_ERROR_CHECK(gpio_hold_dis(GSM_POWER_PIN));
    ESP_ERROR_CHECK(gpio_set_level(GSM_POWER_PIN, 1));
    gsm_requested = true;
    xSemaphoreGive(gsm_mutex);
    xTaskNotifyGive(gsm_worker);
}

// --- TASK WYSYŁAJĄCY DANE LOKALIZACYJNE ---


void lte_sender_task(void *pvParameters)
{
    char json_payload[128];

    while (1)
    {
        xSemaphoreTake(gsm_mutex, portMAX_DELAY);
        if (atomic_load(&is_mqtt_connected) && mqtt_client != NULL)
        {
            float lat = 0.0f;
            float lon = 0.0f;
            bool fix = false;

            get_last_gps_data(&lat, &lon, &fix);

            snprintf(json_payload, sizeof(json_payload),
                     "{\"lat\":%.6f,\"lon\":%.6f,\"fix\":%d}",
                     lat, lon, fix ? 1 : 0);

            int msg_id = esp_mqtt_client_publish(
                mqtt_client,
                "esp32/device/location",
                json_payload,
                0,
                1,
                0
            );

            //ESP_LOGI("LTE_MQTT",  "Publikacja lokalizacji: msg_id=%d, %s", msg_id, json_payload);
        }
        else
        {
            ESP_LOGW("LTE_MQTT",
                     "Brak polaczenia MQTT. Oczekuje...");
        }

        xSemaphoreGive(gsm_mutex);
        vTaskDelay(pdMS_TO_TICKS(4000));
    }
}


/*
void lte_sender_task(void *pvParameters) {
    char json_payload[128];

    float lat, lon;
    bool fix;


    //SYMULACJA GPS
    
    float sim_lat = 52.2297f; 
    float sim_lon = 21.0122f;

    while (1) {
        if (is_mqtt_connected) {
            sim_lat += 0.0001f; 
            sim_lon += 0.0001f;

            snprintf(json_payload, sizeof(json_payload), 
                     "{\"lat\":%.5f,\"lon\":%.5f,\"fix\":1}", 
                     sim_lat, sim_lon);
            
            esp_mqtt_client_publish(mqtt_client, "esp32/device/location", json_payload, 0, 1, 0);
            ESP_LOGI("LTE_MQTT", "Wysłano współrzędne przez MQTT: %s", json_payload);
        } else {
            ESP_LOGW("LTE_MQTT", "Brak połączenia MQTT. Oczekuję...");
        }
        
        vTaskDelay(pdMS_TO_TICKS(4000));
    }
        
}*/