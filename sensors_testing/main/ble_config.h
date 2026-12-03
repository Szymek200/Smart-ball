#ifndef BLE_CONFIG_H
#define BLE_CONFIG_H

#include <stdbool.h>
#include "audio_player.h"

extern bool is_phone_connected;

typedef enum {
    BLE_UI_OFF = 0,
    BLE_UI_WAITING,
    BLE_UI_PAIRING,
    BLE_UI_CONNECTED,      // szyfrowanie + zapisany bond
    BLE_UI_RESETTING,
    BLE_UI_RESET_OK,       // klucze skasowane; button_task wykona restart
    BLE_UI_ERROR
} ble_ui_state_t;

void ble_config_init(void);
void ble_enable_pairing_mode(void);
void ble_reset_pairing(void);
ble_ui_state_t ble_get_ui_state(void);

#endif // BLE_CONFIG_H
