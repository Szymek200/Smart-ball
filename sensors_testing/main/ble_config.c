#include "ble_config.h"
#include "esp_log.h"
#include <string.h>
#include <stdio.h>
#include <stdint.h>
#include <stdatomic.h>
#include "sdkconfig.h"
#include "esp_timer.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"
#include "host/ble_store.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nimble/nimble_npl.h"
#include "nimble/hci_common.h"

#include "measure.h"
#include "config_manager.h"
#include "gsm.h"


void ble_store_config_init(void);

static const char *TAG = "BLE_CONFIG";

static uint16_t gatt_char_val_handle;
static uint8_t ble_addr_type;

#define PAIRING_WINDOW_MS 60000

#define AUTO_PAIR_IF_EMPTY 1

#if defined(CONFIG_BT_NIMBLE_MAX_BONDS) && CONFIG_BT_NIMBLE_MAX_BONDS > 0
#define MAX_BONDED_PEERS CONFIG_BT_NIMBLE_MAX_BONDS
#else
#define MAX_BONDED_PEERS 3
#endif


static bool is_pairing_mode = false;
static int64_t pairing_deadline_us = 0;
static bool reset_pending = false;
static bool reset_failed = false;
static bool reset_done = false;
static bool closing_link = false;
static bool link_was_bonded = false;
static bool link_repairing = false;
static bool link_verified = false;
static char sim_rx[GSM_SIM_PAYLOAD_MAX + 1];
static size_t sim_rx_len;
static bool sim_rx_active;
static void sim_rx_clear(void)
{
    memset(sim_rx, 0, sizeof(sim_rx));
    sim_rx_len = 0;
    sim_rx_active = false;
}

// Dostęp z button_task / ble_data_tx_task.
static atomic_int ui_state = BLE_UI_OFF;
static atomic_bool ble_ready = false;
static struct ble_npl_event advertise_event;
static struct ble_npl_event pairing_event;
static struct ble_npl_event reset_event;
static struct ble_npl_callout pairing_timer;

static void advertise_event_cb(struct ble_npl_event *ev);
static void pairing_event_cb(struct ble_npl_event *ev);
static void reset_event_cb(struct ble_npl_event *ev);
static void pairing_timer_cb(struct ble_npl_event *ev);
static void request_advertise(void);
static void finish_reset(void);
static bool stop_advertising(void);

static void set_ui_state(ble_ui_state_t state)
{
    atomic_store(&ui_state, state);
}

ble_ui_state_t ble_get_ui_state(void)
{
    return (ble_ui_state_t)atomic_load(&ui_state);
}

// Zmienne konfiguracyjne z pliku measure
extern float config_wake_ths_g;
extern float config_sleep_ths_g;
extern int config_idle_time_s;
extern float crash_threshold_g;

bool is_phone_connected = false;
static atomic_bool is_notify_enabled = false;

// Usługa GATT: "D7863B5F-AD11-431D-8A2D-05BD307ACB96"
static const ble_uuid128_t gatt_svr_svc_uuid =
    BLE_UUID128_INIT(0x96, 0xCB, 0x7A, 0x30, 0xBD, 0x05, 0x2D, 0x8A, 0x1D, 0x43, 0x11, 0xAD, 0x5F, 0x3B, 0x86, 0xD7);

// Charakterystyka konfiguracyjna (Write/Read): "07694EBE-272D-4D30-ADB0-223B449DBF48"
static const ble_uuid128_t gatt_svr_chr_uuid =
    BLE_UUID128_INIT(0x48, 0xBF, 0x9D, 0x44, 0x3B, 0x22, 0xB0, 0xAD, 0x30, 0x4D, 0x2D, 0x27, 0xBE, 0x4E, 0x69, 0x07);

// Charakterystyka danych (Notify): "1C081A8B-3707-4E39-A5BA-2D10191AE744"
static const ble_uuid128_t gatt_data_chr_uuid =
    BLE_UUID128_INIT(0x44, 0xE7, 0x1A, 0x19, 0x10, 0x2D, 0xBA, 0xA5, 0x39, 0x4E, 0x07, 0x37, 0x8B, 0x1A, 0x08, 0x1C);

static void ble_app_on_reset(int reason);
static void ble_app_on_sync(void);
static void ble_host_task(void *param);
static void ble_data_tx_task(void *pvParameters);
static void ble_app_advertise(void);
static int ble_app_gap_event(struct ble_gap_event *event, void *arg);
static int gatt_svr_chr_access(uint16_t conn_handle, uint16_t attr_handle, struct ble_gatt_access_ctxt *ctxt, void *arg);

