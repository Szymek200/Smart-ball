#include "gsm.h"
#include "driver/uart.h"
#include "esp_log.h"
#include "mqtt_client.h"
#include "audio_player.h"
#include <string.h>
#include <stdatomic.h>
#include <stdio.h>
#include "nvs.h"
#include "sdkconfig.h"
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
// Chronione przez gsm_mutex. Start oczekujący nie może zostać anulowany przez sleep.
static bool gsm_start_pending;
static bool gsm_powered;
static void gsm_cleanup_locked(void);

// Osobna blokada konfiguracji: odczyt BLE nie czeka na rejestrację w sieci.
static SemaphoreHandle_t sim_config_mutex;
static atomic_bool sim_restart_requested = false;
static char pending_pin[GSM_PIN_MAX + 1];
static char sim_operator[33] = "-";
static const gsm_config_t default_sim_config = {
    .apn = "iot", .username = "iot", .password = "", .network = 0, .auth = 1
};
static gsm_config_t sim_config;
static gsm_config_t running_config; // tylko gsm_worker, ważna przez całą sesję PPP

typedef enum {
    SIM_OFF, SIM_PENDING, SIM_STARTING, SIM_AT_ERROR, SIM_PIN_REQUIRED,
    SIM_PIN_FAILED, SIM_PUK_REQUIRED, SIM_NOT_READY, SIM_CONFIGURING, SIM_CONFIG_ERROR,
    SIM_REGISTERING, SIM_NETWORK_ERROR, SIM_PPP, SIM_PPP_ERROR,
    SIM_PPP_AUTH_ERROR, SIM_MQTT_WAIT, SIM_MQTT_ERROR
} sim_state_t;
static atomic_int sim_state = SIM_OFF;

const char *gsm_get_sim_status(void)
{
    static const char *const names[] = {
        "OFF", "PENDING", "STARTING", "AT_ERROR", "PIN_REQUIRED",
        "PIN_FAILED", "PUK_REQUIRED", "SIM_NOT_READY", "CONFIGURING", "CONFIG_ERROR",
        "REGISTERING", "NETWORK_ERROR", "PPP", "PPP_ERROR",
        "PPP_AUTH_ERROR", "MQTT_WAIT", "MQTT_ERROR"
    };
    if (atomic_load(&sim_restart_requested)) return "PENDING";
    int state = atomic_load(&sim_state);
    if (state < 0 || state >= (int)(sizeof(names) / sizeof(names[0]))) return "UNKNOWN";
    return names[state];
}

bool gsm_is_mqtt_connected(void) { return !atomic_load(&sim_restart_requested) && atomic_load(&is_mqtt_connected); }

