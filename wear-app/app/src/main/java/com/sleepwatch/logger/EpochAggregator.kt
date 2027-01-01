package com.sleepwatch.logger

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

data class EpochRecord(
    val tsStartMs: Long,
    val tsEndMs: Long,
    val enmoMg: Double,
    val accStdMg: Double,
    val angleZDeg: Double,
    val angleZChangeDeg: Double,
    val hrMean: Double?,
    val hrMin: Double?,
    val hrMax: Double?,
    val hrSamples: Int,
    val onBody: Boolean,
    val accSamples: Int
)

/**
 * Aggregates raw 3-axis accelerometer (m/s^2), heart rate (bpm), and off-body state
 * into fixed 30-second actigraphy epochs (GGIR-style ENMO + van Hees wrist Z-angle).
 */
class EpochAggregator(private val epochDurationMs: Long = 30_000L) {
    private val g = 9.80665

    private var windowStartMs: Long = 0L
    private var prevMeanAngleZ: Double? = null

    private var accCount = 0
    private var enmoSum = 0.0
    private var magSum = 0.0
    private var magSqSum = 0.0
    private var angleZSum = 0.0

    private var hrCount = 0
    private var hrSum = 0.0
    private var hrMin = Double.POSITIVE_INFINITY
    private var hrMax = Double.NEGATIVE_INFINITY

    private var onBodySamples = 0
    private var offBodySamples = 0
    private var currentOnBody = true

    @Synchronized
    fun onOffBodyChanged(isOnBody: Boolean) {
        currentOnBody = isOnBody
        if (isOnBody) onBodySamples++ else offBodySamples++
    }

    @Synchronized
    fun onHeartRate(nowMs: Long, bpm: Double): EpochRecord? {
        if (windowStartMs == 0L) {
            windowStartMs = alignWindow(nowMs)
        }
        val completed = maybeFlush(nowMs)
        if (bpm in 25.0..240.0) {
            hrCount++
            hrSum += bpm
            if (bpm < hrMin) hrMin = bpm
            if (bpm > hrMax) hrMax = bpm
            // Valid HR implies watch is touching skin unless explicitly marked off-body
            onBodySamples++
        }
        return completed
    }

    @Synchronized
    fun onAccelerometer(nowMs: Long, ax: Float, ay: Float, az: Float): EpochRecord? {
        if (windowStartMs == 0L) {
            windowStartMs = alignWindow(nowMs)
        }
        val completed = maybeFlush(nowMs)

        val gx = ax / g
        val gy = ay / g
        val gz = az / g
        val mag = sqrt(gx * gx + gy * gy + gz * gz)
        val enmoMg = max(0.0, mag - 1.0) * 1000.0
        val angleZ = Math.toDegrees(atan2(gz, sqrt(gx * gx + gy * gy)))

        accCount++
        enmoSum += enmoMg
        magSum += mag * 1000.0
        magSqSum += (mag * 1000.0) * (mag * 1000.0)
        angleZSum += angleZ
        return completed
    }

    @Synchronized
    fun forceFlush(nowMs: Long): EpochRecord? {
        if (windowStartMs == 0L || (accCount == 0 && hrCount == 0)) return null
        val rec = buildRecord(windowStartMs, max(windowStartMs + epochDurationMs, nowMs))
        resetCounters(alignWindow(nowMs))
        return rec
    }

    private fun alignWindow(tsMs: Long): Long = (tsMs / epochDurationMs) * epochDurationMs

    private fun maybeFlush(nowMs: Long): EpochRecord? {
        if (nowMs >= windowStartMs + epochDurationMs) {
            val rec = if (accCount > 0 || hrCount > 0) {
                buildRecord(windowStartMs, windowStartMs + epochDurationMs)
            } else null
            resetCounters(alignWindow(nowMs))
            return rec
        }
        return null
    }

    private fun buildRecord(startMs: Long, endMs: Long): EpochRecord {
        val meanEnmo = if (accCount > 0) enmoSum / accCount else 0.0
        val accStd = if (accCount > 1) {
            val meanMag = magSum / accCount
            val variance = max(0.0, (magSqSum / accCount) - meanMag * meanMag)
            sqrt(variance)
        } else 0.0
        val meanAngleZ = if (accCount > 0) angleZSum / accCount else (prevMeanAngleZ ?: 0.0)
        val angleChange = prevMeanAngleZ?.let { abs(meanAngleZ - it) } ?: 0.0
        prevMeanAngleZ = meanAngleZ

        val isOnBody = when {
            offBodySamples > 0 && onBodySamples == 0 -> false
            onBodySamples > 0 && offBodySamples == 0 -> true
            offBodySamples > onBodySamples -> false
            else -> currentOnBody
        }

        return EpochRecord(
            tsStartMs = startMs,
            tsEndMs = endMs,
            enmoMg = meanEnmo,
            accStdMg = accStd,
            angleZDeg = meanAngleZ,
            angleZChangeDeg = angleChange,
            hrMean = if (hrCount > 0) hrSum / hrCount else null,
            hrMin = if (hrCount > 0) hrMin else null,
            hrMax = if (hrCount > 0) hrMax else null,
            hrSamples = hrCount,
            onBody = isOnBody,
            accSamples = accCount
        )
    }

    private fun resetCounters(nextWindowStart: Long) {
        windowStartMs = nextWindowStart
        accCount = 0
        enmoSum = 0.0
        magSum = 0.0
        magSqSum = 0.0
        angleZSum = 0.0
        hrCount = 0
        hrSum = 0.0
        hrMin = Double.POSITIVE_INFINITY
        hrMax = Double.NEGATIVE_INFINITY
        onBodySamples = 0
        offBodySamples = 0
    }
}
