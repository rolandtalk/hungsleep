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
    val accSamples: Int,
    val hrvRmssdMs: Double? = null,
    val hrvSdnnMs: Double? = null,
    val ibiSamples: Int = 0
)

/**
 * Aggregates raw 3-axis accelerometer (m/s^2), heart rate (bpm), beat-to-beat IBI (HRV),
 * and off-body state into fixed 30-second actigraphy epochs (GGIR-style ENMO + van Hees Z-angle).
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

    // Beat-to-beat IBI tracking for per-epoch HRV (RMSSD & SDNN in ms)
    private var lastBeatMs: Long = 0L
    private var prevValidIbiMs: Double? = null
    private val ibis = ArrayList<Double>(48)

    private var onBodySamples = 0
    private var offBodySamples = 0
    private var currentOnBody = true

    @Synchronized
    fun onOffBodyChanged(isOnBody: Boolean) {
        currentOnBody = isOnBody
        if (isOnBody) onBodySamples++ else offBodySamples++
        if (!isOnBody) {
            lastBeatMs = 0L
            prevValidIbiMs = null
        }
    }

    @Synchronized
    fun onHeartBeat(sampleMs: Long): EpochRecord? {
        if (windowStartMs == 0L) {
            windowStartMs = alignWindow(sampleMs)
        }
        // Ignore stale out-of-order samples from an earlier already-flushed window
        if (sampleMs < windowStartMs) {
            return null
        }
        val completed = maybeFlush(sampleMs)
        if (lastBeatMs > 0L && sampleMs > lastBeatMs) {
            val ibi = (sampleMs - lastBeatMs).toDouble()
            // Valid physiological IBI: 330ms (~182 bpm) to 1800ms (~33 bpm)
            if (ibi in 330.0..1800.0) {
                val prev = prevValidIbiMs
                val isArtifact = prev != null && abs(ibi - prev) / prev > 0.35
                if (!isArtifact) {
                    ibis.add(ibi)
                    prevValidIbiMs = ibi
                } else {
                    // Reset anchor after large ectopic jump
                    prevValidIbiMs = ibi
                }
            } else {
                prevValidIbiMs = null
            }
        }
        if (sampleMs > lastBeatMs) {
            lastBeatMs = sampleMs
        }
        onBodySamples++
        return completed
    }

    @Synchronized
    fun onHeartRate(sampleMs: Long, bpm: Double): EpochRecord? {
        if (windowStartMs == 0L) {
            windowStartMs = alignWindow(sampleMs)
        }
        if (sampleMs < windowStartMs) {
            return null
        }
        val completed = maybeFlush(sampleMs)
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
    fun onAccelerometer(sampleMs: Long, ax: Float, ay: Float, az: Float): EpochRecord? {
        if (windowStartMs == 0L) {
            windowStartMs = alignWindow(sampleMs)
        }
        if (sampleMs < windowStartMs) {
            return null
        }
        val completed = maybeFlush(sampleMs)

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
        if (windowStartMs == 0L || (accCount == 0 && hrCount == 0 && ibis.isEmpty())) return null
        val rec = buildRecord(windowStartMs, max(windowStartMs + epochDurationMs, nowMs))
        resetCounters(alignWindow(nowMs))
        return rec
    }

    private fun alignWindow(tsMs: Long): Long = (tsMs / epochDurationMs) * epochDurationMs

    private fun maybeFlush(sampleMs: Long): EpochRecord? {
        if (sampleMs >= windowStartMs + epochDurationMs) {
            val rec = if (accCount > 0 || hrCount > 0 || ibis.isNotEmpty()) {
                buildRecord(windowStartMs, windowStartMs + epochDurationMs)
            } else null
            resetCounters(alignWindow(sampleMs))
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

        val ibiCount = ibis.size
        val rmssd: Double? = if (ibiCount >= 3) {
            var diffSqSum = 0.0
            for (i in 1 until ibiCount) {
                val d = ibis[i] - ibis[i - 1]
                diffSqSum += d * d
            }
            val v = sqrt(diffSqSum / (ibiCount - 1))
            if (v in 2.0..250.0) v else null
        } else null

        val sdnn: Double? = if (ibiCount >= 4) {
            val meanIbi = ibis.sum() / ibiCount
            var varSum = 0.0
            for (x in ibis) {
                val d = x - meanIbi
                varSum += d * d
            }
            val v = sqrt(varSum / ibiCount)
            if (v in 2.0..300.0) v else null
        } else null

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
            accSamples = accCount,
            hrvRmssdMs = rmssd,
            hrvSdnnMs = sdnn,
            ibiSamples = ibiCount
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
        ibis.clear()
        onBodySamples = 0
        offBodySamples = 0
    }
}