static bool valid_field(const char *s, size_t max, bool apn)
{
    size_t n = strnlen(s, max + 1);
    if (n > max || (apn && n == 0)) return false;
    for (size_t i = 0; i < n; ++i) {
        unsigned char c = (unsigned char)s[i];
        if (apn) {
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                  (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_')) return false;
        } else if (c < 32 || c > 126 || c == '"' || c == '\\' || c == '|' || c == ':') {
            return false;
        }
    }
    return true;
}

static bool valid_profile(const gsm_config_t *c)
{
    return valid_field(c->apn, GSM_APN_MAX, true) &&
           valid_field(c->username, GSM_USER_MAX, false) &&
           valid_field(c->password, GSM_PASS_MAX, false) && c->network <= 4 && c->auth <= 3;
}

static bool valid_pin(const char *pin)
{
    size_t n = strlen(pin);
    if (!n) return true;
    if (n < 4 || n > GSM_PIN_MAX) return false;
    for (size_t i = 0; i < n; ++i) if (pin[i] < '0' || pin[i] > '9') return false;
    return true;
}

static void load_sim_config(void)
{
    sim_config = default_sim_config;
    nvs_handle_t nvs;
    if (nvs_open("gsm_cfg", NVS_READONLY, &nvs) != ESP_OK) return;
    gsm_config_t stored = {0};
    size_t size = sizeof(stored);
    esp_err_t err = nvs_get_blob(nvs, "profile_v1", &stored, &size);
    nvs_close(nvs);
    if (err == ESP_OK && size == sizeof(stored) && valid_profile(&stored)) {
        sim_config = stored;
    } else {
        ESP_LOGW(TAG, "Brak prawidłowego profilu GSM, używam domyślnego");
    }
}

bool gsm_get_sim_public(gsm_config_t *out, bool *has_password, char *operator_name, size_t operator_size)
{
    if (!sim_config_mutex || !out || !has_password) return false;
    if (xSemaphoreTake(sim_config_mutex, pdMS_TO_TICKS(100)) != pdTRUE) return false;
    *out = sim_config;
    *has_password = out->password[0] != '\0';
    memset(out->password, 0, sizeof(out->password));
    if (operator_name && operator_size) snprintf(operator_name, operator_size, "%s", sim_operator);
    xSemaphoreGive(sim_config_mutex);
    return true;
}

// Wywoływane tylko po walidacji, z zajętą sim_config_mutex.
static bool save_sim_locked(const gsm_config_t *profile, const char *pin)
{
    nvs_handle_t nvs;
    esp_err_t err = nvs_open("gsm_cfg", NVS_READWRITE, &nvs);
    if (err != ESP_OK) return false;
    err = nvs_set_blob(nvs, "profile_v1", profile, sizeof(*profile));
    if (err == ESP_OK) err = nvs_commit(nvs);
    nvs_close(nvs);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Zapis konfiguracji GSM: %s", esp_err_to_name(err));
        return false;
    }
    sim_config = *profile;
    memset(pending_pin, 0, sizeof(pending_pin));
    memcpy(pending_pin, pin, strlen(pin) + 1);
    strcpy(sim_operator, "-");
    atomic_store(&sim_state, SIM_PENDING);
    atomic_store(&sim_restart_requested, true);
    xTaskNotifyGive(gsm_worker);
    return true;
}

// Format: apn|user|password|pin|network|auth|replacePassword
// replacePassword=0 zachowuje hasło w ESP, 1 ustawia także puste hasło.
bool gsm_save_sim_payload(char *payload)
{
    if (!payload || !sim_config_mutex || !gsm_worker) return false;
    char *f[7];
    f[0] = payload;
    for (int i = 1; i < 7; ++i) {
        char *sep = strchr(f[i - 1], '|');
        if (!sep) return false;
        *sep = '\0';
        f[i] = sep + 1;
    }
    if (strchr(f[6], '|') || !valid_field(f[0], GSM_APN_MAX, true) ||
        !valid_field(f[1], GSM_USER_MAX, false) || !valid_field(f[2], GSM_PASS_MAX, false) ||
        !valid_pin(f[3]) || strlen(f[4]) != 1 || f[4][0] < '0' || f[4][0] > '4' ||
        strlen(f[5]) != 1 || f[5][0] < '0' || f[5][0] > '3' ||
        (strcmp(f[6], "0") && strcmp(f[6], "1")) || (f[6][0] == '0' && f[2][0])) return false;
    if (xSemaphoreTake(sim_config_mutex, pdMS_TO_TICKS(100)) != pdTRUE) return false;
    gsm_config_t next = {0};
    strcpy(next.apn, f[0]);
    strcpy(next.username, f[1]);
    strcpy(next.password, f[6][0] == '1' ? f[2] : sim_config.password);
    next.network = (uint8_t)(f[4][0] - '0');
    next.auth = (uint8_t)(f[5][0] - '0');
    bool ok = save_sim_locked(&next, f[3]);
    memset(&next, 0, sizeof(next));
    xSemaphoreGive(sim_config_mutex);
    return ok;
}

bool gsm_reset_sim_config(void)
{
    if (!sim_config_mutex || !gsm_worker ||
        xSemaphoreTake(sim_config_mutex, pdMS_TO_TICKS(100)) != pdTRUE) return false;
    bool ok = save_sim_locked(&default_sim_config, "");
    xSemaphoreGive(sim_config_mutex);
    return ok;
}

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