// Przechowujemy identyfikator aktywnego połączenia i uchwyt charakterystyki
static atomic_uint_least16_t active_conn_handle = BLE_HS_CONN_HANDLE_NONE;
static uint16_t gatt_data_char_val_handle;

// Tablica charakterystyk GATT
static const struct ble_gatt_chr_def gatt_svr_chrs[] = {
    {
        //Charakterystyka konfiguracyjna (ZAPIS / ODCZYT)
        .uuid = &gatt_svr_chr_uuid.u,
        .access_cb = gatt_svr_chr_access,
        .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_WRITE |
                 BLE_GATT_CHR_F_READ_ENC | BLE_GATT_CHR_F_WRITE_ENC |
                 BLE_GATT_CHR_F_WRITE_NO_RSP,
        .val_handle = &gatt_char_val_handle,
    },
    {
        //Charakterystyka NOTIFY
        .uuid = &gatt_data_chr_uuid.u,
        .access_cb = gatt_svr_chr_access,
        .flags = BLE_GATT_CHR_F_NOTIFY | BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC,
        .val_handle = &gatt_data_char_val_handle,
    },
    { 0 } 
};

// Tablica usług GATT
static const struct ble_gatt_svc_def gatt_svr_svcs[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &gatt_svr_svc_uuid.u,
        .characteristics = gatt_svr_chrs,
    },
    { 0 }
};

// Inicjalizacja stosu BLE
void ble_config_init(void) {
    int rc;

    ESP_LOGW(TAG, "SMARTBALL MEASURE V2.1");
    ESP_LOGW(TAG, "BUILD: %s %s", __DATE__, __TIME__);

    rc = nimble_port_init();
    if (rc != 0) {
        ESP_LOGE(TAG, "Błąd nimble_port_init: %d", rc);
        set_ui_state(BLE_UI_ERROR);
        return;
    }

    ble_hs_cfg.reset_cb = ble_app_on_reset;
    ble_hs_cfg.sync_cb = ble_app_on_sync;
    ble_hs_cfg.sm_io_cap = BLE_HS_IO_NO_INPUT_OUTPUT; 
    
    // Wlączenie trwalego parowania (Bonding)
    ble_hs_cfg.sm_bonding = 1; 
    ble_hs_cfg.sm_sc = 1; // Secure Connections    
    
    // Dystrybucja kluczy szyfrujacych
    ble_hs_cfg.sm_our_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
 
    ble_svc_gap_init();
    ble_svc_gatt_init();

    rc = ble_gatts_count_cfg(gatt_svr_svcs);
    if (rc != 0) {
        ESP_LOGE(TAG, "Błąd ble_gatts_count_cfg: %d", rc);
        set_ui_state(BLE_UI_ERROR);
        return;
    }

    rc = ble_gatts_add_svcs(gatt_svr_svcs);
    if (rc != 0) {
        ESP_LOGE(TAG, "Błąd ble_gatts_add_svcs: %d", rc);
        set_ui_state(BLE_UI_ERROR);
        return;
    }

    rc = ble_svc_gap_device_name_set("SmartBall");
    if (rc != 0) {
        ESP_LOGE(TAG, "Błąd ble_svc_gap_device_name_set: %d", rc);
    }

    ble_hs_cfg.store_status_cb = ble_store_util_status_rr;
    
    ble_store_config_init();

    
    ble_npl_event_init(&advertise_event, advertise_event_cb, NULL);
    ble_npl_event_init(&pairing_event, pairing_event_cb, NULL);
    ble_npl_event_init(&reset_event, reset_event_cb, NULL);
    ble_npl_callout_init(&pairing_timer, nimble_port_get_dflt_eventq(),
                         pairing_timer_cb, NULL);

    nimble_port_freertos_init(ble_host_task);


    xTaskCreate(ble_data_tx_task, "ble_data_tx_task", 4096, NULL, 5, NULL);
}

static void ble_host_task(void *param) {
    ESP_LOGI(TAG, "NimBLE Host Task uruchomiony.");
    nimble_port_run();
    nimble_port_freertos_deinit();
}

static bool pairing_expired(void)
{
    return is_pairing_mode && pairing_deadline_us != 0 &&
           esp_timer_get_time() >= pairing_deadline_us;
}

