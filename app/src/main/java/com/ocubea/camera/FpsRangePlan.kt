package com.ocubea.camera

/**
 * Chooses the camera2 AE target range for a requested frame rate.
 *
 * A fixed [want, want] range forces auto-exposure to hold exactly that rate,
 * including in light where the sensor needs a longer exposure. The driver then
 * silently delivers fewer frames. Asking for the widest advertised range whose
 * upper bound is the request leaves AE room to hold that rate. The result is a
 * pair from [available] whenever one fits, so the request stays one the device
 * actually advertised.
 */
object FpsRangePlan {
    fun choose(available: List<Pair<Int, Int>>, want: Int): Pair<Int, Int> {
        if (want <= 0) return 0 to 0
        val fitting = available
            .filter { (lower, upper) -> upper == want && lower <= want && want <= upper }
            .maxByOrNull { it.second - it.first }
        if (fitting != null) return fitting
        val covering = available
            .filter { (lower, upper) -> lower <= want && want <= upper }
            .maxByOrNull { it.second - it.first }
        return covering ?: (want to want)
    }
}
