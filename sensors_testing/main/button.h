#ifndef BUTTON_H
#define BUTTON_H

#include <stdbool.h>
#include "driver/gpio.h"

#define BUTTON_PIN   GPIO_NUM_19
#define LED_BT_PIN   GPIO_NUM_17
#define LED_PAIR_PIN GPIO_NUM_18

#define LED_ON  0
#define LED_OFF 1

void button_init(void);
void button_task(void *pvParameters);

void button_leds_set_sleep(bool sleeping);
// Wstrzymuje gesty BLE podczas usypiania i wybudzania.
void button_set_wake_pending(bool pending);

#endif