static void close_pairing_mode(void)
{
    is_pairing_mode = false;
    pairing_deadline_us = 0;
    ble_npl_callout_stop(&pairing_timer);
}

static void request_advertise(void)
{
  
    ble_npl_eventq_put(nimble_port_get_dflt_eventq(), &advertise_event);
}

static void advertise_event_cb(struct ble_npl_event *ev)
{
    (void)ev;
    ble_app_advertise();
}

static bool stop_advertising(void)
{
    if (!ble_gap_adv_active()) return true;
    int rc = ble_gap_adv_stop();
    if (rc != 0 && rc != BLE_HS_EALREADY) {
        ESP_LOGE(TAG, "Nie można zatrzymać reklamowania: %d", rc);
        set_ui_state(BLE_UI_ERROR);
        return false;
    }
    return true;
}

static bool disconnect_current_link(void)
{
    uint16_t handle = atomic_load(&active_conn_handle);
    if (handle == BLE_HS_CONN_HANDLE_NONE) return true;
    closing_link = true;
    link_verified = false;
    if (ble_get_ui_state() == BLE_UI_CONNECTED) set_ui_state(BLE_UI_OFF);
    atomic_store(&is_notify_enabled, false);
    int rc = ble_gap_terminate(handle, BLE_ERR_REM_USER_CONN_TERM);
    if (rc != 0 && rc != BLE_HS_EALREADY) {
        ESP_LOGE(TAG, "Nie można rozłączyć telefonu: %d", rc);
        set_ui_state(BLE_UI_ERROR);
        return false;
    }
    return true;
}

static int get_bonded_peers(ble_addr_t *peers, int *count)
{
    *count = 0;
    int rc = ble_store_util_bonded_peers(peers, count, MAX_BONDED_PEERS);
    if (rc != 0) ESP_LOGE(TAG, "Błąd odczytu listy bondów: %d", rc);
    return rc;
}

static bool peer_is_bonded(const ble_addr_t *addr)
{
    ble_addr_t peers[MAX_BONDED_PEERS];
    int count;
    if (get_bonded_peers(peers, &count) != 0) return false;
    for (int i = 0; i < count; ++i) {
        // 0/2 = public/public identity, 1/3 = random/random identity.
        if ((peers[i].type & 1) == (addr->type & 1) &&
            memcmp(peers[i].val, addr->val, sizeof(addr->val)) == 0) {
            return true;
        }
    }
    return false;
}

static void ble_app_on_sync(void)
{
    int rc = ble_hs_util_ensure_addr(0);
    if (rc != 0) {
        ESP_LOGE(TAG, "Błąd ble_hs_util_ensure_addr: %d", rc);
        set_ui_state(BLE_UI_ERROR);
        return;
    }
    rc = ble_hs_id_infer_auto(0, &ble_addr_type);
    if (rc != 0) {
        ESP_LOGE(TAG, "Błąd ble_hs_id_infer_auto: %d", rc);
        set_ui_state(BLE_UI_ERROR);
        return;
    }
    atomic_store(&ble_ready, true);
    ESP_LOGI(TAG, "BLE zsynchronizowany");
    if (!reset_pending && !reset_failed && !reset_done) request_advertise();
}

