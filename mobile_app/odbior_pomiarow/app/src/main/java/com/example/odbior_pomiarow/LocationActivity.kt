package com.example.odbior_pomiarow

import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.CopyrightOverlay
import org.osmdroid.tileprovider.tilesource.XYTileSource

class LocationActivity : AppCompatActivity() {

    private lateinit var mapView: MapView
    private lateinit var tvCoordinates: TextView
    private lateinit var btnBuzzer: Button

    private var espMarker: Marker? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var isBuzzerOn = false

    // Zapamiętujemy poprzedni listener stanu połączenia, aby nie nadpisać logiki z innych ekranów (np. MainActivity)
    private var previousConnectionListener: ((Boolean) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val ctx = applicationContext

        Configuration.getInstance().load(ctx, android.preference.PreferenceManager.getDefaultSharedPreferences(ctx))
        Configuration.getInstance().userAgentValue =
            "SmartBallApp/1.0 (com.example.odbior_pomiarow; contact: twoj@email.pl)"
        setContentView(R.layout.activity_location)

        mapView = findViewById(R.id.mapView)
        tvCoordinates = findViewById(R.id.tvCoordinates)
        btnBuzzer = findViewById(R.id.btnTriggerBuzzer)

        // Klucz API CARTO
        val cartoApiKey = "cb1_5fvb_1_813690c9312b78b0d14693b9"

        // Konfiguracja źródła mapy CARTO
        val cartoTileSource = object : XYTileSource(
            "CARTO-Voyager",
            0,
            19,
            256,
            ".png",
            arrayOf(
                "https://basemaps.cartocdn.com/rastertiles/voyager/"
            ),
            "© OpenStreetMap contributors © CARTO"
        ) {
            override fun getTileURLString(pMapTileIndex: Long): String {
                return super.getTileURLString(pMapTileIndex) +
                        "?key=$cartoApiKey"
            }
        }

        mapView.setTileSource(cartoTileSource)
        mapView.setUseDataConnection(true)
        mapView.setMultiTouchControls(true)

        mapView.overlays.add(CopyrightOverlay(this))

        mapView.controller.setZoom(18.0)
        mapView.controller.setCenter(GeoPoint(52.0, 19.0))

        // 1. Natychmiastowe wyświetlenie ostatniej pozycji po wejściu na ekran (bez czekania na nowy pakiet)
        if (BleManager.isConnected && (BleManager.latestLat != 0.0f || BleManager.latestLon != 0.0f)) {
            updateMapPosition(BleManager.latestLat, BleManager.latestLon, BleManager.latestFix, source = "BLE")
        }

        // 2. Nasłuch na żywo dla LocationActivity
        BleManager.onGpsDataUpdateLocation = { lat, lon, fix ->
            runOnUiThread {
                if (BleManager.isConnected) {
                    updateMapPosition(lat, lon, fix, source = "BLE")
                }
            }
        }

        // 2. Reakcja na zmianę stanu połączenia BLE w czasie rzeczywistym
        previousConnectionListener = BleManager.onConnectionStateChanged
        BleManager.onConnectionStateChanged = { connected ->
            previousConnectionListener?.invoke(connected)
            runOnUiThread {
                handleBleStateChange(connected)
            }
        }

        val btnBack = findViewById<Button>(R.id.btnBackFromLocation)
        mapView.setMultiTouchControls(true)
        mapView.controller.setZoom(18.0)
        mapView.controller.setCenter(GeoPoint(52.0, 19.0))
        btnBack.setOnClickListener { finish() }

        btnBuzzer.setOnClickListener {
            isBuzzerOn = !isBuzzerOn
            if (isBuzzerOn) {
                btnBuzzer.text = "WYŁĄCZ GŁOŚNIK (BUZER)"
                btnBuzzer.setBackgroundColor(Color.BLACK)
                manageBuzzerState(true)
            } else {
                btnBuzzer.text = "WŁĄCZ GŁOŚNIK (BUZER)"
                btnBuzzer.setBackgroundColor(Color.parseColor("#D32F2F"))
                manageBuzzerState(false)
            }
        }

        // Inicjalizujemy MQTT (przyda się od razu jeśli brak BLE, lub w razie jego zerwania + do obsługi buzera)
        MqttManager.start()
    }

