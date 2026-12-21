package com.vinylviz.sendspin

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Two-state Kalman filter tracking Sendspin server clock offset and drift
 * in microseconds (`serverTimeUs ~= clientTimeUs + offset + drift * dt`).
 *
 * Adapted from Sendspin/time-filter (Apache-2.0) and MIT SendspinDroid.
 */
class SendspinTimeFilter {
    data class Snapshot(
        val offsetUs: Double,
        val drift: Double,
        val lastUpdateUs: Long,
        val count: Int,
        val driftSignificant: Boolean,
        val offsetErrorUs: Double,
    )

    companion object {
        private const val DRIFT_PROCESS_STD_DEV = 1e-11
        private const val DRIFT_PROCESS_VARIANCE = DRIFT_PROCESS_STD_DEV * DRIFT_PROCESS_STD_DEV
        private const val MAX_ERROR_SCALE = 0.5
        private const val FORGETTING_THRESHOLD = 3.0
        private const val FORGETTING_VARIANCE_FACTOR = 4.0
        private const val MIN_SAMPLES_FOR_FORGETTING = 100
        private const val DRIFT_SIGNIFICANCE_THRESHOLD = 2.0
        private const val DRIFT_SIGN_SQ = DRIFT_SIGNIFICANCE_THRESHOLD * DRIFT_SIGNIFICANCE_THRESHOLD
        private const val MIN_MEASUREMENTS = 2
    }

    private val lock = Any()
    private var offset = 0.0
    private var drift = 0.0
    private var p00 = 0.0
    private var p01 = 0.0
    private var p11 = 0.0
    private var lastUpdateUs = 0L
    private var count = 0

    @Volatile
    var snapshot = Snapshot(0.0, 0.0, 0L, 0, false, Double.MAX_VALUE)
        private set

    val measurementCount: Int get() = snapshot.count
    val isReady: Boolean get() = snapshot.count >= MIN_MEASUREMENTS

    fun reset() {
        synchronized(lock) {
            offset = 0.0
            drift = 0.0
            p00 = 0.0
            p01 = 0.0
            p11 = 0.0
            lastUpdateUs = 0L
            count = 0
            snapshot = Snapshot(0.0, 0.0, 0L, 0, false, Double.MAX_VALUE)
        }
    }

    fun addMeasurement(measurementUs: Double, maxErrorUs: Double, timeAddedUs: Long) {
        synchronized(lock) {
            val scaledErr = abs(maxErrorUs).coerceAtLeast(1.0) * MAX_ERROR_SCALE
            val variance = scaledErr * scaledErr

            if (count == 0) {
                offset = measurementUs
                drift = 0.0
                p00 = variance
                p01 = 0.0
                p11 = 1e-6
                lastUpdateUs = timeAddedUs
                count = 1
                publishLocked()
                return
            }

            if (count == 1) {
                val dt = (timeAddedUs - lastUpdateUs).toDouble().coerceAtLeast(1.0)
                val prevP00 = p00
                offset = measurementUs
                p00 = variance
                p01 = 0.0
                p11 = ((prevP00 + variance) / (dt * dt)).coerceAtLeast(1e-8)
                lastUpdateUs = timeAddedUs
                count = 2
                publishLocked()
                return
            }

            val dt = (timeAddedUs - lastUpdateUs).toDouble().coerceAtLeast(0.0)
            // Predict state & covariance
            val predOffset = offset + drift * dt
            val residual = measurementUs - predOffset

            var np00 = p00 + dt * (2.0 * p01 + dt * p11)
            var np01 = p01 + dt * p11
            var np11 = p11 + DRIFT_PROCESS_VARIANCE * dt

            if (count >= MIN_SAMPLES_FOR_FORGETTING && abs(residual) > FORGETTING_THRESHOLD * maxErrorUs) {
                np00 *= FORGETTING_VARIANCE_FACTOR
                np01 *= FORGETTING_VARIANCE_FACTOR
                np11 *= FORGETTING_VARIANCE_FACTOR
            }

            val denom = np00 + variance
            val k0 = np00 / denom
            val k1 = np01 / denom

            offset = predOffset + k0 * residual
            drift += k1 * residual

            p00 = (1.0 - k0) * np00
            p01 = (1.0 - k0) * np01
            p11 = np11 - k1 * np01
            lastUpdateUs = timeAddedUs
            count++
            publishLocked()
        }
    }

    private fun publishLocked() {
        val driftSig = count >= 10 && (drift * drift) > (DRIFT_SIGN_SQ * p11)
        snapshot = Snapshot(
            offsetUs = offset,
            drift = drift,
            lastUpdateUs = lastUpdateUs,
            count = count,
            driftSignificant = driftSig,
            offsetErrorUs = sqrt(p00.coerceAtLeast(0.0)),
        )
    }

    fun serverToClientUs(serverUs: Long): Long {
        val s = snapshot
        if (s.count == 0) return serverUs
        val d = if (s.driftSignificant) s.drift else 0.0
        val denom = (1.0 + d).coerceAtLeast(0.5)
        val clientUs = (serverUs.toDouble() - s.offsetUs + d * s.lastUpdateUs.toDouble()) / denom
        return clientUs.roundToLong()
    }

    fun clientToServerUs(clientUs: Long): Long {
        val s = snapshot
        if (s.count == 0) return clientUs
        val d = if (s.driftSignificant) s.drift else 0.0
        return (clientUs.toDouble() + s.offsetUs + d * (clientUs - s.lastUpdateUs).toDouble()).roundToLong()
    }
}