static void ble_app_advertise(void)
{
    if (!atomic_load(&ble_ready) || reset_pending || reset_failed || reset_done ||
        atomic_load(&active_conn_handle) != BLE_HS_CONN_HANDLE_NONE ||
        ble_gap_adv_active()) return;

    if (pairing_expired()) close_pairing_mode();

    ble_addr_t bonded_addrs[MAX_BONDED_PEERS];
    int num_bonded;
    int rc = get_bonded_peers(bonded_addrs, &num_bonded);
    if (rc != 0) {
        
        set_ui_state(BLE_UI_ERROR);
        return;
    }

    if (!is_pairing_mode && num_bonded == 0) {
#if AUTO_PAIR_IF_EMPTY
        is_pairing_mode = true;
        pairing_deadline_us = 0;
#else
        set_ui_state(BLE_UI_OFF);
        return;
#endif
    }

    struct ble_gap_adv_params adv_params = {0};
    struct ble_hs_adv_fields fields = {0};
    struct ble_hs_adv_fields rsp = {0};
    const char *name = "SmartBall";
    fields.flags = BLE_HS_ADV_F_BREDR_UNSUP;
    adv_params.conn_mode = BLE_GAP_CONN_MODE_UND;
    int32_t duration_ms = BLE_HS_FOREVER;

    if (is_pairing_mode) {
        fields.flags |= BLE_HS_ADV_F_DISC_GEN;
        fields.name = (uint8_t *)name;
        fields.name_len = strlen(name);
        fields.name_is_complete = 1;
        adv_params.disc_mode = BLE_GAP_DISC_MODE_GEN;
        adv_params.filter_policy = BLE_HCI_ADV_FILT_NONE;
        if (pairing_deadline_us != 0) {
            int64_t left_us = pairing_deadline_us - esp_timer_get_time();
            if (left_us <= 0) {
                close_pairing_mode();
                request_advertise();
                return;
            }
            duration_ms = (int32_t)((left_us + 999) / 1000);
        }
    } else {
      
        rc = ble_gap_wl_set(bonded_addrs, num_bonded);
        if (rc != 0) {
            ESP_LOGE(TAG, "Błąd ustawienia WhiteList: %d", rc);
            set_ui_state(BLE_UI_ERROR);
            return;
        }
        adv_params.disc_mode = BLE_GAP_DISC_MODE_NON;
        adv_params.filter_policy = BLE_HCI_ADV_FILT_BOTH;
        rsp.name = (uint8_t *)name;
        rsp.name_len = strlen(name);
        rsp.name_is_complete = 1;
    }

    rc = ble_gap_adv_set_fields(&fields);
    if (rc == 0) rc = ble_gap_adv_rsp_set_fields(&rsp);
    if (rc == 0) {
        rc = ble_gap_adv_start(ble_addr_type, NULL, duration_ms,
                               &adv_params, ble_app_gap_event, NULL);
    }
    if (rc != 0) {
        ESP_LOGE(TAG, "Błąd uruchomienia rozgłaszania: %d", rc);
        set_ui_state(BLE_UI_ERROR);
        return;
    }
    set_ui_state(is_pairing_mode ? BLE_UI_PAIRING : BLE_UI_WAITING);
    ESP_LOGI(TAG, "BLE: %s (%d zapisanych bondów)",
             is_pairing_mode ? "PAROWANIE" : "WHITELIST", num_bonded);
}

static int ble_app_gap_event(struct ble_gap_event *event, void *arg)
{
    (void)arg;
    switch (event->type) {
    case BLE_GAP_EVENT_CONNECT: {
        sim_rx_clear();
        if (event->connect.status != 0) {
            request_advertise();
            break;
        }
        uint16_t handle = event->connect.conn_handle;
        atomic_store(&active_conn_handle, handle);
        is_phone_connected = true; // dotychczasowe znaczenie: fizyczny link
        atomic_store(&is_notify_enabled, false);
        closing_link = false;
        link_verified = false;
        link_repairing = false;
        link_was_bonded = false;

        if (reset_pending || reset_failed || reset_done || pairing_expired()) {
            if (pairing_expired()) close_pairing_mode();
            disconnect_current_link();
            break;
        }

        struct ble_gap_conn_desc desc;
        if (ble_gap_conn_find(handle, &desc) != 0) {
            disconnect_current_link();
            break;
        }
        link_was_bonded = peer_is_bonded(&desc.peer_id_addr);
        if (!is_pairing_mode && !link_was_bonded) {
            ESP_LOGW(TAG, "Odrzucono nieznany telefon poza parowaniem");
            disconnect_current_link();
            break;
        }
        int rc = ble_gap_security_initiate(handle);
        if (rc != 0 && rc != BLE_HS_EALREADY) {
            ESP_LOGE(TAG, "Błąd inicjalizacji szyfrowania: %d", rc);
            disconnect_current_link();
        }
        break;
    }
    case BLE_GAP_EVENT_SUBSCRIBE:
        if (event->subscribe.attr_handle == gatt_data_char_val_handle) {
            atomic_store(&is_notify_enabled, event->subscribe.cur_notify != 0);
        }
        break;

    case BLE_GAP_EVENT_ENC_CHANGE: {
        if (event->enc_change.conn_handle != atomic_load(&active_conn_handle) ||
            closing_link || reset_pending || reset_failed || reset_done) break;

        struct ble_gap_conn_desc desc;
        if (event->enc_change.status != 0 ||
            ble_gap_conn_find(event->enc_change.conn_handle, &desc) != 0 ||
            !desc.sec_state.encrypted || !desc.sec_state.bonded ||
            !peer_is_bonded(&desc.peer_id_addr) || pairing_expired()) {
            ESP_LOGW(TAG, "Brak prawidłowego szyfrowania lub zapisanego bondu");
            if (pairing_expired()) close_pairing_mode();
            disconnect_current_link();
            break;
        }
       
        if (is_pairing_mode && pairing_deadline_us != 0 &&
            link_was_bonded && !link_repairing) {
            ESP_LOGI(TAG, "Parowanie otwarte: odłączam znany telefon");
            disconnect_current_link();
            break;
        }
        link_verified = true;
        close_pairing_mode();
        set_ui_state(BLE_UI_CONNECTED);
        ESP_LOGI(TAG, "Telefon zweryfikowany; tryb parowania zamknięty");
        break;
    }

    case BLE_GAP_EVENT_REPEAT_PAIRING: {
      
        if (!is_pairing_mode || pairing_expired() || closing_link ||
            reset_pending || reset_failed || reset_done) {
            disconnect_current_link();
            return BLE_GAP_REPEAT_PAIRING_IGNORE;
        }
        struct ble_gap_conn_desc desc;
        if (ble_gap_conn_find(event->repeat_pairing.conn_handle, &desc) == 0 &&
            ble_store_util_delete_peer(&desc.peer_id_addr) == 0) {
            link_repairing = true;
            return BLE_GAP_REPEAT_PAIRING_RETRY;
        }
        disconnect_current_link();
        return BLE_GAP_REPEAT_PAIRING_IGNORE;
    }

    case BLE_GAP_EVENT_DISCONNECT:
        sim_rx_clear();
        is_phone_connected = false;
        atomic_store(&is_notify_enabled, false);
        atomic_store(&active_conn_handle, BLE_HS_CONN_HANDLE_NONE);
        link_verified = false;
        closing_link = false;
        link_was_bonded = false;
        link_repairing = false;
        ESP_LOGI(TAG, "Rozłączono telefon");
        if (reset_pending) {
            finish_reset();
        } else if (!reset_failed && !reset_done) {
            set_ui_state(BLE_UI_OFF);
            request_advertise();
        }
        break;

    case BLE_GAP_EVENT_ADV_COMPLETE:
      
        if (pairing_expired()) close_pairing_mode();
        if (!reset_pending && !reset_failed && !reset_done) request_advertise();
        break;

    default:
        break;
    }
    return 0;
}