// Logujemy przebieg UART, ale nigdy echo ani argumenty zawierające hasło/PIN.
static const char *at_log_name(const char *cmd)
{
    if (!strncmp(cmd, "AT+CPIN=", 8)) return "AT+CPIN=<ukryto>";
    if (!strncmp(cmd, "AT+CNCFG=", 9)) return "AT+CNCFG=<ukryto dane APN>";
    if (!strncmp(cmd, "AT+CGAUTH=", 10)) return "AT+CGAUTH=<ukryto dane APN>";
    if (!strncmp(cmd, "AT+CGDCONT=", 11)) return "AT+CGDCONT=<APN>";
    if (!strcmp(cmd, "AT") || !strcmp(cmd, "ATE0") || !strcmp(cmd, "ATH") ||
        !strcmp(cmd, "AT+CPIN?") || !strcmp(cmd, "AT+COPS?") || !strcmp(cmd, "AT+CGATT?") ||
        !strncmp(cmd, "AT+CFUN=", 8) || !strncmp(cmd, "AT+CNMP=", 8) ||
        !strncmp(cmd, "AT+CMNB=", 8) || !strncmp(cmd, "AT+IPR=", 7)) return cmd;
    return "AT=<ukryto>";
}

static bool at_exchange(const char *cmd, const char *expected, uint32_t timeout_ms,
                        char *sim_reply, size_t reply_size, const char *reply_prefix)
{
    char line[384];
    size_t used = 0;
    bool overflow = false;
    bool matched = expected == NULL || strcmp(expected, "OK") == 0;
    const char *label = at_log_name(cmd);
    if (sim_reply && reply_size) sim_reply[0] = '\0';
    ESP_LOGI(TAG, "UART TX: %s", label);
    esp_err_t err = uart_flush_input(UART_PORT_NUM);
    if (err != ESP_OK || uart_write_bytes(UART_PORT_NUM, cmd, strlen(cmd)) != (int)strlen(cmd) ||
        uart_write_bytes(UART_PORT_NUM, "\r\n", 2) != 2) {
        ESP_LOGE(TAG, "UART: błąd zapisu komendy %s", label);
        return false;
    }
    err = uart_wait_tx_done(UART_PORT_NUM, pdMS_TO_TICKS(100));
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "UART: TX timeout dla %s: %s", label, esp_err_to_name(err));
        return false;
    }
    TickType_t start = xTaskGetTickCount();
    while (xTaskGetTickCount() - start < pdMS_TO_TICKS(timeout_ms)) {
        uint8_t buf[128];
        int n = uart_read_bytes(UART_PORT_NUM, buf, sizeof(buf), pdMS_TO_TICKS(100));
        if (n < 0) { ESP_LOGE(TAG, "UART: błąd odczytu %s", label); return false; }
        for (int i = 0; i < n; ++i) {
            char c = (char)buf[i];
            if (c == '\r' || c == '\n') {
                if (!overflow && used) {
                    line[used] = '\0';
                    char *p = line;
                    while (*p == ' ' || *p == '\t') ++p;
                    size_t len = strlen(p);
                    while (len && (p[len-1] == ' ' || p[len-1] == '\t')) p[--len] = '\0';
                    if (strcmp(p, "OK") == 0) {
                        if (matched) ESP_LOGI(TAG, "UART RX: OK (%s)", label);
                        else ESP_LOGW(TAG, "UART RX: OK, ale brak oczekiwanej odpowiedzi (%s)", label);
                        return matched;
                    }
                    if (strcmp(p, "ERROR") == 0 || strncmp(p, "+CME ERROR:", 11) == 0 ||
                        strncmp(p, "+CMS ERROR:", 11) == 0) {
                        ESP_LOGE(TAG, "UART RX: %s (%s)", p[0] == '+' ?
                                 (strncmp(p, "+CME", 4) == 0 ? "+CME ERROR" : "+CMS ERROR") : "ERROR", label);
                        return false;
                    }
                    // Początek linii może być zakłócony po włączeniu zasilania.
                    // Przy samym AT akceptujemy końcowe OK poprzedzone nieprintowalnym szumem.
                    if (!strcmp(cmd, "AT") && len > 2 && !strcmp(p + len - 2, "OK")) {
                        bool noise = true;
                        for (size_t j = 0; j < len - 2; ++j)
                            if ((unsigned char)p[j] >= 32 && (unsigned char)p[j] <= 126) noise = false;
                        if (noise) { ESP_LOGI(TAG, "UART RX: OK (AT, szum startowy)"); return true; }
                    }
                    if (expected && strcmp(p, expected) == 0) matched = true;
                    if (!strcmp(cmd, "AT+CGATT?") && !strncmp(p, "+CGATT:", 7)) {
                        const char *v = p + 7;
                        while (*v == ' ' || *v == '\t') ++v;
                        if (!strcmp(v, "1")) {
                            ESP_LOGI(TAG, "UART RX: +CGATT: 1");
                            if (expected && !strcmp(expected, "+CGATT: 1")) matched = true;
                        } else if (!strcmp(v, "0")) ESP_LOGI(TAG, "UART RX: +CGATT: 0");
                    }
                    if (sim_reply && reply_size && reply_prefix &&
                        strncmp(p, reply_prefix, strlen(reply_prefix)) == 0) {
                        const char *v = p + strlen(reply_prefix);
                        while (*v == ' ' || *v == '\t') ++v;
                        snprintf(sim_reply, reply_size, "%s", v);
                    }
                }
                used = 0;
                overflow = false;
            } else if (used < sizeof(line) - 1) {
                line[used++] = c;
            } else overflow = true;
        }
    }
    ESP_LOGW(TAG, "UART: timeout po %lu ms (%s)", (unsigned long)timeout_ms, label);
    return false;
}

