#ifndef GSM_H
#define GSM_H

#include "esp_modem_api.h"
#include "esp_log.h"
#include "driver/gpio.h"
#include "esp_event.h"       
#include "esp_netif_ppp.h"   
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"  
#include "measure.h"         
#include <stdbool.h>
#include <stdint.h>
#include <stddef.h>

/*
#define MODEM_UART_TX_PIN      17  // ESP32-S3 bezpieczny cyfrowy TX
#define MODEM_UART_RX_PIN      18  // ESP32-S3 bezpieczny cyfrowy RX
#define MODEM_UART_RTS_PIN     19  // Wybierz wolne GPIO na płytce dla RTS (np. 19)
#define MODEM_PWRKEY_PIN       5   // Sterowanie włączeniem (P/R)
#define MODEM_PEN_PIN          4   // Zasilanie główne modułu (PEN)
*/

//dla dev board

//#define MODEM_UART_TX_PIN      11//4  // Pin RX w modemie- czerowny
//#define MODEM_UART_RX_PIN      10  // Pin TX w modemie - bialy

//#define MODEM_UART_RTS_PIN     19  // niepodlaczone
//#define MODEM_PWRKEY_PIN       9   // Sterowanie włączeniem (P/R)
//#define MODEM_PEN_PIN          12   // niepodlaczone

//moja plytka

#define MODEM_UART_TX_PIN      11//4  // Pin RX w modemie- czerowny
#define MODEM_UART_RX_PIN      12

#define GSM_POWER_PIN GPIO_NUM_3

extern QueueHandle_t gps_queue; 

void startGSM(void);
void lte_sender_task(void *pvParameters);
// Profil APN zapisany w NVS. PIN jest jednorazowy i nie trafia do NVS.
#define GSM_APN_MAX 100
#define GSM_USER_MAX 64
#define GSM_PASS_MAX 64
#define GSM_PIN_MAX 8
#define GSM_SIM_PAYLOAD_MAX 256

typedef struct {
    char apn[GSM_APN_MAX + 1];
    char username[GSM_USER_MAX + 1];
    char password[GSM_PASS_MAX + 1];
    uint8_t network; // 0=LTE-M/NB, 1=LTE-M, 2=NB, 3=2G, 4=AUTO
    uint8_t auth;    // 0=none, 1=PAP, 2=CHAP, 3=PAP/CHAP
} gsm_config_t;

// Dane publiczne do BLE: hasło nie jest odsyłane.
bool gsm_get_sim_public(gsm_config_t *out, bool *has_password, char *operator_name, size_t operator_size);
bool gsm_save_sim_payload(char *payload);
bool gsm_reset_sim_config(void);
const char *gsm_get_sim_status(void);
bool gsm_is_mqtt_connected(void);

void gsm_init(void);
bool gsm_suspend(void);
void gsm_resume(void);

void sim7070_full_test(void);
void gsm_uart_init(void);

#endif // GSM_H