// Ograniczenie tempa nadawania oraz ponawianie alokacji mbuf.
#define BLE_TX_DELAY_MS 20
#define BLE_TX_MAX_ATTEMPTS 10

static bool ble_tx_link_ready(uint16_t handle)
{
    return handle != BLE_HS_CONN_HANDLE_NONE &&
           handle == atomic_load(&active_conn_handle) &&
           ble_get_ui_state() == BLE_UI_CONNECTED &&
           atomic_load(&is_notify_enabled);
}

static void ble_data_tx_task(void *pvParameters)
{
    (void)pvParameters;
    global_data_t sensor_data;
    TickType_t delay = pdMS_TO_TICKS(BLE_TX_DELAY_MS);
    if (delay == 0) delay = 1;

    while (1) {
        if (xQueueReceive(data_queue, &sensor_data, portMAX_DELAY) != pdTRUE) {
            continue;
        }

        uint16_t handle = atomic_load(&active_conn_handle);
        if (!ble_tx_link_ready(handle)) continue;

        int rc = BLE_HS_ENOMEM;
        for (int attempt = 0; attempt < BLE_TX_MAX_ATTEMPTS; attempt++) {
            if (!ble_tx_link_ready(handle)) break;

            struct os_mbuf *om =
                ble_hs_mbuf_from_flat(&sensor_data, sizeof(sensor_data));

            if (om != NULL) {
                // NimBLE przejmuje mbuf niezaleznie od wyniku.
                // Kolejna proba musi utworzyc nowy bufor.
                rc = ble_gatts_notify_custom(handle, gatt_data_char_val_handle, om);
                if (rc == 0) break;

                if (rc != BLE_HS_ENOMEM &&
                    rc != BLE_HS_EBUSY &&
                    rc != BLE_HS_EAGAIN) {
                    break;
                }
            } else {
                rc = BLE_HS_ENOMEM;
            }

            vTaskDelay(delay);
        }

        if (rc != 0 && ble_tx_link_ready(handle)) {
            ESP_LOGW(TAG, "BLE TX: utracono pakiet typu %u, rc=%d",
                     (unsigned)sensor_data.packet_type, rc);
        }

        // Daj stosowi BLE czas na zwolnienie buforow.
        vTaskDelay(delay);
    }
}

