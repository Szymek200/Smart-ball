package com.example.odbior_pomiarow

import java.util.ArrayDeque

object HistoryCacheManager {

    private const val MAX_CACHE_ENTRIES = 500

    private val _history = ArrayDeque<HistoryEntry>()
    @Volatile var nonSessionClearVersion = 0L
        private set

    // publiczna lista (tylko do odczytu) dla widoków
    val history: List<HistoryEntry>
        get() = synchronized(this) { _history.toList() }

    fun addEvent(entry: HistoryEntry): HistoryEntry {
        val enriched = entry.copy(
            eventId = entry.eventId ?: java.util.UUID.randomUUID().toString(),
            statistics = entry.statistics ?: MetricsCalculator.calculateEventStatistics(entry)
        )
        synchronized(this) {
            _history.addFirst(enriched)
            if (_history.size > MAX_CACHE_ENTRIES) _history.removeLast()
        }

        // automatyczny zapis na dysk, jesli trwa jakakolwiek sesja
        SessionManager.saveEventToSession(enriched)
        return enriched
    }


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