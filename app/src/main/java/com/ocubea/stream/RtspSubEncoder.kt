package com.ocubea.stream

import androidx.camera.core.ImageProxy

class RtspSubEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
) {
    private val encoder = H264Encoder(width, height, fps, bitrate, keyFrameIntervalSec = 1)

    @Volatile var frameTap: ((H264Encoder.Sample) -> Unit)? = null

    val isRunning: Boolean get() = encoder.isRunning
    val codecConfig: ByteArray? get() = encoder.codecConfig

    fun start(): Boolean = runCatching {
        encoder.start()
        encoder.isRunning
    }.getOrDefault(false)

    fun stop() {
        frameTap = null
        runCatching { encoder.stop() }
    }

    fun encodeFrame(image: ImageProxy, ptsUs: Long) {
        if (!encoder.isRunning) return
        runCatching {
            encoder.encode(image, ptsUs) { sample -> frameTap?.invoke(sample) }
        }
    }
}