// Parsowanie komend i obsluga odtwarzania dzwonka
static bool process_ble_command(const char *cmd)
{
    float f_val;
    int i_val;

    if (sscanf(cmd, "CMD:WAKE_THS:%f", &f_val) == 1) {
        ESP_LOGI(TAG, "[BLE] WAKE_THS: %.3f -> %.3f", config_wake_ths_g, f_val);
        config_wake_ths_g = f_val;
        return true;
    }
    if (sscanf(cmd, "CMD:HIT_THS:%f", &f_val) == 1) {
        ESP_LOGI(TAG, "[BLE] HIT_THS: %.3f -> %.3f", crash_threshold_g, f_val);
        crash_threshold_g = f_val;
        return true;
    }
    if (sscanf(cmd, "CMD:IDLE_TIME:%d", &i_val) == 1) {
        ESP_LOGI(TAG, "[BLE] IDLE_TIME: %d -> %d", config_idle_time_s, i_val);
        config_idle_time_s = i_val;
        return true;
    }
    if (sscanf(cmd, "CMD:SLEEP_THS:%f", &f_val) == 1) {
        ESP_LOGI(TAG, "[BLE] SLEEP_THS: %.3f -> %.3f", config_sleep_ths_g, f_val);
        config_sleep_ths_g = f_val;
        return true;
    }
    if (strcmp(cmd, "CMD:PLAY") == 0 || strcmp(cmd, "CMD:PLAY_SOUND") == 0) {
        ESP_LOGI(TAG, "[BLE] Komenda PLAY");
        play_raw("/spiffs/ring.raw");
        return false; 
    }
    if (strcmp(cmd, "CMD:STOP") == 0 || strcmp(cmd, "CMD:STOP_SOUND") == 0) {
        ESP_LOGI(TAG, "[BLE] Komenda STOP");
        stop_raw();
        return false;
    }

    ESP_LOGE(TAG, "[BLE] NIEZNANA KOMENDA: '%s'", cmd);
    return false;
}

// Każdy fragment ma najwyżej 20 bajtów, nawet dla domyślnego MTU 23.
// Tylko APPLY zatwierdza pełny profil; sukces GATT oznacza nvs_commit OK.
static int handle_sim_write(const char *cmd)
{
    if (strcmp(cmd, "SIM:BEGIN") == 0) {
        sim_rx_clear();
        sim_rx_active = true;
        return 0;
    }
    if (strcmp(cmd, "SIM:CANCEL") == 0) { sim_rx_clear(); return 0; }
    if (strcmp(cmd, "SIM:RESET") == 0) {
        sim_rx_clear();
        return gsm_reset_sim_config() ? 0 : BLE_ATT_ERR_UNLIKELY;
    }
    if (strncmp(cmd, "SIM+", 4) == 0) {
        size_t n = strlen(cmd + 4);
        if (!sim_rx_active || !n || n > 16 || sim_rx_len + n > GSM_SIM_PAYLOAD_MAX) {
            sim_rx_clear();
            return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
        }
        memcpy(sim_rx + sim_rx_len, cmd + 4, n + 1);
        sim_rx_len += n;
        return 0;
    }
    if (strcmp(cmd, "SIM:APPLY") == 0) {
        bool ok = sim_rx_active && gsm_save_sim_payload(sim_rx);
        sim_rx_clear();
        return ok ? 0 : BLE_ATT_ERR_UNLIKELY;
    }
    sim_rx_clear();
    return BLE_ATT_ERR_REQ_NOT_SUPPORTED;
}

