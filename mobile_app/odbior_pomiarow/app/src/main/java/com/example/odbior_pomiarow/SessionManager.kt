package com.example.odbior_pomiarow

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.*
import androidx.preference.PreferenceManager
import android.util.Log
import android.widget.Toast
import android.os.Handler
import android.os.Looper
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream


object SessionManager {
    private const val SESSIONS_DIR_NAME = "SmartBall_Sessions"
    @Volatile var currentSessionFolderName: String? = null
        private set

    private val gson = GsonBuilder().serializeNulls().create()
    private var nextSampleId = 1L
    private var activeSessionId: String? = null
    private var eventsWriter: FileWriter? = null
    private var sessionWriter: FileWriter? = null
    @Volatile var isSessionActive = false
        private set

    /**
     * Zwraca główny katalog, w którym przechowywane są wszystkie sesje.
     */
    fun getSessionsBaseDir(context: Context): File {
        val baseDir = File(context.getExternalFilesDir(null), SESSIONS_DIR_NAME)
        if (!baseDir.exists()) baseDir.mkdirs() //creates tree of folders
        return baseDir
    }

    /**
     * Rozpoczyna nową sesję – tworzy folder i plik CSV na pomiary.
     */
    @Synchronized
    fun startNewSession(context: Context, sessionName: String): String {
        check(!isSessionActive)
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val safeName = sessionName.replace(Regex("[^\\p{L}\\p{N}_.-]"), "_").take(80)
        val baseDir = getSessionsBaseDir(context)
        var folderName = "${safeName}_$timeStamp"
        var suffix = 1
        while (File(baseDir, folderName).exists()) {
            folderName = "${safeName}_${timeStamp}_${suffix++}"
        }
        val folder = File(baseDir, folderName)
        check(folder.mkdirs()) { "Nie można utworzyć folderu treningu" }
        val sessionId = UUID.randomUUID().toString()
        try {
            val settings = PreferenceManager.getDefaultSharedPreferences(context).all
            val metadata = linkedMapOf<String, Any?>(
                "sessionName" to sessionName,
                "startTime" to System.currentTimeMillis(),
                "appVersion" to "1.0",
                "storageSchemaVersion" to 2,
                "sessionId" to sessionId,
                "csvAccelerationUnit" to "g",
                "eventPeakUnitHit" to "mg",
                "eventPeakUnitFlight" to "dps",
                "timestampMeaning" to "phone BLE reception, not sensor acquisition",
                "settings" to settings,
                "metricSettingsAtStart" to mapOf(
                    "ballMassKg" to MetricsCalculator.ballMassKg,
                    "hitThresholdG" to MetricsCalculator.hitThresholdG,
                    "airThresholdMg" to MetricsCalculator.airThresholdMg,
                    "minSpinThresholdDps" to MetricsCalculator.minSpinThresholdDps
                )
            )
            File(folder, "metadata.json").writeText(
                GsonBuilder().setPrettyPrinting().create().toJson(metadata)
            )
            sessionWriter = FileWriter(File(folder, "telemetry_data.csv"))
            sessionWriter!!.write("Timestamp,H3_AX,H3_AY,H3_AZ,IMU_AX,IMU_AY,IMU_AZ,IMU_GX,IMU_GY,IMU_GZ,Lat,Lon,Fix,SampleID,PacketType\n")
            sessionWriter!!.flush()
            eventsWriter = FileWriter(File(folder, "events.jsonl"))
            nextSampleId = 1L
            activeSessionId = sessionId
            currentSessionFolderName = folderName
            isSessionActive = true
            return folderName
        } catch (e: Exception) {
            stopCurrentSession()
            folder.deleteRecursively()
            throw e
        }
    }

    @Synchronized
    fun saveEventToSession(entry: HistoryEntry) {
        val sessionId = activeSessionId ?: return
        if (!isSessionActive || eventsWriter == null || entry.samples.isEmpty()) return
        // Never attach an event from a previous training to the current CSV.
        if (entry.samples.any { it.sessionId != sessionId }) return
        try {
            val json = gson.toJsonTree(entry).asJsonObject
            val ids = entry.samples.mapNotNull { it.sampleId }
            json.addProperty("schemaVersion", 2)
            json.addProperty("sampleCount", entry.samples.size)
            json.addProperty("sessionId", sessionId)
            if (ids.size == entry.samples.size) {
                json.remove("samples")
                json.add("sampleIds", gson.toJsonTree(ids))
            } else {
                // Preserve data if a CSV write failed; never create dangling references.
                json.addProperty("embeddedSamplesFallback", true)
            }
            eventsWriter!!.write(gson.toJson(json) + "\n")
            eventsWriter!!.flush()
        } catch (e: Exception) {
            Log.e("SESSION_MANAGER", "Błąd zapisu zdarzenia", e)
        }
    }

