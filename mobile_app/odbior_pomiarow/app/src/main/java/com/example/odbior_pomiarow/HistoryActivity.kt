package com.example.odbior_pomiarow

import android.content.Intent
import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*
import java.io.File

class HistoryActivity : AppCompatActivity() {

    private lateinit var recyclerView: RecyclerView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)

        findViewById<Button>(R.id.btnBack)?.setOnClickListener { finish() }

        recyclerView = findViewById(R.id.recyclerViewHistory)
        recyclerView.layoutManager = LinearLayoutManager(this)

        // Odczytujemy paczkę (nazwa sesji), jesli ekran wywolano z menedzera
        val sessionFolderName = intent.getStringExtra("SESSION_FOLDER_NAME")

        val clearButton = findViewById<Button>(R.id.btnClearNonSessionHits)
        clearButton.text = "WYCZYŚĆ HISTORIĘ SPOZA TRENINGÓW"
        clearButton.visibility = if (sessionFolderName == null) View.VISIBLE else View.GONE
        clearButton.setOnClickListener { confirmClearNonSessionHits() }

        if (sessionFolderName == null) {
            // TRYB 1 - ekran wywolany z glownego ekranu - biezaca pamiec ram
            setupAdapter(HistoryCacheManager.history)
        } else {
            // TRYB 2 - ekran wywolany z glownego ekranu - plik json
            Toast.makeText(this, "Wczytywanie historii sesji...", Toast.LENGTH_SHORT).show()
            loadHistoryFromMetadata(sessionFolderName)
        }
    }

    private fun confirmClearNonSessionHits() {
        AlertDialog.Builder(this)
            .setTitle("Wyczyść historię spoza treningów")
            .setMessage("Usunąć z pamięci RAM zderzenia, loty i bufory spoza treningów? Zapisane treningi pozostaną bez zmian.")
            .setNegativeButton("Anuluj", null)
            .setPositiveButton("Usuń") { _, _ ->
                BleManager.clearNonSessionHistory { removed ->
                    if (!isDestroyed && !isFinishing) {
                        if (removed == null) {
                            Toast.makeText(this, "Najpierw zakończ trening", Toast.LENGTH_SHORT).show()
                        } else {
                            setupAdapter(HistoryCacheManager.history)
                            Toast.makeText(this, "Usunięto zdarzenia: $removed", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun setupAdapter(eventsToShow: List<HistoryEntry>) {
        val adapter = HistoryAdapter(eventsToShow) { clickedIndex ->
            // pobieramy klikniety element z przekazanej listy
            val clickedEntry = eventsToShow[clickedIndex]
            val intent = Intent(this, ShotDetailsActivity::class.java).apply {
                putExtra("EXTRA_HIT_ENTRY", clickedEntry)
            }
            startActivity(intent)
        }
        recyclerView.adapter = adapter
    }

    //dane z treningu
    private fun loadHistoryFromMetadata(folderName: String) {
        CoroutineScope(Dispatchers.IO).launch {
            val baseDir = SessionManager.getSessionsBaseDir(this@HistoryActivity)
            val sessionFolder = File(baseDir, folderName)
            val eventsFile = File(sessionFolder, "events.jsonl")

            if (!eventsFile.exists()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@HistoryActivity, "Brak zarejestrowanych uderzeń w tej sesji.", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            try {
                val parsedEvents = SessionManager.loadSessionHistory(sessionFolder)

                withContext(Dispatchers.Main) {
                    setupAdapter(parsedEvents.reversed())
                    Toast.makeText(this@HistoryActivity, "Wczytano ${parsedEvents.size} zdarzeń", Toast.LENGTH_SHORT).show()
                }

            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@HistoryActivity, "Błąd odczytu zdarzeń lub próbek CSV", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}