static int handle_config_write(struct ble_gatt_access_ctxt *ctxt)
{
    char rx_buffer[128];
    uint16_t len = OS_MBUF_PKTLEN(ctxt->om);

    if (len >= sizeof(rx_buffer)) {
        sim_rx_clear();
        return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    }

    int rc = ble_hs_mbuf_to_flat(ctxt->om, rx_buffer, len, NULL);
    if (rc != 0) {
        ESP_LOGE(TAG, "[BLE] Błąd ble_hs_mbuf_to_flat: %d", rc);
        return BLE_ATT_ERR_UNLIKELY;
    }

    rx_buffer[len] = '\0';
    if (len >= 4 && (!memcmp(rx_buffer, "SIM:", 4) || !memcmp(rx_buffer, "SIM+", 4))) {
        // Nie obcinaj ani nie loguj danych uwierzytelniających.
        for (int i = 0; i < len; ++i) {
            unsigned char c = (unsigned char)rx_buffer[i];
            if (c < 32 || c > 126) { sim_rx_clear(); return BLE_ATT_ERR_UNLIKELY; }
        }
        int result = handle_sim_write(rx_buffer);
        memset(rx_buffer, 0, sizeof(rx_buffer));
        return result;
    }
    for (int i = 0; i < len; i++) {
        if (rx_buffer[i] == '\r' || rx_buffer[i] == '\n') {
            rx_buffer[i] = '\0';
            break;
        }
    }

    ESP_LOGI(TAG, "[BLE] ODEBRANY TEKST: '%s'", rx_buffer);

    // Obsluga blokady usypiania
    if (strcmp(rx_buffer, "CMD:AWAKE:1") == 0) {

        set_keep_awake(true);
        ESP_LOGI(TAG, "[BLE] AWAKE ON");
        return 0;
    }

    if (strcmp(rx_buffer, "CMD:AWAKE:0") == 0) {

        set_keep_awake(false);
        ESP_LOGI(TAG, "[BLE] AWAKE OFF");
        return 0;
    }

    if (strncmp(rx_buffer, "CMD:AWAKE:", 10) == 0) {
        return BLE_ATT_ERR_UNLIKELY;
    }


    bool should_save = process_ble_command(rx_buffer);
    if (should_save) {
        ESP_LOGI(TAG, "[BLE] Zapis konfiguracji do NVS...");
        save_config_to_nvs();
    }

    return 0;
}