bool sim7070g_send_cmd_check(const char *cmd, const char *expected_resp, uint32_t timeout_ms)
{
    return at_exchange(cmd, expected_resp, timeout_ms, NULL, 0, NULL);
}

static bool sim_ready(char *pin, bool require_confirmation)
{
    char state[32] = {0};
    // Karta może jeszcze się inicjalizować; ponawiamy tylko odczyt, nigdy PIN.
    bool confirmed = false;
    for (int i = 0; i < (require_confirmation ? 8 : 1); ++i) {
        if (atomic_load(&sim_restart_requested)) return false;
        if (at_exchange("AT+CPIN?", "OK", 2000, state, sizeof(state), "+CPIN:") && state[0]) { confirmed = true; break; }
        vTaskDelay(pdMS_TO_TICKS(500));
    }
    if (!confirmed) {
        if (!require_confirmation) {
            ESP_LOGW(TAG, "Nie potwierdzono CPIN; kontynuuję sprawdzoną ścieżkę rejestracji");
            return true;
        }
        atomic_store(&sim_state, SIM_NOT_READY);
        return false;
    }
    if (!strcmp(state, "READY") || !strcmp(state, "SIM PIN") || !strcmp(state, "SIM PUK"))
        ESP_LOGI(TAG, "SIM: %s", state);
    if (!strcmp(state, "READY")) return true;
    if (!strcmp(state, "SIM PUK")) { atomic_store(&sim_state, SIM_PUK_REQUIRED); return false; }
    if (strcmp(state, "SIM PIN")) { atomic_store(&sim_state, SIM_NOT_READY); return false; }
    if (!pin[0]) { atomic_store(&sim_state, SIM_PIN_REQUIRED); return false; }
    if (atomic_load(&sim_restart_requested)) return false;
    char cmd[32];
    snprintf(cmd, sizeof(cmd), "AT+CPIN=\"%s\"", pin);
    memset(pin, 0, GSM_PIN_MAX + 1);
    bool ok = sim7070g_send_cmd_check(cmd, "OK", 10000);
    memset(cmd, 0, sizeof(cmd));
    if (!ok) { atomic_store(&sim_state, SIM_PIN_FAILED); return false; }
    for (int i = 0; i < 10; ++i) {
        if (atomic_load(&sim_restart_requested)) return false;
        if (at_exchange("AT+CPIN?", "OK", 2000, state, sizeof(state), "+CPIN:") && !strcmp(state, "READY")) return true;
        vTaskDelay(pdMS_TO_TICKS(500));
    }
    atomic_store(&sim_state, SIM_PIN_FAILED);
    return false;
}

// --- GŁÓWNA INICJALIZACJA GSM ---

