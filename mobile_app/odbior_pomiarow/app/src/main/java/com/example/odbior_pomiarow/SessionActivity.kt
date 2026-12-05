package com.example.odbior_pomiarow

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import androidx.preference.PreferenceManager
import android.content.SharedPreferences

class SessionActivity : AppCompatActivity() {

    private lateinit var etSessionName: EditText
    private lateinit var btnToggleSession: Button
    private lateinit var tvActiveSessionStatus: TextView
    private lateinit var sessionsContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_session)

        findViewById<Button>(R.id.btnBackFromSessions).setOnClickListener { finish() }

        etSessionName = findViewById(R.id.etSessionName)
        btnToggleSession = findViewById(R.id.btnToggleSession)
        tvActiveSessionStatus = findViewById(R.id.tvActiveSessionStatus)
        sessionsContainer = findViewById(R.id.sessionsContainer)

        updateSessionUIState()

        btnToggleSession.setOnClickListener {
            if (SessionManager.isSessionActive) {
                // Zakończenie lokalnej sesji jest możliwe również bez BLE.
                SessionManager.stopCurrentSession()
                updateSessionUIState()
                refreshSessionsList()
                if (BleManager.manualAwake) {
                    Toast.makeText(this, "Trening zakończony. Ręczna ochrona pozostaje włączona.", Toast.LENGTH_LONG).show()
                } else {
                    btnToggleSession.isEnabled = false
                    BleManager.setAwake(false) { ok ->
                        if (!isDestroyed) {
                            btnToggleSession.isEnabled = true
                            Toast.makeText(this, if (ok) "Trening zakończony. AWAKE OFF" else
                                "Trening zakończony. Nie potwierdzono AWAKE OFF. Połącz się i wyłącz ochronę ręcznie.",
                                Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } else {
                if (!BleManager.awakeReady) {
                    Toast.makeText(this, "Połącz się z piłką i poczekaj na odczyt AWAKE", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val name = etSessionName.text.toString().trim().ifEmpty { "Trening" }
                val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
                btnToggleSession.isEnabled = false
                // Najpierw potwierdzenie z ESP32, dopiero potem start treningu.
                BleManager.setAwake(true) { ok ->
                    if (isDestroyed || isFinishing) {
                        if (ok && !BleManager.manualAwake) BleManager.setAwake(false)
                        return@setAwake
                    }
                    btnToggleSession.isEnabled = true
                    if (!ok) {
                        Toast.makeText(this, "Nie potwierdzono ochrony GPS/GSM. Trening nie został rozpoczęty.", Toast.LENGTH_LONG).show()
                        return@setAwake
                    }
                    try {
                        val folder = SessionManager.startNewSession(this, name)
                        // Parametry są kolejkowane po potwierdzonym AWAKE.
                        BleManager.applyMasterConfiguration(prefs)
                        Toast.makeText(this, "Rozpoczęto: $folder. AWAKE ON", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        SessionManager.stopCurrentSession()
                        if (!BleManager.manualAwake) BleManager.setAwake(false)
                        Toast.makeText(this, "Błąd zapisu sesji: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                    updateSessionUIState()
                    refreshSessionsList()
                }
            }
        }

        refreshSessionsList()
    }

    private fun updateSessionUIState() {
        if (SessionManager.isSessionActive) {
            btnToggleSession.text = "ZAKOŃCZ OBECNY TRENING"
            btnToggleSession.setBackgroundColor(Color.parseColor("#D32F2F"))
            tvActiveSessionStatus.text = "Status: TRWA SESJA [${SessionManager.currentSessionFolderName}]"
            tvActiveSessionStatus.setTextColor(Color.parseColor("#388E3C"))
            etSessionName.isEnabled = false
        } else {
            btnToggleSession.text = "ROZPOCZNIJ NOWY TRENING"
            btnToggleSession.setBackgroundColor(Color.parseColor("#1976D2"))
            tvActiveSessionStatus.text = "Status: Brak aktywnego treningu"
            tvActiveSessionStatus.setTextColor(Color.GRAY)
            etSessionName.isEnabled = true
        }
    }

    private fun refreshSessionsList() {
        sessionsContainer.removeAllViews()
        val baseDir = SessionManager.getSessionsBaseDir(this)
        val sessionFolders = baseDir.listFiles { file -> file.isDirectory }?.sortedByDescending { it.lastModified() } ?: emptyList()

        if (sessionFolders.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "Brak zapisanych treningów."
                setPadding(20, 20, 20, 20)
            }
            sessionsContainer.addView(emptyTv)
            return
        }

        sessionFolders.forEach { folder ->
            val cardLayout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 24, 24, 24)
                setBackgroundColor(Color.parseColor("#F0F0F0"))
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                params.setMargins(0, 0, 0, 16)
                layoutParams = params
            }

            val titleTv = TextView(this).apply {
                text = "📁 " + folder.name
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.BLACK)
                setPadding(0, 0, 0, 12) // Dodano mały odstęp pod tytułem
            }

            val buttonsLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val btnHistory = Button(this).apply {
                text = "HISTORIA"
                textSize = 11f
                setBackgroundColor(Color.parseColor("#3F51B5"))
                setTextColor(Color.WHITE)
                val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                params.setMargins(0, 0, 8, 0)
                layoutParams = params
                setOnClickListener {
                    val intent = Intent(this@SessionActivity, HistoryActivity::class.java).apply {
                        putExtra("SESSION_FOLDER_NAME", folder.name)
                    }
                    startActivity(intent)
                }
            }

            val btnShare = Button(this).apply {
                text = "CSV"
                textSize = 11f
                setBackgroundColor(Color.parseColor("#388E3C"))
                setTextColor(Color.WHITE)
                val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                params.setMargins(0, 0, 8, 0)
                layoutParams = params
                setOnClickListener {
                    SessionManager.shareSessionFile(this@SessionActivity, folder.name)
                }
            }

            val btnDelete = Button(this).apply {
                text = "USUŃ"
                textSize = 11f
                setBackgroundColor(Color.parseColor("#D32F2F"))
                setTextColor(Color.WHITE)
                val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                layoutParams = params
                setOnClickListener {
                    showDeleteConfirmationDialog(folder)
                }
            }

            buttonsLayout.addView(btnHistory)
            buttonsLayout.addView(btnShare)
            buttonsLayout.addView(btnDelete)

            cardLayout.addView(titleTv)
            cardLayout.addView(buttonsLayout)

            sessionsContainer.addView(cardLayout)
        }
    }

    // Funkcja do wyświetlania potwierdzenia i usuwania folderu
    private fun showDeleteConfirmationDialog(folder: File) {
        AlertDialog.Builder(this)
            .setTitle("Usunięcie treningu")
            .setMessage("Czy na pewno chcesz usunąć sesję '${folder.name}'?\n\nUsunięte zostaną wszystkie dane, historia i pliki CSV. Tej operacji nie można cofnąć.")
            .setPositiveButton("TAK, USUŃ") { _, _ ->
                if (folder.name == SessionManager.currentSessionFolderName) {
                    Toast.makeText(this, "Nie można usunąć trwającej sesji!", Toast.LENGTH_SHORT).show()
                } else {
                    // Usuwa folder wraz ze wszystkimi plikami w środku
                    val deleted = folder.deleteRecursively()
                    if (deleted) {
                        Toast.makeText(this, "Trening został usunięty.", Toast.LENGTH_SHORT).show()
                        refreshSessionsList() // Odświeżamy widok
                    } else {
                        Toast.makeText(this, "Błąd podczas usuwania treningu.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("ANULUJ", null) // Anuluj po prostu zamyka okno
            .show()
    }
}