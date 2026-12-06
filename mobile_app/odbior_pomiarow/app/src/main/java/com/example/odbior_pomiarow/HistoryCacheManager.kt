package com.example.odbior_pomiarow

import java.util.ArrayDeque

object HistoryCacheManager {

    private const val MAX_CACHE_ENTRIES = 500

    private val _history = ArrayDeque<HistoryEntry>()
    @Volatile var nonSessionClearVersion = 0L
        private set

    // Publiczna lista (tylko do odczytu) dla widoków
    val history: List<HistoryEntry>
        get() = synchronized(this) { _history.toList() }

    @Synchronized
    fun addEvent(entry: HistoryEntry): HistoryEntry {
        val enriched = entry.copy(
            eventId = entry.eventId ?: java.util.UUID.randomUUID().toString(),
            statistics = entry.statistics ?: MetricsCalculator.calculateEventStatistics(entry)
        )
        // 1. Dodajemy na początek kolejki RAM (najnowsze uderzenia na górze)
        _history.addFirst(enriched)

        // Usuwamy najstarsze uderzenie z końca, jeśli przekroczymy limit
        if (_history.size > MAX_CACHE_ENTRIES) {
            _history.removeLast()
        }

        // 2. Automatyczny zapis na dysk, jeśli trwa jakakolwiek sesja
        SessionManager.saveEventToSession(enriched)
        return enriched
    }

    // Ta funkcja jest potrzebna dla HistoryActivity do wczytywania historycznych sesji z pliku


    // Usuń wyłącznie zakończone zderzenia spoza treningów.
    @Synchronized
    fun clearNonSessionHits(): Int {
        val before = _history.size
        _history.removeAll { entry ->
            entry.type == EntryType.HIT &&
                entry.samples.isNotEmpty() &&
                entry.samples.all { it.sessionId == null }
        }
        return before - _history.size
    }

    // Clear only events whose received samples have no training identity.
    @Synchronized
    fun clearNonSessionEvents(): Int {
        val before = _history.size
        _history.removeAll { entry ->
            entry.samples.isNotEmpty() &&
                entry.samples.all { it.sessionId == null }
        }
        nonSessionClearVersion++
        return before - _history.size
    }

    @Synchronized
    fun clearCache() {
        _history.clear()
    }
}