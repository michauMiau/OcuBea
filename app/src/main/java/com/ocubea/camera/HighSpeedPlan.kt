package com.ocubea.camera

/** One advertised constrained-high-speed video configuration. */
data class HighSpeedConfig(
    val width: Int,
    val height: Int,
    val minFps: Int,
    val maxFps: Int,
    val batchSize: Int,
)

/** A configuration chosen for the requested size and frame rate. */
data class HighSpeedChoice(val config: HighSpeedConfig)

/**
 * Selects a high-speed configuration from the driver's flat int array.
 *
 * Camera2 advertises each entry as (width, height, fps_min, fps_max,
 * batch_size_max). The driver may list several ranges for one size; the
 * narrowest range that reaches the request keeps exposure freedom without
 * pushing the sensor past what was asked for.
 */
object HighSpeedPlan {
    fun parse(values: IntArray?): List<HighSpeedConfig> {
        if (values == null || values.size % 5 != 0) return emptyList()
        return values.asList().chunked(5).map { (w, h, min, max, batch) ->
            HighSpeedConfig(w, h, min, max, batch)
        }
    }

    fun choose(
        configs: List<HighSpeedConfig>,
        width: Int,
        height: Int,
        wantFps: Int,
    ): HighSpeedChoice? {
        if (width <= 0 || height <= 0 || wantFps <= 0) return null
        return configs
            .filter { it.width == width && it.height == height }
            .filter { it.minFps <= wantFps && it.maxFps >= wantFps }
            .minWithOrNull(compareBy<HighSpeedConfig> { it.maxFps }.thenBy { it.minFps })
            ?.let(::HighSpeedChoice)
    }
}
