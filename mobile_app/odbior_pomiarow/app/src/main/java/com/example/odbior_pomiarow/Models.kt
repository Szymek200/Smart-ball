package com.example.odbior_pomiarow

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.util.Date

enum class EntryType {
    HIT,
    FLIGHT
}

//history item
@Parcelize
data class HistoryEntry(
    val type: EntryType,
    val date: Date,
    val durationMs: Long,
    val samples: List<SampleData>,
    val peakValue: Float,
    val statistics: EventStatistics? = null,
    val eventId: String? = null
): Parcelable

@Parcelize //send data between views - serializes data
data class SampleData(
    val ax: Float, val ay: Float, val az: Float,
    val gx: Float, val gy: Float, val gz: Float,
    val h3x: Float, val h3y: Float, val h3z: Float,
    val timestamp: Long,
    val isLive: Boolean = true,
    val sampleId: Long? = null,
    val sessionId: String? = null
) : Parcelable
@Parcelize
data class EventStatistics(
    val peakImpactG: Float? = null,
    val exitVelocityKmH: Float? = null,
    val contactTimeMs: Long? = null,
    val smashFactor: Float? = null,
    val azimuthDeg: Float? = null,
    val elevationDeg: Float? = null,
    val energyJ: Float? = null,
    val spinAtImpactRPM: Float? = null,
    val hangTimeSeconds: Float? = null,
    val averageSpinDps: Float? = null,
    val averageSpinRPM: Float? = null,
    val maxSpinRPM: Float? = null,
    val spinAxis: String? = null,
    val ballMassKg: Float? = null,
    val hitThresholdG: Float? = null,
    val airThresholdMg: Float? = null,
    val minSpinThresholdDps: Float? = null,
    val samplePeriodMs: Int? = null,
    val estimated: Boolean = true
) : Parcelable