static void startGSMtwo(gsm_config_t *cfg, char *pin) {
    atomic_store(&sim_state, SIM_STARTING);
    bool uart_owned = false;
    esp_err_t uart_err;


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

    ESP_LOGI(TAG, "UART%d: TX=%d RX=%d, 115200 baud", (int)UART_PORT_NUM,
             MODEM_UART_TX_PIN, MODEM_UART_RX_PIN);
    uart_err = uart_driver_install(UART_PORT_NUM, BUF_SIZE, 0, 0, NULL, 0);
    if (uart_err != ESP_OK) { ESP_LOGE(TAG, "uart_driver_install: %s", esp_err_to_name(uart_err)); goto at_fail; }
    uart_owned = true;
    uart_err = uart_param_config(UART_PORT_NUM, &uart_config);
    if (uart_err != ESP_OK) { ESP_LOGE(TAG, "uart_param_config: %s", esp_err_to_name(uart_err)); goto at_fail; }
    uart_err = uart_set_pin(UART_PORT_NUM, MODEM_UART_TX_PIN, MODEM_UART_RX_PIN, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE);
    if (uart_err != ESP_OK) { ESP_LOGE(TAG, "uart_set_pin: %s", esp_err_to_name(uart_err)); goto at_fail; }
    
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

    if (!sync_ok) goto at_fail;
    if (atomic_load(&sim_restart_requested)) goto fail;
    // Nie dodajemy obowiązkowego ATE0/CFUN=1 przed działającą sekwencją Orange.
    // Wyjątek: użytkownik jawnie podał jednorazowy PIN. Odblokuj przed konfiguracją.
    if (pin[0]) {
        if (!sim7070g_send_cmd_check("AT+CFUN=1", "OK", 10000)) goto at_fail;
        if (!sim_ready(pin, true)) goto fail;
        memset(pin, 0, GSM_PIN_MAX + 1);
    }

    char cmd[320];
    const unsigned cnmp[] = {38, 38, 38, 13, 2};
    const unsigned cmnb[] = {3, 1, 2, 3, 3};
    bool orange_legacy = !strcmp(cfg->apn, "iot") && !strcmp(cfg->username, "iot") &&
                         !cfg->password[0] && cfg->auth == 1;
    bool original_profile = orange_legacy && cfg->network == 0;
    ESP_LOGI(TAG, "Konfiguracja GSM: tryb=%u, auth=%u, profil=%s", (unsigned)cfg->network,
             (unsigned)cfg->auth, original_profile ? "Orange IoT (oryginalny)" : "użytkownika");
    atomic_store(&sim_state, SIM_CONFIGURING);
    // Oryginalny kod Orange nie przerywał po błędach CFUN/CNMP/CMNB.
    // Błąd APN jest zawsze krytyczny, żeby nie użyć poprzedniego profilu.
    if (!sim7070g_send_cmd_check("AT+CFUN=0", "OK", 10000) && !original_profile) goto fail;
    vTaskDelay(pdMS_TO_TICKS(1000));
    snprintf(cmd, sizeof(cmd), "AT+CNMP=%u", cnmp[cfg->network]);
    if (!sim7070g_send_cmd_check(cmd, "OK", 2000) && !original_profile) goto fail;
    if (cfg->network != 3) {
        snprintf(cmd, sizeof(cmd), "AT+CMNB=%u", cmnb[cfg->network]);
        if (!sim7070g_send_cmd_check(cmd, "OK", 2000) && !original_profile) goto fail;
    }
    snprintf(cmd, sizeof(cmd), "AT+CGDCONT=1,\"IP\",\"%s\"", cfg->apn);
    if (!sim7070g_send_cmd_check(cmd, "OK", 2000)) goto fail;
    // Dla Orange nie wysyłamy w ogóle CGAUTH — tak było w oryginalnym kodzie.
    if (!orange_legacy) {
        if (cfg->auth == 0) {
            if (!sim7070g_send_cmd_check("AT+CGAUTH=1,0", "OK", 3000))
                ESP_LOGW(TAG, "CGAUTH=0 niepotwierdzone; kontynuuję z CNCFG");
        } else {
            snprintf(cmd, sizeof(cmd), "AT+CGAUTH=1,%u,\"%s\",\"%s\"",
                     (unsigned)cfg->auth, cfg->password, cfg->username);
            if (!sim7070g_send_cmd_check(cmd, "OK", 3000)) goto fail;
        }
    }
    snprintf(cmd, sizeof(cmd), "AT+CNCFG=0,1,\"%s\",\"%s\",\"%s\",%u",
             cfg->apn, cfg->username, cfg->password, (unsigned)cfg->auth);
    if (!sim7070g_send_cmd_check(cmd, "OK", 2000)) goto fail;
    memset(cmd, 0, sizeof(cmd));
    if (!sim7070g_send_cmd_check("AT+CFUN=1", "OK", 10000) && !original_profile) goto fail;
    // Orange bez PIN-u zachowuje oryginalną sekwencję bez dodatkowego CPIN.
    // Inne profile mogą sprawdzić blokadę SIM przed rejestracją.
    if (!original_profile && !sim_ready(pin, false)) goto fail;
    ESP_LOGI(TAG, "Oczekiwanie na rejestrację w sieci...");
    atomic_store(&sim_state, SIM_REGISTERING);
    bool network_ok = false;
    for (int i = 0; i < 60; ++i) {
        if (atomic_load(&sim_restart_requested)) goto fail;
        if (sim7070g_send_cmd_check("AT+CGATT?", "+CGATT: 1", 2000)) {
            network_ok = true;
            break;
        }
        vTaskDelay(pdMS_TO_TICKS(1000));
    }
    if (!network_ok) { atomic_store(&sim_state, SIM_NETWORK_ERROR); goto fail; }
    ESP_LOGI(TAG, "Sukces! Modem zarejestrowany w sieci (CGATT=1)");

    // Odczyt operatora przed przekazaniem UART do PPP; bez zakłócania transmisji danych.
    char cops[128];
    if (at_exchange("AT+COPS?", "OK", 3000, cops, sizeof(cops), "+COPS:")) {
        char *begin = strchr(cops, '"');
        char *end = begin ? strchr(begin + 1, '"') : NULL;
        if (end && end > begin + 1 && xSemaphoreTake(sim_config_mutex, pdMS_TO_TICKS(100)) == pdTRUE) {
            size_t len = (size_t)(end - begin - 1);
            if (len >= sizeof(sim_operator)) len = sizeof(sim_operator) - 1;
            if (!atomic_load(&sim_restart_requested)) {
                for (size_t i = 0; i < len; ++i) {
                    unsigned char c = (unsigned char)begin[i + 1];
                    sim_operator[i] = (c >= 32 && c <= 126 && c != ':') ? (char)c : '?';
                }
                sim_operator[len] = '\0';
            }
            xSemaphoreGive(sim_config_mutex);
        }
    }
    if (atomic_load(&sim_restart_requested)) goto fail;

    // 3. Twardy reset UART przed oddaniem go do esp_modem (PPP)
    ESP_LOGI(TAG, "Przekazywanie kontroli do systemowego stosu PPP (esp_modem)...");
    uart_driver_delete(UART_PORT_NUM);
    uart_owned = false;
    gpio_reset_pin(MODEM_UART_TX_PIN);
    gpio_reset_pin(MODEM_UART_RX_PIN);
    vTaskDelay(pdMS_TO_TICKS(500)); 

    // 4. Uruchomienie interfejsu sieciowego PPP
    esp_modem_dte_config_t dte_config = ESP_MODEM_DTE_DEFAULT_CONFIG();
    dte_config.uart_config.tx_io_num = MODEM_UART_TX_PIN; 
    dte_config.uart_config.rx_io_num = MODEM_UART_RX_PIN; 
    dte_config.uart_config.port_num = UART_PORT_NUM; 
    dte_config.uart_config.baud_rate = 115200;

    atomic_store(&sim_state, SIM_PPP);
    esp_netif_config_t netif_ppp_config = ESP_NETIF_DEFAULT_PPP();
    gsm_netif = esp_netif_new(&netif_ppp_config);
    if (!gsm_netif) goto ppp_fail;
    // PPP i kontekst PDP to różne mechanizmy uwierzytelniania.
    // Domyślna karta Orange działała bez dodatkowego uwierzytelniania PPP.
    if (!orange_legacy && cfg->auth != 0) {
        unsigned auth = 0;
#if defined(CONFIG_LWIP_PPP_PAP_SUPPORT) && CONFIG_LWIP_PPP_PAP_SUPPORT
        if (cfg->auth == 1 || cfg->auth == 3) auth |= NETIF_PPP_AUTHTYPE_PAP;
#endif
#if defined(CONFIG_LWIP_PPP_CHAP_SUPPORT) && CONFIG_LWIP_PPP_CHAP_SUPPORT
        if (cfg->auth == 2 || cfg->auth == 3) auth |= NETIF_PPP_AUTHTYPE_CHAP;
#endif
#if (defined(CONFIG_LWIP_PPP_PAP_SUPPORT) && CONFIG_LWIP_PPP_PAP_SUPPORT) || (defined(CONFIG_LWIP_PPP_CHAP_SUPPORT) && CONFIG_LWIP_PPP_CHAP_SUPPORT)
        if (!auth || esp_netif_ppp_set_auth(gsm_netif, (esp_netif_auth_type_t)auth,
                                           cfg->username, cfg->password) != ESP_OK) {
#else
        if (!auth) {
#endif
            atomic_store(&sim_state, SIM_PPP_AUTH_ERROR);
            goto fail;
        }
    }
    
    // Zmieniono wbudowany sterownik na uniwersalny SIM7070, który lepiej współgra z tą konfiguracją (zamiast SIM7000)
    esp_modem_dce_config_t dce_config = ESP_MODEM_DCE_DEFAULT_CONFIG(cfg->apn); 
    gsm_dce = esp_modem_new_dev(ESP_MODEM_DCE_SIM7070, &dte_config, &dce_config, gsm_netif);
    if (!gsm_dce) goto ppp_fail;
    
    ESP_LOGI(TAG, "Przełączanie modemu w tryb DATA (PPP)...");
    esp_err_t err = esp_modem_set_mode(gsm_dce, ESP_MODEM_MODE_DATA);
    
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Błąd przełączenia DATA (PPP): %s", esp_err_to_name(err));
        goto ppp_fail;
    }
    // Oryginalna ścieżka: uruchom klienta MQTT po 3 s. Nie blokuj startu MQTT
    // nowym obowiązkowym pollingiem IP — klient sam ponawia połączenie.
    ESP_LOGI(TAG, "Modem w trybie DATA (PPP). Oczekiwanie 3 s przed MQTT...");
    vTaskDelay(pdMS_TO_TICKS(3000));
    if (atomic_load(&sim_restart_requested)) goto fail;
    esp_netif_ip_info_t info = {0};
    if (esp_netif_get_ip_info(gsm_netif, &info) == ESP_OK && info.ip.addr != 0)
        ESP_LOGI(TAG, "PPP: adres IP przydzielony");
    else ESP_LOGW(TAG, "PPP: brak IP w tej chwili; MQTT będzie ponawiał połączenie");
    atomic_store(&sim_state, SIM_MQTT_WAIT);
    ESP_LOGI(TAG, "Uruchamiam klienta MQTT...");
    if (!start_mqtt_client()) { atomic_store(&sim_state, SIM_MQTT_ERROR); goto fail; }
    return;
at_fail:
    atomic_store(&sim_state, SIM_AT_ERROR);
    goto fail;
ppp_fail:
    atomic_store(&sim_state, SIM_PPP_ERROR);
fail:
    if (atomic_load(&sim_state) == SIM_CONFIGURING) atomic_store(&sim_state, SIM_CONFIG_ERROR);
    if (atomic_load(&sim_restart_requested)) atomic_store(&sim_state, SIM_PENDING);
    if (atomic_load(&sim_restart_requested)) ESP_LOGI(TAG, "Inicjalizacja przerwana przez zmianę profilu");
    else ESP_LOGE(TAG, "Inicjalizacja GSM przerwana; status=%s", gsm_get_sim_status());
    if (uart_owned) uart_driver_delete(UART_PORT_NUM);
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
    gsm_powered = false;
}

