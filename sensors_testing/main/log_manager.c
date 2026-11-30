#include "log_manager.h"
#include "esp_log.h"
#include <stdio.h>
#include <stdarg.h>
#include <errno.h>
#include <string.h>
#include <sys/stat.h>


#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

static FILE *log_file = NULL;
static SemaphoreHandle_t log_mutex = NULL;

static vprintf_like_t original_vprintf;

static int log_to_file(const char *fmt, va_list args)
{
    va_list args_copy;
    va_copy(args_copy, args);

    // Standardowe wyswietlanie logow w terminalu
    int result = original_vprintf(fmt, args);

    // Dodatkowy zapis do pliku
    if (log_file != NULL && log_mutex != NULL) {

        xSemaphoreTake(log_mutex, portMAX_DELAY);

        vfprintf(log_file, fmt, args_copy);
        fflush(log_file);

        xSemaphoreGive(log_mutex);
    }

    va_end(args_copy);

    return result;
}

void log_manager_init(void)
{
    log_mutex = xSemaphoreCreateMutex();

    if (log_mutex == NULL) {
        printf("LOGGER: Blad tworzenia mutexa\n");
        return;
    }

    log_file = fopen("/spiffs/log.txt", "a"); //a - dokle3janie logow

    if (log_file == NULL) {
        printf("LOGGER: Blad fopen: %s\n", strerror(errno));
        return;
    }

    int written = fprintf(log_file,
                          "\n===== START SYSTEMU =====\n");

    if (written < 0) {
        printf("LOGGER: Blad zapisu\n");
    }

    if (fflush(log_file) != 0) {
        printf("LOGGER: Blad fflush: %s\n", strerror(errno));
    }

    struct stat st;

    if (stat("/spiffs/log.txt", &st) == 0) {
        printf("LOGGER: Plik istnieje, rozmiar: %ld B\n",
               (long)st.st_size);
    } else {
        printf("LOGGER: Plik nie istnieje\n");
    }

    original_vprintf = esp_log_set_vprintf(log_to_file);

    ESP_LOGI("LOGGER", "Zapisywanie logow aktywne");
}