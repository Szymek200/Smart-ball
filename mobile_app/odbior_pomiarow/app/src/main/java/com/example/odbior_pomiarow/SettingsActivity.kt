package com.example.odbior_pomiarow

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import android.widget.TextView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import android.content.SharedPreferences

class SettingsActivity : AppCompatActivity() {

    // Pola tekstowe w ciele klasy – odczytywane i uzupełniane asynchronicznie po odebraniu danych z BLE
    private lateinit var etWakeupThs: EditText
    private lateinit var etHitThs: EditText
    private lateinit var etIdleTime: EditText
    private lateinit var etSleepThs: EditText

    // Pola metryk aplikacji
    private lateinit var etBallMass: EditText
    private lateinit var etAirThreshold: EditText
    private lateinit var etMinSpin: EditText

    private lateinit var etSimApn: EditText
    private lateinit var etSimUsername: EditText
    private lateinit var etSimPassword: EditText
    private lateinit var etSimPin: EditText
    private lateinit var cbSimPassword: CheckBox
    private lateinit var spSimNetwork: Spinner
    private lateinit var spSimAuth: Spinner
    private lateinit var tvSimStatus: TextView
    private lateinit var tvSimPasswordState: TextView
    private lateinit var btnSaveSim: Button
    private lateinit var btnResetSim: Button
    private lateinit var btnReadSim: Button
    private var settingsListener: ((String) -> Unit)? = null
    private var simLoaded = false
    private var simBusy = false
    private var simPolling = false
    private var simPollCount = 0
    private val simHandler = Handler(Looper.getMainLooper())
    private val simPoll = Runnable { readSim(false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        // 1. Wczytanie zapisanych wcześniej preferencji aplikacji
        MetricsCalculator.loadPreferences(this)

        // 2. NAJPIERW znajdujemy widoki (findViewById) - inaczej aplikacja się zawiesi!
        etWakeupThs = findViewById(R.id.etWakeupThreshold)
        etHitThs = findViewById(R.id.etHitThreshold)
        etIdleTime = findViewById(R.id.etIdleTime)
        etSleepThs = findViewById(R.id.etSleepThreshold)

        etBallMass = findViewById(R.id.etBallMass)
        etAirThreshold = findViewById(R.id.etAirThreshold)
        etMinSpin = findViewById(R.id.etMinSpin)

        // 3. TWORZYMY ZMIENNĄ sharedPrefs (tylko raz na całą funkcję onCreate)
        val sharedPrefs = PreferenceManager.getDefaultSharedPreferences(this)

        // 4. Ustawiamy zapisane wartości w polach
        etWakeupThs.setText(sharedPrefs.getString("ESP_WAKE_THS", "2.0"))
        etHitThs.setText(sharedPrefs.getString("ESP_HIT_THS", "10.0"))
        etIdleTime.setText(sharedPrefs.getString("ESP_IDLE_TIME", "300"))
        etSleepThs.setText(sharedPrefs.getString("ESP_SLEEP_THS", "1.5"))

        etBallMass.setText(MetricsCalculator.ballMassKg.toString())
        etAirThreshold.setText(MetricsCalculator.airThresholdMg.toString())
        etMinSpin.setText(MetricsCalculator.minSpinThresholdDps.toString())

        // 5. Przyciski - jako zmienne lokalne
        val btnSetWakeup = findViewById<Button>(R.id.btnSetWakeup)
        val btnSetHit = findViewById<Button>(R.id.btnSetHit)
        val btnSetIdle = findViewById<Button>(R.id.btnSetIdle)
        val btnSetSleepThs = findViewById<Button>(R.id.btnSetSleepThs)

        val btnSetBallMass = findViewById<Button>(R.id.btnSetBallMass)
        val btnSetAirThreshold = findViewById<Button>(R.id.btnSetAirThreshold)
        val btnSetMinSpin = findViewById<Button>(R.id.btnSetMinSpin)
        val btnBack = findViewById<Button>(R.id.btnBackFromSettings)

        // 6. Podpięcie nasłuchiwania na dane odczytane przez BLE
        settingsListener = { response ->
            runOnUiThread {
                if (response.startsWith("CFG:")) {
                    // Format ramki: "CFG:wakeup:sleep:idle:hit"
                    val tokens = response.trim().split(":")
                    if (tokens.size >= 5) {
                        etWakeupThs.setText(tokens[1])
                        etSleepThs.setText(tokens[2])
                        etIdleTime.setText(tokens[3])
                        etHitThs.setText(tokens[4])

                        // Automatyczna synchronizacja progu uderzenia z MetricsCalculator
                        tokens[4].toFloatOrNull()?.let { hitG ->
                            MetricsCalculator.updateHitThresholdFromBle(hitG)
                        }

                        Toast.makeText(applicationContext, "Pobrano konfigurację przez BLE!", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        BleManager.onDataReceivedListener = settingsListener

        findViewById<Button>(R.id.btnClearCache).setOnClickListener {
            android.app.AlertDialog.Builder(this)
                .setTitle("Wyczyść historię spoza treningów")
                .setMessage("Usunąć zderzenia, loty i bieżące bufory spoza treningów? Zapisane treningi nie zostaną zmienione. Wykres bieżący zostanie zresetowany.")
                .setNegativeButton("Anuluj", null)
                .setPositiveButton("Usuń") { _, _ ->
                    BleManager.clearNonSessionHistory { removed ->
                        if (!isDestroyed && !isFinishing) {
                            Toast.makeText(this, if (removed == null)
                                "Najpierw zakończ trening" else "Usunięto zdarzenia: $removed",
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .show()
        }

        // Pobierz aktualną konfigurację sprzętową po wejściu w widok
        fetchCurrentSettings()
        setupSimSettings()

        // 7. Obsługa parametrów BLE (wysyłanych do urządzenia ORAZ zapisywanych lokalnie z przedrostkiem ESP_)

        btnSetWakeup.setOnClickListener {
            val valueStr = etWakeupThs.text.toString().replace(",", ".")
            if (valueStr.toFloatOrNull() != null) {
                sendCommand("CMD:WAKE_THS:$valueStr")
                // Zapis lokalny z przedrostkiem dla BleManager
                sharedPrefs.edit().putString("ESP_WAKE_THS", valueStr).apply()
                Toast.makeText(this, "Zapisano próg wybudzania", Toast.LENGTH_SHORT).show()
            }
        }

        btnSetHit.setOnClickListener {
            val valueStr = etHitThs.text.toString().replace(",", ".")
            if (valueStr.toFloatOrNull() != null) {
                MetricsCalculator.updateHitThresholdFromBle(valueStr.toFloat())
                sendCommand("CMD:HIT_THS:$valueStr")
                // Zapis lokalny z przedrostkiem dla BleManager
                sharedPrefs.edit().putString("ESP_HIT_THS", valueStr).apply()
                Toast.makeText(this, "Zapisano próg zderzenia", Toast.LENGTH_SHORT).show()
            }
        }

        btnSetIdle.setOnClickListener {
            val valueStr = etIdleTime.text.toString()
            if (valueStr.toIntOrNull() != null) {
                sendCommand("CMD:IDLE_TIME:$valueStr")
                // Zapis lokalny z przedrostkiem dla BleManager
                sharedPrefs.edit().putString("ESP_IDLE_TIME", valueStr).apply()
                Toast.makeText(this, "Zapisano czas bezczynności", Toast.LENGTH_SHORT).show()
            }
        }

        btnSetSleepThs.setOnClickListener {
            val valueStr = etSleepThs.text.toString().replace(",", ".")
            if (valueStr.toFloatOrNull() != null) {
                sendCommand("CMD:SLEEP_THS:$valueStr")
                // Zapis lokalny z przedrostkiem dla BleManager
                sharedPrefs.edit().putString("ESP_SLEEP_THS", valueStr).apply()
                Toast.makeText(this, "Zapisano próg uśpienia", Toast.LENGTH_SHORT).show()
            }
        }

        // 8. Obsługa parametrów aplikacji (zapisywanych lokalnie w telefonie)
        btnSetBallMass.setOnClickListener {
            val mass = etBallMass.text.toString().replace(",", ".").toFloatOrNull()
            if (mass != null) {
                MetricsCalculator.savePreferences(
                    this,
                    mass,
                    MetricsCalculator.airThresholdMg,
                    MetricsCalculator.minSpinThresholdDps
                )
                Toast.makeText(this, "Zapisano masę piłki", Toast.LENGTH_SHORT).show()
            }
        }

        btnSetAirThreshold.setOnClickListener {
            val air = etAirThreshold.text.toString().replace(",", ".").toFloatOrNull()
            if (air != null) {
                MetricsCalculator.savePreferences(
                    this,
                    MetricsCalculator.ballMassKg,
                    air,
                    MetricsCalculator.minSpinThresholdDps
                )
                Toast.makeText(this, "Zapisano próg lotu", Toast.LENGTH_SHORT).show()
            }
        }

        btnSetMinSpin.setOnClickListener {
            val spin = etMinSpin.text.toString().replace(",", ".").toFloatOrNull()
            if (spin != null) {
                MetricsCalculator.savePreferences(
                    this,
                    MetricsCalculator.ballMassKg,
                    MetricsCalculator.airThresholdMg,
                    spin
                )
                Toast.makeText(this, "Zapisano próg rotacji", Toast.LENGTH_SHORT).show()
            }
        }

        btnBack.setOnClickListener { finish() }
    }

    private fun setupSimSettings() {
        etSimApn = findViewById(R.id.etSimApn)
        etSimUsername = findViewById(R.id.etSimUsername)
        etSimPassword = findViewById(R.id.etSimPassword)
        etSimPin = findViewById(R.id.etSimPin)
        cbSimPassword = findViewById(R.id.cbSimPassword)
        spSimNetwork = findViewById(R.id.spSimNetwork)
        spSimAuth = findViewById(R.id.spSimAuth)
        tvSimStatus = findViewById(R.id.tvSimStatus)
        tvSimPasswordState = findViewById(R.id.tvSimPasswordState)
        btnSaveSim = findViewById(R.id.btnSaveSim)
        btnResetSim = findViewById(R.id.btnResetSim)
        btnReadSim = findViewById(R.id.btnReadSim)

        fun adapter(items: List<String>) = ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spSimNetwork.adapter = adapter(listOf("LTE-M + NB-IoT", "Tylko LTE-M", "Tylko NB-IoT", "Tylko GSM / 2G", "Automatyczny (GSM / LTE)"))
        spSimAuth.adapter = adapter(listOf("Brak", "PAP", "CHAP", "PAP lub CHAP"))
        cbSimPassword.setOnCheckedChangeListener { _, checked ->
            etSimPassword.isEnabled = checked && !simBusy && simLoaded
            if (!checked) etSimPassword.text.clear()
        }
        btnReadSim.setOnClickListener { readSim(true) }
        btnSaveSim.setOnClickListener { saveSim() }
        btnResetSim.setOnClickListener {
            android.app.AlertDialog.Builder(this)
                .setTitle("Przywrócić Orange IoT?")
                .setMessage("Zapisze APN iot, użytkownika iot, PAP i LTE-M/NB-IoT. Hasło zostanie wyczyszczone. GSM uruchomi się ponownie, jeśli jest aktywne.")
                .setNegativeButton("Anuluj", null)
                .setPositiveButton("Przywróć") { _, _ ->
                    if (!simLoaded || simBusy) return@setPositiveButton
                    beginSimSave { done -> BleManager.resetSimConfiguration(done) }
                }.show()
        }
        updateSimControls()
        readSim(true)
    }

    private fun updateSimControls() {
        val edit = simLoaded && !simBusy
        btnReadSim.isEnabled = !simBusy
        btnSaveSim.isEnabled = edit
        btnResetSim.isEnabled = edit
        etSimApn.isEnabled = edit
        etSimUsername.isEnabled = edit
        etSimPin.isEnabled = edit
        spSimNetwork.isEnabled = edit
        spSimAuth.isEnabled = edit
        cbSimPassword.isEnabled = edit
        etSimPassword.isEnabled = edit && cbSimPassword.isChecked
    }

    private fun showSimStatus(config: BleManager.SimConfig) {
        val state = when (config.status) {
            "OFF" -> "GSM wyłączone (uśpienie)"
            "PENDING" -> "Profil zapisany – oczekuje na uruchomienie GSM"
            "STARTING" -> "Uruchamianie modemu"
            "AT_ERROR" -> "Błąd komunikacji z modemem"
            "PIN_REQUIRED" -> "Karta wymaga PIN-u – wpisz aktualny kod i zapisz"
            "PIN_FAILED" -> "PIN odrzucony lub brak potwierdzenia. Sprawdź kod; nie ponawiaj w ciemno."
            "PUK_REQUIRED" -> "Karta wymaga PUK – odblokuj ją poza piłką"
            "SIM_NOT_READY" -> "Karta SIM niedostępna lub niegotowa"
            "CONFIGURING" -> "Konfigurowanie modemu"
            "CONFIG_ERROR" -> "Błąd konfiguracji komend AT"
            "REGISTERING" -> "Rejestracja w sieci"
            "NETWORK_ERROR" -> "Brak rejestracji – sprawdź APN, tryb sieci i zasięg"
            "PPP" -> "Zestawianie PPP"
            "PPP_ERROR" -> "Nie udało się zestawić PPP / uzyskać IP"
            "PPP_AUTH_ERROR" -> "Błąd lub brak obsługi uwierzytelniania PPP w ESP-IDF"
            "MQTT_WAIT" -> "PPP uzyskało IP przy starcie; oczekiwanie na MQTT"
            "MQTT_ERROR" -> "Błąd uruchomienia MQTT"
            else -> "Nieznany stan GSM"
        }
        val connection = if (config.mqttConnected && config.status == "MQTT_WAIT") "GSM / MQTT: połączono" else "$state\nMQTT: ${if (config.mqttConnected) "poprzednia sesja" else "rozłączono"}"
        tvSimStatus.text = "$connection\nOperator (ostatni odczyt): ${config.operatorName}"
        tvSimPasswordState.text = if (config.hasPassword) "Hasło APN: zapisane w ESP32 (ukryte)" else "Hasło APN: brak"
    }

    private fun readSim(fillFields: Boolean) {
        if (isDestroyed || isFinishing || simBusy || simPolling) return
        simHandler.removeCallbacks(simPoll)
        simPolling = true
        BleManager.readSimConfiguration { config ->
            simPolling = false
            if (isDestroyed || isFinishing) return@readSimConfiguration
            if (config == null) {
                simLoaded = false
                tvSimStatus.text = "Brak odczytu SIM. Połącz BLE i odśwież; wymagane nowe firmware."
                updateSimControls()
                return@readSimConfiguration
            }
            if (fillFields || !simLoaded) {
                etSimApn.setText(config.apn)
                etSimUsername.setText(config.username)
                spSimNetwork.setSelection(config.network)
                spSimAuth.setSelection(config.auth)
                cbSimPassword.isChecked = false
                etSimPassword.text.clear()
                etSimPin.text.clear()
            }
            simLoaded = true
            showSimStatus(config)
            updateSimControls()
            // Po zapisie odświeżamy tylko status, bez nadpisywania edytowanych pól.
            if (simPollCount > 0) {
                simPollCount--
                simHandler.postDelayed(simPoll, 4000L)
            }
        }
    }

    private fun saveSim() {
        if (!simLoaded || simBusy) return
        val apn = etSimApn.text.toString().trim()
        val username = etSimUsername.text.toString()
        val replace = cbSimPassword.isChecked
        val password = if (replace) etSimPassword.text.toString() else ""
        val pin = etSimPin.text.toString()
        if (!BleManager.validSimApn(apn)) { etSimApn.error = "Wpisz poprawny APN (1–100 znaków)"; return }
        if (!BleManager.validSimCredential(username)) { etSimUsername.error = "Nieobsługiwane znaki lub długość >64"; return }
        if (!BleManager.validSimCredential(password)) { etSimPassword.error = "Nieobsługiwane znaki lub długość >64"; return }
        if (!BleManager.validSimPin(pin)) { etSimPin.error = "PIN: 4–8 cyfr lub puste pole"; return }
        val network = spSimNetwork.selectedItemPosition
        val auth = spSimAuth.selectedItemPosition
        if (pin.isNotEmpty()) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Jednorazowy PIN")
                .setMessage("Kod zostanie użyty najwyżej raz przy uruchomieniu modemu, tylko gdy karta wymaga PIN-u. Sprawdź poprawność kodu, aby nie zablokować SIM.")
                .setNegativeButton("Anuluj", null)
                .setPositiveButton("Zapisz") { _, _ ->
                    if (!simBusy) beginSimSave { done -> BleManager.saveSimConfiguration(apn, username, password, pin, network, auth, replace, done) }
                }.show()
        } else beginSimSave { done -> BleManager.saveSimConfiguration(apn, username, password, pin, network, auth, replace, done) }
    }

    private fun beginSimSave(send: ((Boolean) -> Unit) -> Unit) {
        if (simBusy || simPolling) {
            Toast.makeText(this, "Trwa odczyt – spróbuj ponownie", Toast.LENGTH_SHORT).show()
            return
        }
        simHandler.removeCallbacks(simPoll)
        simPollCount = 0
        simBusy = true
        tvSimStatus.text = "Zapisywanie profilu w ESP32…"
        updateSimControls()
        send { ok ->
            simBusy = false
            if (!isDestroyed && !isFinishing) {
                etSimPin.text.clear()
                etSimPassword.text.clear()
                cbSimPassword.isChecked = false
                updateSimControls()
                if (ok) {
                    tvSimStatus.text = "Zapis NVS potwierdzony. GSM zastosuje profil."
                    Toast.makeText(this, "Zapisano konfigurację SIM w ESP32", Toast.LENGTH_SHORT).show()
                    simPollCount = 60
                    readSim(true)
                } else {
                    tvSimStatus.text = "Brak potwierdzenia zapisu. Odczytaj profil przed ponowieniem."
                    simLoaded = false
                    updateSimControls()
                }
            }
        }
    }

    override fun onDestroy() {
        simHandler.removeCallbacksAndMessages(null)
        if (BleManager.onDataReceivedListener === settingsListener) BleManager.onDataReceivedListener = null
        super.onDestroy()
    }

    private fun fetchCurrentSettings() {
        if (BleManager.isConnected) {
            BleManager.readConfiguration()
        } else {
            Toast.makeText(this, "Brak połączenia BLE z urządzeniem", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendCommand(command: String) {
        if (BleManager.isConnected) {
            val success = BleManager.sendCommand(command)
            if (success) {
                Toast.makeText(this, "Wysłano komendę BLE: $command", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Błąd wysyłania komendy BLE", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Brak połączenia BLE!", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        fun isBleConnected(): Boolean {
            return BleManager.isConnected
        }

        fun sendSoundCommandBle(turnOn: Boolean): Boolean {
            val command = if (turnOn) "CMD:PLAY_SOUND" else "CMD:STOP_SOUND"
            return BleManager.sendCommand(command)
        }
    }
}