static void gsm_worker_task(void *arg)
{
    (void)arg;
    ESP_LOGI(TAG, "gsm_worker: gotowy");
    for (;;) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        xSemaphoreTake(gsm_mutex, portMAX_DELAY);
        if (gsm_requested && (!gsm_dce || atomic_load(&sim_restart_requested))) {
            // Profil pobieramy atomowo. Zmiana w trakcie startu wyśle kolejne powiadomienie.
            char pin[GSM_PIN_MAX + 1];
            xSemaphoreTake(sim_config_mutex, portMAX_DELAY);
            running_config = sim_config;
            memcpy(pin, pending_pin, sizeof(pin));
            memset(pending_pin, 0, sizeof(pending_pin));
            bool restart = atomic_exchange(&sim_restart_requested, false);
            xSemaphoreGive(sim_config_mutex);
            // Przy zwykłym starcie zachowaj zasilanie włączone przez gsm_resume().
            // Pełne wyłączenie tylko gdy istnieje poprzednia sesja do zamknięcia.
            if (restart && (gsm_dce || gsm_netif || mqtt_client)) {
                ESP_LOGI(TAG, "gsm_worker: restart po zmianie profilu GSM");
                gsm_cleanup_locked();
                vTaskDelay(pdMS_TO_TICKS(1000));
            }
            if (!gsm_powered) {
                ESP_ERROR_CHECK(gpio_hold_dis(GSM_POWER_PIN));
                ESP_ERROR_CHECK(gpio_set_level(GSM_POWER_PIN, 1));
                gsm_powered = true;
            }
            ESP_LOGI(TAG, "gsm_worker: start inicjalizacji SIM7070G, GPIO%d=1", (int)GSM_POWER_PIN);
            startGSMtwo(&running_config, pin);
            memset(pin, 0, sizeof(pin));
            gsm_start_pending = false;
        } else if (!gsm_requested) {
            ESP_LOGI(TAG, "gsm_worker: GSM uśpiony; profil zostanie użyty przy wybudzeniu");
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
    sim_config_mutex = xSemaphoreCreateMutex();
    ESP_ERROR_CHECK(sim_config_mutex ? ESP_OK : ESP_ERR_NO_MEM);
    load_sim_config();
    ESP_LOGI(TAG, "gsm_init: profil NVS załadowany, GPIO%d zasilania skonfigurowane", (int)GSM_POWER_PIN);
    gsm_mutex = xSemaphoreCreateMutex();
    ESP_ERROR_CHECK(gsm_mutex ? ESP_OK : ESP_ERR_NO_MEM);
    ESP_ERROR_CHECK(xTaskCreate(gsm_worker_task, "gsm_worker", 8192, NULL, 5,
                               &gsm_worker) == pdPASS ? ESP_OK : ESP_ERR_NO_MEM);
}

bool gsm_suspend(void)
{
    // Nie usypiaj w trakcie inicjalizacji lub publikacji MQTT.
    if (!gsm_mutex || xSemaphoreTake(gsm_mutex, 0) != pdTRUE) return false;
    if (gsm_start_pending) {
        xSemaphoreGive(gsm_mutex);
        return false;
    }
    gsm_requested = false;
    ESP_LOGI(TAG, "gsm_suspend: wyłączenie GSM");
    gsm_cleanup_locked();
    atomic_store(&sim_state, atomic_load(&sim_restart_requested) ? SIM_PENDING : SIM_OFF);
    xSemaphoreTake(sim_config_mutex, portMAX_DELAY);
    strcpy(sim_operator, "-");
    xSemaphoreGive(sim_config_mutex);
    ESP_ERROR_CHECK(gpio_hold_en(GSM_POWER_PIN));
    xSemaphoreGive(gsm_mutex);
    return true;
}

void gsm_resume(void)
{
    xSemaphoreTake(gsm_mutex, portMAX_DELAY);
    ESP_ERROR_CHECK(gpio_hold_dis(GSM_POWER_PIN));
    ESP_ERROR_CHECK(gpio_set_level(GSM_POWER_PIN, 1));
    gsm_powered = true;
    gsm_requested = true;
    if (!gsm_dce) {
        gsm_start_pending = true;
        if (!atomic_load(&sim_restart_requested)) atomic_store(&sim_state, SIM_STARTING);
    }
    ESP_LOGI(TAG, "gsm_resume: GPIO%d=1, powiadomienie zadania GSM", (int)GSM_POWER_PIN);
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
            if (gsm_start_pending) {
                ESP_LOGI("LTE_MQTT", "Oczekiwanie na start zadania GSM...");
            } else {
                ESP_LOGW("LTE_MQTT", "Brak polaczenia MQTT. Oczekuje... (GSM: %s)", gsm_get_sim_status());
            }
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