package com.ocubea.security

class OverheatProtection(
    private val hysteresisC: Float = 2f,
) {
    @Volatile var paused: Boolean = false
        private set

    fun update(temperatureC: Float?, thresholdC: Int): Boolean {
        if (thresholdC <= 0 || temperatureC == null || !temperatureC.isFinite()) {
            paused = false
            return false
        }
        val threshold = thresholdC.toFloat()
        paused = if (paused) temperatureC > threshold - hysteresisC else temperatureC >= threshold
        return paused
    }
}
