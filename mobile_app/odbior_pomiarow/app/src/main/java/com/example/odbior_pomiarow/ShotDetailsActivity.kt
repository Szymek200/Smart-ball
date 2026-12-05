package com.example.odbior_pomiarow

import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import kotlin.math.sqrt

class ShotDetailsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_shot_details)

        MetricsCalculator.loadPreferences(this)

        findViewById<Button>(R.id.btnBackFromDetails).setOnClickListener { finish() }


        val historyEntry = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("EXTRA_HIT_ENTRY", HistoryEntry::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("EXTRA_HIT_ENTRY") as? HistoryEntry
        }

        // Jeśli obiekt nie dotarł, bezpiecznie zamykamy
        if (historyEntry == null) {
            Toast.makeText(this, "Błąd wczytywania szczegółów zdarzenia", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val selectedSamples = historyEntry.samples
        val entryType = historyEntry.type

        val tvHeader = findViewById<TextView>(R.id.tvDetailsHeader)
        val tvStats = findViewById<TextView>(R.id.tvDetailsMetrics)
        val chart = findViewById<LineChart>(R.id.detailsChart)

        val statistics = historyEntry.statistics ?: MetricsCalculator.calculateEventStatistics(historyEntry)
        fun fmt(value: Float?, digits: Int = 1): String =
            value?.let { String.format("%.${digits}f", it) } ?: "brak danych"

        if (entryType == EntryType.HIT) {

            tvHeader.text = "ANALIZA STRZAŁU: ${fmt(statistics.peakImpactG, 2)} G"
            tvStats.text = """
                💥 Szczytowe przeciążenie: ${fmt(statistics.peakImpactG, 2)} G
                ⚽ Prędkość początkowa: ${fmt(statistics.exitVelocityKmH)} km/h
                ⏱️ Czas kontaktu z butem: ${statistics.contactTimeMs ?: "brak danych"} ms
                💎 Wskaźnik czystości (Smash): ${fmt(statistics.smashFactor, 2)}
                📐 Kąt uderzenia (Poziom / Azymut): ${fmt(statistics.azimuthDeg)}°
                📈 Kąt uderzenia (Pion / Podbicie): ${fmt(statistics.elevationDeg)}°
                ⚡ Energia kinetyczna: ${fmt(statistics.energyJ)} J
                --- EFEKT PO UDERZENIU ---
                🔄 Rotacja w piku zderzenia: ${fmt(statistics.spinAtImpactRPM, 0)} RPM
            """.trimIndent()
        } else {
            tvHeader.text = "ANALIZA FAZY LOTU PIŁKI"
            tvStats.text = """
                ✈️ Czas zawieszenia (Hang Time): ${fmt(statistics.hangTimeSeconds, 2)} sekundy
                🔄 Średnia rotacja: ${fmt(statistics.averageSpinRPM, 0)} RPM (${fmt(statistics.averageSpinDps)} dps)
                🧭 Maksymalna rotacja: ${fmt(statistics.maxSpinRPM, 0)} RPM
                🌀 Charakterystyka osi obrotu: ${statistics.spinAxis ?: "brak danych"}
            """.trimIndent()
        }

        drawCollisionChart(chart, selectedSamples, if (entryType == EntryType.HIT) 0.030f else 0.150f)
    }

    private fun drawCollisionChart(lineChart: LineChart, samples: List<SampleData>, sampleTimeS: Float) {
        if (samples.isEmpty()) return
        val accelEntries = mutableListOf<Entry>()
        val gyroEntries = mutableListOf<Entry>()

        samples.forEachIndexed { index, s ->
            val x = index * sampleTimeS // nominal sample period
            val aMag = sqrt((s.ax * s.ax + s.ay * s.ay + s.az * s.az).toDouble()).toFloat() / 1000f
            accelEntries.add(Entry(x, aMag))
            val gMag = sqrt((s.gx * s.gx + s.gy * s.gy + s.gz * s.gz).toDouble()).toFloat()
            gyroEntries.add(Entry(x, gMag))
        }

        val setA = LineDataSet(accelEntries, "Siła [G]").apply {
            color = Color.RED; setDrawCircles(false); lineWidth = 2.5f; setDrawValues(false)
        }
        val setG = LineDataSet(gyroEntries, "Rotacja [dps]").apply {
            color = Color.BLUE; setDrawCircles(false); lineWidth = 2.5f; setDrawValues(false)
            axisDependency = com.github.mikephil.charting.components.YAxis.AxisDependency.RIGHT
        }

        lineChart.apply {
            description.isEnabled = false; setTouchEnabled(true); setBackgroundColor(Color.WHITE)
            axisLeft.textColor = Color.RED
            axisRight.apply { isEnabled = true; textColor = Color.BLUE }
            data = LineData(setA, setG)
            invalidate()
        }
    }
}