static int handle_config_read(struct ble_gatt_access_ctxt *ctxt)
{
    char tx_buffer[384];
    int n = snprintf(tx_buffer, sizeof(tx_buffer),
         "CFG:%.2f:%.3f:%d:%.1f:%d",
         config_wake_ths_g, config_sleep_ths_g, config_idle_time_s,
         crash_threshold_g, get_keep_awake() ? 1 : 0);
    if (n < 0 || n >= (int)sizeof(tx_buffer)) return BLE_ATT_ERR_UNLIKELY;
    gsm_config_t cfg;
    bool has_password;
    char operator_name[33];
    if (gsm_get_sim_public(&cfg, &has_password, operator_name, sizeof(operator_name))) {
        int extra = snprintf(tx_buffer + n, sizeof(tx_buffer) - (size_t)n,
            ":SIM1:%s:%s:%u:%u:%u:%s:%u:%s:END",
            cfg.apn, cfg.username, (unsigned)cfg.network, (unsigned)cfg.auth,
            has_password ? 1u : 0u, gsm_get_sim_status(), gsm_is_mqtt_connected() ? 1u : 0u, operator_name);
        if (extra < 0 || extra >= (int)(sizeof(tx_buffer) - (size_t)n)) return BLE_ATT_ERR_UNLIKELY;
    }
    // Dotychczasowe pola CFG i ich indeksy są niezmienione.
    int rc = os_mbuf_append(ctxt->om, tx_buffer, strlen(tx_buffer));
    return rc == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

static int gatt_svr_chr_access(uint16_t conn_handle, uint16_t attr_handle,
                               struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    if (conn_handle != atomic_load(&active_conn_handle) ||
        !link_verified || closing_link || reset_pending || reset_failed || reset_done) {
        return BLE_ATT_ERR_INSUFFICIENT_AUTHEN;
    }
    switch (ctxt->op) {
        case BLE_GATT_ACCESS_OP_READ_CHR:
            return handle_config_read(ctxt);

        case BLE_GATT_ACCESS_OP_WRITE_CHR:
            if (attr_handle != gatt_char_val_handle) {
                ESP_LOGE(TAG, "[BLE] Odrzucono WRITE (nieprawidłowy attr_handle: %d)", attr_handle);
                return BLE_ATT_ERR_WRITE_NOT_PERMITTED;
            }
            return handle_config_write(ctxt);

        default:
            ESP_LOGW(TAG, "[BLE] Nieobsługiwana operacja GATT: %d", ctxt->op);
            return BLE_ATT_ERR_REQ_NOT_SUPPORTED;
    }
}

static bool arm_pairing_timer(void)
{
    int64_t left_us = pairing_deadline_us - esp_timer_get_time();
    uint32_t left_ms = left_us > 0 ? (uint32_t)((left_us + 999) / 1000) : 1;
    ble_npl_time_t ticks = ble_npl_time_ms_to_ticks32(left_ms);
    if (ticks == 0) ticks = 1;
    return ble_npl_callout_reset(&pairing_timer, ticks) == BLE_NPL_OK;
}

static void pairing_timer_cb(struct ble_npl_event *ev)
{
    (void)ev;
    if (!is_pairing_mode || pairing_deadline_us == 0 || reset_pending ||
        reset_failed || reset_done) return;
    if (!pairing_expired() && arm_pairing_timer()) return;

    ESP_LOGI(TAG, "Okno parowania zakończone");
    close_pairing_mode();
    if (!stop_advertising()) return;
    if (atomic_load(&active_conn_handle) != BLE_HS_CONN_HANDLE_NONE) {
        if (!link_verified) {
            set_ui_state(BLE_UI_OFF);
            disconnect_current_link();
        }
    } else {
        set_ui_state(BLE_UI_OFF);
        request_advertise();
    }
}

static void pairing_event_cb(struct ble_npl_event *ev)
{
    (void)ev;
    if (!atomic_load(&ble_ready) || reset_pending || reset_failed || reset_done) return;
    is_pairing_mode = true;
    pairing_deadline_us = esp_timer_get_time() + (int64_t)PAIRING_WINDOW_MS * 1000;
    if (!arm_pairing_timer()) {
        ESP_LOGE(TAG, "Nie udało się uruchomić timera parowania");
        close_pairing_mode();
        if (stop_advertising()) request_advertise();
        return;
    }
    if (!stop_advertising()) return;
    set_ui_state(BLE_UI_OFF);
    if (atomic_load(&active_conn_handle) != BLE_HS_CONN_HANDLE_NONE) {
        // Tylko jedno aktywne połączenie: zwolnij miejsce dla nowego telefonu.
        disconnect_current_link();
    } else {
        request_advertise();
    }
}

void ble_enable_pairing_mode(void)
{
    if (!atomic_load(&ble_ready)) {
        ESP_LOGW(TAG, "BLE niegotowy; ponów krótkie naciśnięcie");
        return;
    }
    ble_npl_eventq_put(nimble_port_get_dflt_eventq(), &pairing_event);
}

static void finish_reset(void)
{
  
    if (!reset_pending || ble_gap_adv_active() ||
        atomic_load(&active_conn_handle) != BLE_HS_CONN_HANDLE_NONE) return;

    int rc = ble_store_clear();
    if (rc == 0) {
        ble_addr_t peers[MAX_BONDED_PEERS];
        int count;
        rc = get_bonded_peers(peers, &count);
        if (rc == 0 && count != 0) rc = BLE_HS_EUNKNOWN;
    }
    reset_pending = false;
    if (rc != 0) {
        ESP_LOGE(TAG, "Nie udało się wyczyścić magazynu BLE: %d", rc);
        reset_failed = true;
        set_ui_state(BLE_UI_ERROR);
        return;
    }
   
    reset_done = true;
    ESP_LOGI(TAG, "Magazyn parowań BLE wyczyszczony");
    set_ui_state(BLE_UI_RESET_OK);
}

static void reset_event_cb(struct ble_npl_event *ev)
{
    (void)ev;
    if (!atomic_load(&ble_ready) || reset_pending || reset_done) return;
    reset_failed = false;
    reset_pending = true;
    set_ui_state(BLE_UI_RESETTING);
    close_pairing_mode();
    if (!stop_advertising() || !disconnect_current_link()) {
        reset_pending = false;
        reset_failed = true;
        set_ui_state(BLE_UI_ERROR);
        return;
    }
   
    finish_reset();
}

void ble_reset_pairing(void)
{
    if (!atomic_load(&ble_ready)) {
        ESP_LOGW(TAG, "BLE niegotowy; ponów długie naciśnięcie");
        return;
    }
    ble_npl_eventq_put(nimble_port_get_dflt_eventq(), &reset_event);
}

static void ble_app_on_reset(int reason)
{
    atomic_store(&ble_ready, false);
    close_pairing_mode();
    is_phone_connected = false;
    atomic_store(&is_notify_enabled, false);
    atomic_store(&active_conn_handle, BLE_HS_CONN_HANDLE_NONE);
    link_verified = false;
    closing_link = false;
    link_was_bonded = false;
    link_repairing = false;
    if (reset_pending) {
        reset_pending = false;
        reset_failed = true;
    }
    if (!reset_done) set_ui_state(BLE_UI_ERROR);
    ESP_LOGE(TAG, "Reset stosu BLE, powód: %d", reason);
}