    private fun handleBleStateChange(isBleConnected: Boolean) {
        if (isBleConnected) {
            Toast.makeText(this, "Połączono BLE – przełączono lokalizację na BLE", Toast.LENGTH_SHORT).show()
            // Opcjonalnie: odsubskrybuj lokalizację z MQTT, żeby nie zużywać pakietów w tle
            MqttManager.refreshLocationSubscription()
        } else {
            Toast.makeText(this, "Rozłączono BLE – przełączono lokalizację na GSM", Toast.LENGTH_SHORT).show()
            tvCoordinates.text = "Utracono BLE. Oczekiwanie na pakiety z GSM..."
            MqttManager.refreshLocationSubscription()
        }
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
        MqttManager.setLocationListener { payload ->
            if (!BleManager.isConnected && !isDestroyed) {
                try {
                    val json = JSONObject(payload)
                    updateMapPosition(json.getDouble("lat").toFloat(), json.getDouble("lon").toFloat(),
                        json.getInt("fix") == 1, source = "GSM")
                } catch (e: Exception) { Log.e("SMART_BALL", "MQTT: błąd JSON", e) }
            }
        }
    }

    override fun onPause() {
        MqttManager.setLocationListener(null)
        mapView.onPause()
        super.onPause()
    }

    private fun updateMapPosition(lat: Float, lon: Float, fix: Boolean, source: String) {
        if (lat == 0.0f && lon == 0.0f) {
            tvCoordinates.text = "[$source] Oczekiwanie na poprawne współrzędne GPS..."
            return
        }

        tvCoordinates.text = String.format(
            "Źródło: %s\nSzerokość: %.5f°\nDługość: %.5f°\nStatus FIX: %s",
            source,
            lat,
            lon,
            if (fix) "ZABLOKOWANY (Dobre dane)" else "BRAK FIX (Słaby sygnał)"
        )

        val espPoint = GeoPoint(lat.toDouble(), lon.toDouble())
        if (espMarker == null) {
            espMarker = Marker(mapView).apply {
                title = "Lokalizacja ESP32 ($source)"
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            }
            mapView.overlays.add(espMarker)
        } else {
            espMarker?.title = "Lokalizacja ESP32 ($source)"
        }

        espMarker?.position = espPoint
        mapView.controller.setCenter(espPoint)
        mapView.invalidate()
    }

    private fun manageBuzzerState(turnOn: Boolean) {
        scope.launch(Dispatchers.IO) {
            if (SettingsActivity.isBleConnected()) {
                val success = SettingsActivity.sendSoundCommandBle(turnOn)
                withContext(Dispatchers.Main) {
                    if (success) {
                        val mode = if (turnOn) "włączony" else "wyłączony"
                        Toast.makeText(applicationContext, "Głośnik $mode przez BLE!", Toast.LENGTH_SHORT).show()
                    } else {
                        sendBuzzerRequestMqtt(turnOn)
                    }
                }
            } else {
                withContext(Dispatchers.Main) {
                    sendBuzzerRequestMqtt(turnOn)
                }
            }
        }
    }

    private fun sendBuzzerRequestMqtt(turnOn: Boolean) {
        MqttManager.sendBuzzer(turnOn) { success ->
            if (!isDestroyed && !isFinishing) {
                Toast.makeText(this, if (success) "Wysłano polecenie przez MQTT"
                else "Nie udało się wysłać polecenia przez MQTT", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Przywracamy poprzedni listener i odpinamy referencję do tej Activity
        BleManager.onGpsDataUpdateLocation = null
        BleManager.onConnectionStateChanged = previousConnectionListener

        mapView.onDetach()

        scope.cancel()
        // Klient MQTT należy do procesu, nie do ekranu mapy.
    }
}