    // Return the session identity and the ID of the successfully written row.
    @Synchronized
    fun logSampleToCurrentSession(
        h3x: Float, h3y: Float, h3z: Float,
        ax: Float, ay: Float, az: Float,
        gx: Float, gy: Float, gz: Float,
        lat: Float, lon: Float, fix: Boolean,
        receivedAt: Long, packetType: Int
    ): Pair<String?, Long?> {
        val sessionId = activeSessionId ?: return Pair(null, null)
        if (!isSessionActive) return Pair(null, null)
        val writer = sessionWriter ?: return Pair(sessionId, null)
        val id = nextSampleId++
        return try {
            writer.write("$receivedAt,$h3x,$h3y,$h3z,$ax,$ay,$az,$gx,$gy,$gz,$lat,$lon,${if (fix) 1 else 0},$id,$packetType\n")
            writer.flush()
            Pair(sessionId, id)
        } catch (e: Exception) {
            Log.e("SESSION_MANAGER", "Błąd zapisu CSV: $id", e)
            Pair(sessionId, null)
        }
    }

    /**
     * Kończy obecną sesję i zamyka strumień pliku.
     */
    @Synchronized
    fun stopCurrentSession() {
        isSessionActive = false
        try {
            sessionWriter?.close()
        } catch (e: Exception) {
            Log.e("SESSION_MANAGER", "Błąd zamknięcia CSV", e)
        }
        try {
            eventsWriter?.close()
        } catch (e: Exception) {
            Log.e("SESSION_MANAGER", "Błąd zamknięcia JSONL", e)
        } finally {
            sessionWriter = null
            eventsWriter = null
            currentSessionFolderName = null
            activeSessionId = null
        }
    }

    // Read compact v2 records and legacy records with embedded samples.
    fun loadSessionHistory(folder: File): List<HistoryEntry> {
        val records = mutableListOf<JsonObject>()
        File(folder, "events.jsonl").forEachLine { line ->
            if (line.isNotBlank()) records.add(gson.fromJson(line, JsonObject::class.java))
        }
        val needed = records.flatMap { record ->
            record.getAsJsonArray("sampleIds")?.map { it.asLong } ?: emptyList()
        }.toHashSet()
        val rows = HashMap<Long, SampleData>()
        if (needed.isNotEmpty()) {
            val csvFile = File(folder, "telemetry_data.csv")
            csvFile.bufferedReader().use { reader ->
                val columns = reader.readLine()?.split(",") ?: error("Brak nagłówka CSV")
                fun col(name: String): Int = columns.indexOf(name).also {
                    require(it >= 0) { "Brak kolumny $name" }
                }
                val idCol = col("SampleID")
                val timeCol = col("Timestamp")
                val typeCol = col("PacketType")
                val axes = listOf("IMU_AX", "IMU_AY", "IMU_AZ", "IMU_GX", "IMU_GY", "IMU_GZ").map { col(it) }
                reader.lineSequence().forEach { line ->
                    val cells = line.split(",")
                    val id = cells.getOrNull(idCol)?.toLongOrNull() ?: return@forEach
                    if (id in needed) {
                        val v = axes.map { cells[it].toFloat() }
                        check(!rows.containsKey(id)) { "Powtórzony SampleID: $id" }
                        rows[id] = SampleData(v[0]*1000f, v[1]*1000f, v[2]*1000f,
                            v[3], v[4], v[5], cells[timeCol].toLong(),
                            cells[typeCol].toInt() == 0, id)
                    }
                }
            }
        }
        return records.map { record ->
            val ids = record.getAsJsonArray("sampleIds")
            if (ids != null) {
                val samples = ids.map { id ->
                    rows[id.asLong] ?: error("Brak próbki CSV: ${id.asLong}")
                }
                record.add("samples", gson.toJsonTree(samples))
            }
            gson.fromJson(record, HistoryEntry::class.java)
        }
    }

    // Export only a closed session. Build the archive off the UI thread.
    fun shareSessionFile(context: Context, sessionFolderName: String) {
        if (isSessionActive && currentSessionFolderName == sessionFolderName) {
            Toast.makeText(context, "Najpierw zakończ trening", Toast.LENGTH_SHORT).show()
            return
        }
        val base = getSessionsBaseDir(context)
        val folder = File(base, sessionFolderName)
        val main = Handler(Looper.getMainLooper())
        Thread {
            try {
                require(folder.isDirectory)
                val zipFile = File(base, "$sessionFolderName-${UUID.randomUUID()}.zip")
                ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
                    val files = folder.listFiles()?.filter { it.isFile } ?: emptyList()
                    require(files.isNotEmpty())
                    files.forEach { file ->
                        zip.putNextEntry(ZipEntry(file.name))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                val uri = FileProvider.getUriForFile(context,
                    "${context.packageName}.fileprovider", zipFile)
                main.post {
                    try {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/zip"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(intent, "Udostępnij trening ZIP"))
                    } catch (e: Exception) {
                        Log.e("SESSION_MANAGER", "Błąd udostępniania", e)
                        Toast.makeText(context, "Nie udało się udostępnić ZIP", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                Log.e("SESSION_MANAGER", "Błąd eksportu ZIP", e)
                main.post { Toast.makeText(context, "Błąd eksportu ZIP", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }
}
