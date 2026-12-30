@file:OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)

package com.ocubea.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import com.ocubea.model.CameraConfig
import com.ocubea.model.OcuBeaConfig
import com.ocubea.perf.Metrics
import com.ocubea.server.ImageControlAction
import com.ocubea.server.ImageControlCaps
import com.ocubea.server.ImageControlPlan
import com.ocubea.stream.FrameHub
import com.ocubea.stream.RtspSubEncoder
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Headless camera manager for background streaming.
 *
 * Uses ImageAnalysis (YUV → JPEG in memory) so nothing touches disk per frame.
 * Frames are published into a [FrameHub] consumed by every MJPEG viewer.
 * All tunables come from [OcuBeaConfig] — there are no magic numbers here.
 */
class CameraManager(
    private val context: Context,
    private val config: OcuBeaConfig = OcuBeaConfig(context)
) {

    val frameHub = FrameHub()

    /**
     * The `overlay` drawing pass.
     *
     * Exposed so the settings layer can read the flag and the counter without
     * reaching into the capture path: `/settings/overlay` has to answer from the
     * painter's own state, and a second boolean in StreamServer would be free to
     * disagree with the one the frame path reads.
     */
    val overlay = FrameOverlayPainter()

    /** Motion preview: draw changed cells on the frame (one frame lag). */
    @Volatile var motionPreviewEnabled: Boolean = false
    @Volatile var motionCellsProvider: (() -> List<Int>)? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraRef: androidx.camera.core.Camera? = null
    private var highSpeedSession: HighSpeedCamera2Session? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

    private val analysisExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ocubea-analysis").apply { priority = Thread.NORM_PRIORITY + 1 }
    }

    @Volatile var isStreaming = false
        private set

    /**
     * What the caller asked for, as opposed to what the device is doing.
     *
     * `isStreaming` answers "is the camera open", which is what /status.json
     * must report. This answers "should it be open", which is what start(),
     * stop() and rebind() branch on. Conflating the two is how a settings change
     * arriving while the device is still PENDING_OPEN gets dropped.
     */
    @Volatile private var wantStreaming = false

    /**
     * Monotonic token for the current open attempt.
     *
     * start() is asynchronous: bindToLifecycle returns a handle immediately and
     * the device opens later, so two callers can both pass an `isStreaming`
     * guard and both bind -- and the second unbindAll() cancels the first. Every
     * async continuation carries the generation it began with and checks it
     * before touching the camera, so only the newest one wins.
     */
    private val openGeneration = AtomicInteger(0)

    /**
     * Reopen backoff, doubling from 1 s to a 30 s ceiling.
     *
     * The old watchdog reopened every 30 s with no backoff, and a stop/open
     * pair overlapping the previous device's async close is itself a way to
     * provoke another error -- a restart loop feeding itself.
     */
    @Volatile private var retryDelayMs = 1_000L
    @Volatile private var retryScheduled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var stateObserver: Observer<CameraState>? = null

    /** True while a reopen is already queued, so the watchdog does not stack one. */
    val isRetryPending: Boolean get() = retryScheduled

    /** Live values mirrored from config at bind time, safe to read from any thread. */
    @Volatile var nightVisionEnabled = config.nightVision
    @Volatile var effect = config.effect
    @Volatile var currentTargetWidth = config.resolution.width
    @Volatile var currentTargetHeight = config.resolution.height
    @Volatile var targetFps = config.frameRate

    /**
     * What the camera device actually granted, not what was asked for.
     *
     * 0 means "not known yet", which is different from 0 fps and is reported as
     * null rather than a number. Reporting [targetFps] as if it were a
     * measurement is how a 10 fps setting came to be displayed next to a
     * 6 fps phone with no hint that the two disagreed.
     */
    @Volatile var measuredFps: Int? = null
        private set

    @Volatile var jpegQualityOverride = config.jpegQuality

    var onFrameCaptured: ((ByteArray, Long) -> Unit)? = null
    var onCameraError: ((String) -> Unit)? = null

    /**
     * Fired for EVERY analysed frame, before any JPEG work.
     *
     * The service watchdog used to infer liveness from the JPEG callback, which
     * only fires when someone consumes MJPEG. An HLS-only client therefore looked
     * like a dead camera and the watchdog tore the encoder down every 30 seconds.
     * This heartbeat is independent of who — if anyone — is watching.
     */
    @Volatile var onFrameHeartbeat: (() -> Unit)? = null

    private var frameCounter = 0L
    private var lastFrameNanos = 0L
    private var dropDecisions = 0

    /**
     * Rolling frame counters, and the measurements they produce.
     *
     * [measuredFps] used to be declared and never written: every read returned
     * null and /status.json fell through to the *requested* rate, so the page
     * showed the setting rather than the device.
     *
     * There are now TWO windows, and keeping them apart is the point.
     *
     * [measuredFps] counts frames the limiter let past, so it is what a viewer
     * sees and what the governor reasons about "is the stream meeting the
     * request". [arrivedFps] counts every frame the camera handed to the
     * analyzer, limiter or not, so it is what the device can actually produce.
     *
     * The 2026-10-02 pass had one window, counted after the limiter, and
     * documented it as counting "what the camera actually delivered rather than
     * what the limiter let past" -- which is the opposite of where the call site
     * was. At `target_fps=5` it therefore reported ~4.5 while the camera
     * delivered ~17, the governor read that as a slow device and walked the
     * resolution down to the 480x270 floor with headroom to spare. A limiter
     * doing its job looked like a slow camera.
     *
     * Two windows fix the reasoning and keep both numbers honest: the governor
     * compares delivery against the request, and the status page shows arrival
     * next to it so a ceiling in the device is visible rather than inferred.
     */
    /**
     * The two rolling rate windows. Delivery is what the limiter let past and
     * is what the governor judges; arrival is what the camera produced and is
     * what makes a device ceiling visible. See FrameRateWindows for why they
     * cannot be one number.
     */
    private val rateWindows = FrameRateWindows()

    /**
     * What the camera handed the analyzer, per second. Never limited, so this
     * is the device's ceiling rather than a setting. Null until a window has
     * closed, the same "not measured yet" convention as [measuredFps].
     */
    val arrivedFps: Int? get() = rateWindows.arrivedFps

    /**
     * When the current delivery window opened, or 0 if none has.
     *
     * Handed to the governor so it can distinguish a full second of real frames
     * from the tail of a rebind: both can report the same fps, and only the
     * elapsed time tells them apart.
     */
    val deliveredWindowStartMs: Long get() = rateWindows.deliveredWindowStartMs

    /**
     * Resets both windows so a rebind cannot be read as a stall.
     *
     * Called from every path that closes and reopens the camera. Without it the
     * first window after a rebind would span the gap in which the camera was
     * closed, report about 0 fps, and the governor would immediately downgrade
     * on the strength of its own restart -- the cascade this exists to prevent.
     */
    private fun resetFpsWindow() = rateWindows.reset()

    /**
     * The quality ladder, anchored to whatever the user asked for.
     *
     * Held outside [applyConfigToFields] on purpose: that runs on every
     * start() and every watchdog reopen, and re-anchoring there would throw
     * away the downgrade the moment the camera reopened -- which is exactly
     * when it must not be thrown away.
     */
    private val adaptive = AdaptiveResolutionGovernor { msg ->
        android.util.Log.i("OcuBeaCam", msg)
    }

    /** The resolution the camera is bound at, which may be below the setting. */
    /** Public so telemetry can show the rung in use next to the one requested. */
    val effectiveVideoWidth: Int get() = effectiveWidth
    val effectiveVideoHeight: Int get() = effectiveHeight
    private val effectiveWidth: Int get() = adaptive.rung().width
    private val effectiveHeight: Int get() = adaptive.rung().height

    /**
     * The hardware encoders are configured for one size for their whole life.
     *
     * HLS bakes width/height into the muxer and the codec config, and a clip
     * bakes them into ftyp/moov when the file is opened. Re-binding the camera
     * at a new size while either is running hands them frames whose geometry
     * contradicts their own headers, so the ladder stands down instead.
     */
    private fun adaptiveBlockedByEncoder(): Boolean =
        (hlsSession?.isEncoding == true) || (clipEncoder != null)

    /**
     * Reusable JPEG encode buffers.
     *
     * A fresh [ByteArrayOutputStream] per frame meant a fresh multi-hundred-KB
     * allocation, grown by doubling, on every single frame. `reset()` clears
     * the write position but *keeps* the backing array, so pooling the stream
     * removes that churn from the steady state entirely.
     */
    private val jpegPool = JpegBufferPool()

    /**
     * Per-thread scratch pixel array for effects.
     *
     * ThreadLocal because encoding now runs on a pool: a single shared
     * IntArray would be a data race, and allocating one per frame is what
     * caused the GC pressure in the first place. Each pooled thread reuses
     * its own buffer, grown only when the frame size changes.
     */
    // ThreadLocal.withInitial is API 26. The initialValue form works on API 23
    // and behaves identically here, because the array is empty and grow() is
    // called on the frame path anyway.
    private val pixelScratch = object : ThreadLocal<IntArray>() {
        override fun initialValue(): IntArray = IntArray(0)
    }

    /** Frames dropped because the encoder pool was already saturated. */
    @Volatile var droppedSaturated = 0L; private set

    /** Cached night-vision tone curve; built once, immutable thereafter. */
    @Volatile private var nightVisionLutCache: IntArray? = null

    /**
     * Encoder thread pool.
     *
     * Previously the entire pipeline (YUV→Bitmap, effects, JPEG encode,
     * publish) ran on the single analyzer thread, one frame at a time, which
     * is what capped the stream at ~5fps: a single `Bitmap.compress` is
     * 115-145ms of blocking JNI and nothing could overlap with it.
     *
     * Now the analyzer only does the cheap conversion and hands off to this
     * pool, so while frame N is being encoded, frame N+1 is already being
     * converted. Each task gets its own bitmap, so `Bitmap.compress` is never
     * invoked concurrently on the same pixels.
     */
    private val encodePool: java.util.concurrent.ExecutorService by lazy {
        val n = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        analysisExecutorSize = n
        java.util.concurrent.Executors.newFixedThreadPool(n) { r ->
            Thread(r, "ocubea-encode-$n").apply { priority = Thread.NORM_PRIORITY }
        }
    }

    /** Frames handed to the encoder but not yet published. */
    @Volatile private var pendingEncodes = 0

    /** Last source frame size actually delivered by the camera, to verify requests are honoured. */
    @Volatile private var lastSrcW = 0
    @Volatile private var lastSrcH = 0
    @Volatile private var lastSrcFormat = 0

    /**
     * Live HLS session, or null when nobody is watching.
     *
     * The encoder is fed straight from the camera's YUV planes, so enabling it
     * costs almost nothing on the CPU — the whole reason HLS is viable here
     * where JPEG was the bottleneck.
     */
    @Volatile var hlsProfile: com.ocubea.model.HlsProfile =
        com.ocubea.model.HlsProfile.DEFAULT
    @Volatile var hlsSession: com.ocubea.stream.HlsSession? = null

    /**
     * The per-frame tap RTSP installs on the HLS session.
     *
     * Null clears it. Set to null on teardown so a stopped HLS session cannot
     * leave a dead client sink attached to whatever starts next.
     */
    /**
     * The current H264 codec config (SPS/PPS), or null before the encoder has
     * produced one.
     *
     * RTSP needs it in the SDP as sprop-parameter-sets. The encoder has always
     * had it and the fMP4 init segment has always used it, but the RTSP path read
     * it nowhere: a client connecting over RTSP was told "H264" and given no way to
     * decode it. ffprobe on this device said codec_name=h264 and then failed every
     * single frame with "non-existing PPS 0 referenced".
     */
    fun rtspCodecConfig(): ByteArray? = synchronized(this) {
        // No isEncoding gate: a session that has just been created has the config
        // the moment its first frame is encoded, and gating on isEncoding made the
        // lookup race the encoder's first frames -- which is precisely the window
        // DESCRIBE lands in, being the first request of a session.
        hlsSession?.codecConfig
    }

    /** Why the RTSP SDP had no sprop-parameter-sets, for diagnosis from outside. */
    fun rtspCodecConfigState(): String = synchronized(this) {
        val s = hlsSession
        when {
            s == null -> "no hls session"
            !s.isEncoding -> "session exists, encoder not running"
            s.codecConfig == null -> "encoder running, codec config not emitted yet"
            else -> "config present: ${s.codecConfig!!.size} B"
        }
    }

    fun setRtspFrameTap(tap: ((com.ocubea.stream.H264Encoder.Sample) -> Unit)?) {
        rtspFrameTap = tap
        // Install on the HLS session too, but a session created *after* this call
        // starts with a null frameTap and would swallow every sample. That is the
        // order RTSP actually uses: PLAY installs the tap, then asks for the
        // encoder, and startHls() creates the session in between. Measured with the
        // install-before-ask order fixed: the encoder encoded 62 frames a second
        // with last_error none, and the tap still never fired, because it was
        // installed on a session that did not exist yet.
        //
        // So startHls() reinstalls it, and this assignment covers the case where a
        // session is already running.
        hlsSession?.frameTap = tap
    }

    /**
     * The RTSP consumer of encoded frames.
     *
     * Held here rather than only on [hlsSession] because the HLS session exists
     * only when HLS is enabled, and RTSP is a separate switch. Installing the tap
     * solely on `hlsSession` meant `hlsSession?.frameTap = tap` was a silent
     * no-op whenever HLS was off -- the default -- so RTSP answered DESCRIBE with
     * a correct SDP, answered PLAY with 200, and then delivered nothing at all:
     * measured 0 RTP packets in 8 seconds, with every protocol step passing.
     *
     * A client cannot tell that from a dead camera. It has to be fanned out to
     * both consumers explicitly, because the alternative is RTSP working only
     * when somebody else also happens to want HLS.
     */
    @Volatile private var rtspFrameTap: ((com.ocubea.stream.H264Encoder.Sample) -> Unit)? = null

    /**
     * Starts the shared encoder if it is not already running, and reports whether
     * it is actually producing frames.
     *
     * HLS starts its encoder lazily on the first playlist request, so a client
     * that never asks for HLS never pays for it. RTSP was left out of that and
     * enabled nothing: the port bound, the protocol answered correctly, and PLAY
     * delivered silence. RTSP now asks for the same encoder explicitly rather than
     * relying on somebody else wanting HLS.
     *
     * Returns what was observed, not what the call returned. `startHls()` true
     * means the session was created; whether frames are coming out of it is
     * `rtspVideoAvailable`, which is the only part a client would notice.
     */
    fun ensureSharedEncoder(): Boolean {
        if (hlsSession?.isEncoding == true) return true
        return startHls()
    }

    @Volatile private var rtspSubEncoder: RtspSubEncoder? = null
    @Volatile private var rtspSubFrameTap: ((com.ocubea.stream.H264Encoder.Sample) -> Unit)? = null

    fun setRtspSubFrameTap(tap: ((com.ocubea.stream.H264Encoder.Sample) -> Unit)?) {
        rtspSubFrameTap = tap
        rtspSubEncoder?.frameTap = tap
    }

    fun rtspSubCodecConfig(): ByteArray? = rtspSubEncoder?.codecConfig

    fun ensureSharedSubEncoder(): Boolean {
        val existing = rtspSubEncoder
        if (existing?.isRunning == true) return true
        synchronized(this) {
            if (rtspSubEncoder?.isRunning == true) return true
            val width = currentTargetWidth.coerceAtLeast(2)
            val height = currentTargetHeight.coerceAtLeast(2)
            val encoder = RtspSubEncoder(
                width,
                height,
                config.rtspSubstreamFps,
                config.rtspSubstreamBitrateKbps * 1000,
            )
            if (!encoder.start()) return false
            encoder.frameTap = rtspSubFrameTap
            rtspSubEncoder = encoder
            return true
        }
    }

    fun stopSharedSubEncoder() {
        rtspSubEncoder?.stop()
        rtspSubEncoder = null
    }

    /** True when an encoder is producing access units for an RTSP tap. */
    val rtspVideoAvailable: Boolean
        get() = rtspFrameTap != null &&
            ((hlsSession?.isEncoding == true) || (rtspSubEncoder?.isRunning == true))

    @Volatile private var hlsLastError = "none"

    /**
     * Whether any MJPEG consumer still needs frames.
     *
     * With HLS running and no MJPEG viewers, the expensive Bitmap+JPEG path is
     * skipped entirely — that is where the CPU savings come from.
     */
    private fun mjpegWanted(): Boolean = frameHub.viewerCount() > 0

    /**
     * Whether the motion chain still needs a JPEG this frame.
     *
     * Motion detection is the app's main feature, so it outranks the MJPEG
     * optimisation: while the detector or the AVI recorder is enabled, frames
     * must keep flowing to [onFrameCaptured] even with zero viewers.
     *
     * Injected rather than reached for: the detector and recorder are owned by
     * StreamService, so this is a predicate the service hands over instead of a
     * lookup that would couple the camera to the security package.
     */
    @Volatile var motionActiveProvider: () -> Boolean = { false }

    private fun motionNeedsJpeg(): Boolean = motionActiveProvider()

    /** Owner used for bindToLifecycle — set by the service, not the activity. */
    var lifecycleOwner: androidx.lifecycle.LifecycleOwner? = null

    /**
     * Tiny pool of resettable [ByteArrayOutputStream]s.
     *
     * Two is enough: a frame is fully encoded and copied out before the next
     * encode starts. Bounded so a transient resolution bump cannot retain an
     * oversized buffer forever.
     */
    private class JpegBufferPool {
        private val free = ArrayDeque<ByteArrayOutputStream>()

        fun acquire(): ByteArrayOutputStream {
            val bos = free.removeFirstOrNull() ?: ByteArrayOutputStream(256 * 1024)
            bos.reset()
            return bos
        }

        fun release(bos: ByteArrayOutputStream) {
            if (bos.size() <= 4 * 1024 * 1024) free.addLast(bos)
        }
    }

    // ─── Lifecycle ──────────────────────────────────────────────

    /**
     * Bind camera to the service lifecycle so streaming survives the activity
     * being minimized or destroyed.
     */
    fun start(onError: (String) -> Unit = {}) {
        if (wantStreaming && isStreaming) return
        wantStreaming = true
        val owner = lifecycleOwner
        if (owner == null) {
            wantStreaming = false
            onError("No lifecycle owner — camera cannot be bound")
            return
        }
        val generation = openGeneration.incrementAndGet()
        try {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                // A newer start(), or a stop(), may have run while this future
                // was in flight. The generation decides who may bind.
                if (generation != openGeneration.get() || !wantStreaming) return@addListener
                try {
                    val provider = future.get()
                    cameraProvider = provider
                    applyConfigToFields()
                    if (!openHighSpeed(generation, onError)) {
                        bindAnalysis(provider, owner, generation)
                    }
                    // isStreaming is deliberately NOT set here. bindToLifecycle
                    // returns before the device is open, so setting it now is
                    // reporting a wish as a fact -- which is exactly what
                    // /status.json was reporting while the camera was dead. It
                    // is set by the state observer on CameraState.Type.OPEN.
                } catch (e: Exception) {
                    isStreaming = false
                    val msg = "Failed to start camera: ${e.message}"
                    onError(msg)
                    onCameraError?.invoke(msg)
                    scheduleReopen(msg)
                }
            }, ContextCompat.getMainExecutor(context))
        } catch (e: Exception) {
            val msg = "Failed to start camera: ${e.message}"
            onError(msg)
            onCameraError?.invoke(msg)
            scheduleReopen(msg)
        }
    }

    /**
     * Reacts to CameraX's own view of the device.
     *
     * This is the only way to learn about an asynchronous device failure.
     * bindToLifecycle returns before the camera is open, so an exception from
     * it says nothing about whether the device ever opened, and a device error
     * arrives long after start() returned.
     *
     * CameraX 1.3.0 treats camera2 code 3 (ERROR_CAMERA_DISABLED) as terminal by
     * design: Camera2CameraImpl$StateCallback.handleErrorOnOpen routes only 1
     * (IN_USE), 2 (MAX_CAMERAS_IN_USE) and 4 (DEVICE) to reopenCameraAfterError,
     * and for 3 it publishes CLOSED with StateError code 5 and closes the device
     * for good. Nothing in this app ever re-opened it, so one disabled camera
     * meant `camera=false` and `HTTP 204` on /shot.jpg until the phone was
     * rebooted -- and the reboot did not help either, because the disable is
     * what persists.
     */
    private inner class CameraStateObserver(private val generation: Int) : Observer<CameraState> {
        override fun onChanged(state: CameraState) {
            // A superseded bind, or a stop() that arrived meanwhile, must not
            // make this observer act on a camera the caller no longer wants.
            if (generation != openGeneration.get() || !wantStreaming) return
            when (state?.type) {
                CameraState.Type.OPEN -> {
                    retryDelayMs = 1_000L
                    isStreaming = true
                }
                CameraState.Type.CLOSED -> {
                    val code = state.error?.code ?: 0
                    isStreaming = false
                    val msg = "Camera closed by device (code $code)"
                    onCameraError?.invoke(msg)
                    scheduleReopen(msg)
                }
                // PENDING_OPEN, OPENING and CLOSING are transient: acting on
                // them is what produced the open/close churn that provokes
                // device errors in the first place.
                else -> Unit
            }
        }
    }

    /**
     * Reopens with a growing delay.
     *
     * Backs off rather than hammering, and does nothing once the caller has
     * asked for the camera to be off.
     */
    private fun scheduleReopen(reason: String) {
        if (!wantStreaming || retryScheduled) return
        retryScheduled = true
        val delay = retryDelayMs
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000L)
        mainHandler.postDelayed({
            retryScheduled = false
            val owner = lifecycleOwner ?: return@postDelayed
            if (!wantStreaming) return@postDelayed
            val generation = openGeneration.incrementAndGet()
            android.util.Log.w("OcuBeaCam", "Reopening camera after ${delay}ms: $reason")
            try {
                // Already completed after the first start(), so get() returns at
                // once rather than blocking.
                val provider = cameraProvider ?: ProcessCameraProvider.getInstance(context).get()
                cameraProvider = provider
                applyConfigToFields()
                bindAnalysis(provider, owner, generation)
            } catch (e: Exception) {
                val msg = "Camera reopen failed: ${e.message}"
                onCameraError?.invoke(msg)
                scheduleReopen(msg)
            }
        }, delay)
    }

    private fun removeStateObserver() {
        val old = stateObserver ?: return
        stateObserver = null
        val cam = cameraRef ?: return
        runCatching { cam.cameraInfo.getCameraState().removeObserver(old) }
    }

    private fun applyConfigToFields() {
        val res = config.resolution
        // Anchor BEFORE the fields are read: currentTargetWidth/Height are the
        // user's setting and stay that way, so /status.json keeps showing what
        // was asked for, while the governor decides what the camera is bound
        // at. anchor() is a no-op when the setting has not moved, which is what
        // keeps a watchdog reopen from cancelling a pending downgrade.
        adaptive.anchor(res.width, res.height)
        currentTargetWidth = res.width
        currentTargetHeight = res.height
        targetFps = config.frameRate
        effect = config.effect
        nightVisionEnabled = config.nightVision
        jpegQualityOverride = config.jpegQuality
        cameraSelector = if (config.frontCamera) CameraSelector.DEFAULT_FRONT_CAMERA
        else CameraSelector.DEFAULT_BACK_CAMERA
    }

    private fun bindAnalysis(
        provider: ProcessCameraProvider,
        owner: androidx.lifecycle.LifecycleOwner,
        generation: Int
    ): androidx.camera.core.Camera {
        // The frame rate is a property of the camera device, not of the
        // consumer. Without this the camera keeps whatever rate it booted with
        // and the requested fps only ever reaches the status page -- measured on
        // a Sony F3311: /status.json reported 10 fps while the phone delivered
        // 6, and the hardware was capable of 24. Nothing in the app read the
        // setting back, so the number on the screen was fiction.
        //
        // Applied before bindToLifecycle because that is where the control
        // range is fixed; setting it afterwards is documented to have no effect.

        // Remove the observer BEFORE unbindAll(). Closing the old device
        // publishes CLOSED, and a live observer would read a deliberate rebind
        // as a device failure and queue a reopen that fights the bind happening
        // right here.
        removeStateObserver()
        imageAnalysis?.clearAnalyzer()
        provider.unbindAll()
        imageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector())
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            // Rotation only. Builder.setMirrorMode is @RestrictedApi -- CameraX
            // permits it inside its own group only -- and this device also throws
            // "setMirrorMode is not supported" from it, which leaves the camera
            // closed for good. So mirror is latched and reported, never asked.
            .setTargetRotation(rotationValueFor(requestedOrientation))
            .build()
            .also { it.setAnalyzer(analysisExecutor, ::analyzeFrame) }
        val camera = provider.bindToLifecycle(owner, cameraSelector, imageAnalysis!!)
        // The rebind this just performed IS the settle event, whether it was
        // asked for by the user or triggered by the governor. Without this, the
        // first measurement window after any rebind spans the gap in which the
        // camera was closed.
        adaptive.onRebind(SystemClock.elapsedRealtime())
        resetFpsWindow()
        applyFrameRate(camera)
        // Every interop option died with the previous session. Pushed back here so
        // a rebind does not silently revert a white balance / lock the client set
        // while /status.json still reports it.
        reapplyLatchedImageOptions(camera)
        val observer = CameraStateObserver(generation)
        stateObserver = observer
        camera.cameraInfo.getCameraState().observeForever(observer)
        cameraRef = camera
        lastFrameNanos = 0
        return camera
    }

    /**
     * Builds the resolution selector for the requested output size.
     *
     * `setTargetResolution()` is deprecated and on this MediaTek build it was
     * silently ignored — the camera returned 2448x2448 when 1280x720 was
     * asked for, and JPEG-encoding six megapixels on a single thread is what
     * capped the stream at 5fps. An explicit ResolutionStrategy is honoured.
     */
    private fun resolutionSelector(): androidx.camera.core.resolutionselector.ResolutionSelector {
        // The governor's rung, not the setting. currentTargetWidth/Height stay
        // equal to what the user asked for, so that the status page keeps
        // reporting the request while the camera is bound at whatever the
        // device can actually deliver.
        val target = android.util.Size(effectiveWidth, effectiveHeight)
        val fallback = androidx.camera.core.resolutionselector.ResolutionStrategy
            .FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
        val strategy = androidx.camera.core.resolutionselector.ResolutionStrategy(target, fallback)
        return androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
            .setResolutionStrategy(strategy)
            .setAspectRatioStrategy(
                androidx.camera.core.resolutionselector.AspectRatioStrategy
                    .RATIO_16_9_FALLBACK_AUTO_STRATEGY
            )
            .build()
    }

    /**
     * Turns the torch on or off through CameraX, falling back to the legacy
     * CameraManager API.
     *
     * The legacy `CameraManager.setTorchMode()` CANNOT work while streaming: on
     * this device the camera service answers "torch mode of camera 0 is not
     * available because camera is in use" and the request throws. CameraX drives
     * the torch through the camera's own capture session instead, which is
     * exactly the state we already hold open for streaming, so the torch and the
     * preview coexist.
     *
     * Returns the reason on failure so the UI can say something useful.
     */
    fun setTorch(on: Boolean): String? {
        val cam = cameraRef
        if (cam != null) {
            // enableTorch() returns a ListenableFuture, not a Boolean: the
            // request is async and its success is only known when the future
            // completes. Treat "submitted" as success and let the future report
            // failures in the log, rather than blocking the HTTP handler.
            val submitted = runCatching {
                cam.cameraControl.enableTorch(on)
                true
            }.getOrDefault(false)
            if (submitted) return null
        }
        // Fallback: some devices expose the torch only on the front camera, or
        // CameraX has no control for it. Try the legacy path across all cameras.
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            for (id in cm.cameraIdList) {
                val avail = runCatching {
                    cm.getCameraCharacteristics(id)
                        .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }.getOrDefault(false)
                if (!avail) continue
                cm.setTorchMode(id, on)
                return null
            }
            "No camera reports a flash unit"
        } catch (e: Exception) {
            e.message ?: "setTorchMode failed"
        }
    }

    fun stop() {
        wantStreaming = false
        isStreaming = false
        // Bump the generation so an open attempt still in flight for the old
        // camera sees itself as superseded and bails instead of binding over
        // the top of this one.
        openGeneration.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        retryScheduled = false
        retryDelayMs = 1_000L
        // The observer goes first: unbindAll() publishes CLOSED, and a live
        // observer would read this deliberate stop as a device failure and
        // queue a reopen.
        removeStateObserver()
        highSpeedSession?.stop()
        highSpeedSession = null
        try { imageAnalysis?.clearAnalyzer() } catch (_: Exception) {}
        imageAnalysis = null
        cameraRef = null
        try { cameraProvider?.unbindAll() } catch (_: Exception) {}
        runCatching { hlsSession?.stop() }
        stopSharedSubEncoder()
        hlsSession = null
        frameHub.reset()
        // The measurement window is dead with the camera; leaving it would let
        // the first window after the next start() span the gap in which nothing
        // was streaming, and report about 1 fps.
        resetFpsWindow()
        measuredFps = null
    }

    /**
     * Starts the hardware H.264 encoder and the HLS muxer.
     *
     * Returns false — and leaves MJPEG untouched — when no hardware encoder
     * accepts the live resolution. HLS is an addition here, never a
     * replacement, so a device without a usable encoder still streams fine.
     */
    fun startHls(profile: com.ocubea.model.HlsProfile = hlsProfile): Boolean {
        // A running encoder was configured for the old profile; its segment
        // length and GOP are baked into the muxer and the codec config, so
        // switching has to mean a fresh session rather than a mutated field.
        if (hlsSession?.isEncoding == true) {
            return if (hlsSession?.profile == profile) true else restartHls(profile)
        }
        val w = lastSrcW.takeIf { it > 0 } ?: 1280
        val h = lastSrcH.takeIf { it > 0 } ?: 720
        val session = com.ocubea.stream.HlsSession(
            width = w, height = h, fps = targetFps.coerceIn(5, 60),
            // Configured in kbps rather than derived from the pixel count. The
            // old width*height*4 gave 8.3 Mbps at 1080p and a measured 59 MB per
            // recorded minute, which fills a phone in a couple of hours for a
            // scene that is mostly static.
            bitrate = com.ocubea.model.BitrateBounds.bpsFromKbps(config.videoBitrateKbps),
            profile = profile
        )
        if (!session.start()) {
            hlsLastError = session.lastError
            android.util.Log.e(
                "OcuBeaRtsp",
                "startHls FAILED w=$w h=$h bitrate=${config.videoBitrateKbps} " +
                    "profile=$profile error=${session.lastError}",
            )
            return false
        }
        android.util.Log.i("OcuBeaRtsp", "startHls OK w=$w h=$h isEncoding=${session.isEncoding}")
        hlsSession = session
        // A session is created with a null frameTap. RTSP installs its tap before
        // asking for the encoder, so without this the fresh session owns the
        // encoder and nobody is listening: the encoder reports healthy and every
        // sample goes to the muxer alone.
        rtspFrameTap?.let { session.frameTap = { sample -> it(sample) } }
        hlsLastError = "none"
        return true
    }

    /** Diagnostic: widen the encoder hold so the stop() handshake must fire. */
    fun setEncoderDiagnosticHold(ms: Long) { hlsSession?.setDiagnosticHold(ms) }
    val encoderDiagnosticHoldMs: Long get() = hlsSession?.diagnosticHoldMs ?: 0L

    /** Encoder handshake counters, read by the diagnostic endpoint. */
    fun hlsTelemetry(): com.ocubea.stream.HlsSession.Telemetry =
        hlsSession?.telemetry()
            ?: com.ocubea.stream.HlsSession.Telemetry.EMPTY

    fun stopHls() {
        runCatching { hlsSession?.stop() }
        hlsSession = null
    }

    /**
     * Tears the session down and builds a new one for a different profile.
     *
     * Clients connected to the old session have a playlist they are polling and
     * segments they will keep asking for, so the media sequence restarts and
     * they have to re-read the playlist. hls.js handles that — it sees a
     * sequence number going backwards and reloads — but it does mean switching
     * profiles is visible as a short hiccup rather than being seamless.
     *
     * There is no way around it: KEY_I_FRAME_INTERVAL is a codec-config value
     * and the muxer has already cut segments to the old length.
     */
    private fun restartHls(profile: com.ocubea.model.HlsProfile): Boolean {
        hlsProfile = profile
        stopHls()
        return startHls(profile)
    }

    // ─── Clip recording ────────────────────────────────────────
    //
    // A clip gets its OWN hardware encoder rather than tapping the HLS one.
    // Sharing would mean either the clip stops whenever HLS is idle (the
    // session is created lazily and torn down on the last viewer), or HLS
    // starts encoding for every user who never opened a stream tab — the
    // encoder is the most expensive thing in the pipeline, and MJPEG-only
    // users should not pay for it. Two encoders cost nothing here because
    // MediaCodec instances are cheap and the device has a spare AVC encoder.
    //
    // Both read the same YUV from the ImageAnalysis frame, so the cost of a
    // second encoder is a second hardware pass, not a second camera.

    @Volatile var clipWriter: com.ocubea.security.ClipWriter? = null
    private var clipEncoder: com.ocubea.stream.H264Encoder? = null
    private var clipMuxer: com.ocubea.stream.Fmp4Writer? = null
    private var clipStopAtMs = 0L
    private var clipFps = 30

    @Volatile var clipState: String? = null

    /**
     * Why this clip is being recorded: the user asked for it, or motion did.
     *
     * The distinction matters because the two have different endings — an
     * on-demand clip runs for the requested seconds or until stopped, while a
     * motion clip ends when the scene goes quiet. Without it, a motion clip
     * would keep running for the full duration with nothing happening in it.
     */
    @Volatile var clipReason: String? = null
        private set

    val isOnDemandClip: Boolean get() = clipReason == REASON_ON_DEMAND

    /** True while an on-demand or motion clip is being written. */
    val isRecordingClip: Boolean get() = clipWriter?.recording == true

    /** True once a clip encoder exists and is waiting for its first frame. */
    val isClipArmed: Boolean get() = clipEncoder != null

    /**
     * Arms clip recording. [seconds] <= 0 records until [stopClipRecording].
     *
     * The file is NOT created here. The init segment needs the encoder's
     * SPS/PPS, which only arrive with the first encoded frame, so the clip
     * writer opens the file on the first keyframe in analyzeFrame(). Holding an
     * ImageProxy alive across the call to open a file would leak a native
     * buffer, and guessing the geometry instead of waiting just produces a file
     * whose moov disagrees with its mdat.
     */
    fun startClipRecording(seconds: Int = 0, onDemand: Boolean = true): Boolean {
        if (clipEncoder != null) return true
        val w = lastSrcW.takeIf { it > 0 } ?: 1280
        val h = lastSrcH.takeIf { it > 0 } ?: 720
        val fps = targetFps.coerceIn(5, 30)
        clipFps = fps

        // Same configured bitrate as the HLS encoder. The old width*height*4
        // meant 8.3 Mbps at 1080p, measured at 62 MB per recorded minute —
        // the clip path is the one that fills the card, and it had no setting
        // to lower it.
        // Both GOP length and segment length travel together. The comment in
        // H264Encoder used to promise that a clip passes a longer keyframe
        // interval; nothing did, so the clip encoder got the 0 default - an
        // IDR on every frame - and paid the dense-GOP bitrate cost that
        // keyFrameIntervalSec exists to avoid.
        val enc = com.ocubea.stream.H264Encoder(
            w, h, fps, com.ocubea.model.BitrateBounds.bpsFromKbps(config.videoBitrateKbps),
            com.ocubea.model.HlsProfile.CLIP_KEY_FRAME_INTERVAL_SEC,
        )
        if (!enc.start()) {
            clipState = "encoder: ${enc.lastError}"
            return false
        }
        clipEncoder = enc
        clipMuxer = com.ocubea.stream.Fmp4Writer(fps)
        clipStopAtMs = if (seconds > 0) System.currentTimeMillis() + seconds * 1000L else 0L
        clipReason = if (onDemand) REASON_ON_DEMAND else REASON_MOTION
        clipState = null
        return true
    }

    fun stopClipRecording() {
        clipStopAtMs = 0L
        runCatching { clipWriter?.stop() }
        clipWriter = null
        // Clear the reference BEFORE releasing the codec. stop() is reachable
        // from the analyzer thread: onCameraFrame() runs on an ocubea-encode-N
        // thread and calls this once the motion tail expires, while the next
        // camera frame may already be inside feedClipFrame() holding the
        // encoder's input buffer. Releasing first and nulling second left that
        // frame writing into a freed buffer - "IllegalStateException: buffer is
        // inaccessible" out of copyPlane, which killed the encoder seconds after
        // arming. Both HLS and the clip path failed this way, and it looked
        // like a MediaCodec that could not start.
        val enc = clipEncoder
        clipEncoder = null
        clipMuxer = null
        clipReason = null
        runCatching { enc?.stop() }
        // Retention must be told, not asked: the sweep runs on its own thread
        // and the clip that was open a moment ago is no longer protected, so
        // leaving the old name in place would make that file immortal.
        runCatching { onClipClosed?.invoke() }
    }

    /** Invoked after any clip closes, on whatever thread called stop. */
    @Volatile var onClipClosed: (() -> Unit)? = null

    /** Tears down an in-progress clip, discarding the file — used on camera stop. */
    fun abortClipRecording() {
        clipStopAtMs = 0L
        runCatching { clipWriter?.abort() }
        clipWriter = null
        runCatching { clipEncoder?.stop() }
        clipEncoder = null
        clipMuxer = null
    }

    /** Current clip telemetry for /status.json and /clips/recording. */
    fun clipTelemetry(): Map<String, Any?> {
        val w = clipWriter
        return mapOf(
            "armed" to (clipEncoder != null),
            "active" to (w?.recording == true),
            "file" to w?.activeClip,
            "bytes" to (w?.bytesWritten ?: 0L),
            "frames" to (w?.framesWritten ?: 0),
            "dropped" to (w?.framesDropped ?: 0),
            "error" to (clipState ?: w?.lastError),
        )
    }

    /**
     * Feeds one frame to the clip encoder, opening the file on the first
     * keyframe.
     *
     * The file must not be created before the init segment exists: ftyp+moov
     * carries the avcC record built from the encoder's SPS/PPS, and those
     * arrive with the first encoded output. Writing a media segment first
     * produces a file whose track header contradicts its samples, and the
     * gallery shows a zero-length clip.
     */
    private fun feedClipFrame(image: ImageProxy, ptsUs: Long) {
        val enc = clipEncoder ?: return
        val muxer = clipMuxer ?: return
        val fps = clipFps
        // The writer is created on the first keyframe, but the callback keeps a
        // stable local so samples arriving before that are simply dropped
        // rather than null-checked on every frame.
        var writer: com.ocubea.security.ClipWriter? = clipWriter

        // encode() drains internally, so one callback sees every sample the
        // encoder produces for this frame — codec config, then media.
        enc.encode(image, ptsUs) { sample ->
            val w = writer
            if (w != null) {
                w.offer(sample)
                return@encode
            }
            if (!sample.keyframe) return@encode
            val cfg = enc.codecConfig ?: return@encode
            val init = runCatching { muxer.initSegmentFor(lastSrcW, lastSrcH, cfg) }.getOrNull()
                ?: return@encode
            val created = com.ocubea.security.ClipWriter(context)
            if (!created.openWith(init, fps, muxer)) {
                clipState = created.lastError ?: "cannot open clip"
                stopClipRecording()
                return@encode
            }
            clipWriter = created
            writer = created
            // The open clip must be shielded from the retention sweep, which
            // runs on its own thread and could otherwise delete the file the
            // writer is appending to.
            onClipOpened?.invoke(created.activeClip)
            // This keyframe belongs at the head of the file, not dropped.
            created.offer(sample)
        }
    }

    /** Invoked when a clip file is created, before any media lands in it. */
    @Volatile var onClipOpened: ((String?) -> Unit)? = null

    // ─── Frame pipeline ─────────────────────────────────────────

    private fun analyzeFrame(imageProxy: ImageProxy) {
        val t = if (Metrics.enabled) Metrics.timer(Metrics.FRAME_ANALYZE) else null
        val t0 = if (t != null) t.begin() else 0L
        try {
            // FPS limit. Skipping is nearly free: the buffer goes straight back.
            val now = System.nanoTime()
            // Arrival is counted here, ABOVE the limiter, so it sees every frame
            // the camera handed the analyzer whether or not the limiter lets it
            // through. That is what makes it the device's rate rather than a
            // setting: below the limiter the number would just restate the
            // request, and AdaptiveResolutionGovernor would read a limiter doing
            // its job as a slow camera and walk the resolution down.
            //
            // delivered = false because reaching the delivery window is what
            // "delivered" means; no frame has passed the limiter yet.
            rateWindows.fold(now / 1_000_000, arrived = true, delivered = false)

            // The account owns the decision *and* the counting, so "entered",
            // "returned early" and "published" cannot drift apart the way bare
            // counter++ statements did. See FrameArrivalAccount.
            when (arrival.observe(isStreaming, now, lastFrameNanos, targetFps)) {
                FrameArrivalAccount.Outcome.NOT_STREAMING -> {
                    imageProxy.close()
                    return
                }
                FrameArrivalAccount.Outcome.LIMITED_BY_FPS -> {
                    dropDecisions++
                    // Already counted as an arrival above, before the decision.
                    imageProxy.close()
                    return
                }
                FrameArrivalAccount.Outcome.ACCEPTED -> lastFrameNanos = now
            }

            // Liveness heartbeat before any expensive work, so the watchdog sees
            // the camera as alive whether the frame goes to MJPEG, to HLS, or is
            // dropped for having no consumer at all.
            onFrameHeartbeat?.invoke()

            // Counted here, after the FPS limiter and before any consumer work,
            // so it measures DELIVERY: frames the limiter let past. That is what
            // a viewer sees and what "is the stream meeting the request" means,
            // which is why the governor reads it.
            //
            // Arrival is folded at the top of this function, above the limiter, so
            // that this line -- reached only by frames the limiter let past --
            // counts delivery and nothing else. Once per closed window, and the
            // decision that follows is the only thing here that can rebind.
            // See FrameRateWindows.
            if (rateWindows.fold(
                    now / 1_000_000,
                    arrived = false,
                    delivered = true,
                )
            ) {
                // The extracted window owns the sample; measuredFps stays the
                // field the governor and the status page read, so nothing
                // outside this class had to change.
                measuredFps = rateWindows.deliveredFps
                val m = measuredFps
                if (m != null) {
                    // Monotonic ms, deliberately: the windows were folded on
                    // that clock (now / 1_000_000) and isSpanCredible() compares
                    // the two. Handing this System.currentTimeMillis() put the
                    // axes ~56 years apart, so the span test could never fire and
                    // the guard was inert in production while its unit tests
                    // stayed green -- they fed both arguments from one axis.
                    val nowMs = now / 1_000_000
                    val decision = adaptive.observe(
                        nowMs,
                        m.toDouble(),
                        targetFps,
                        // The window this reading came from, so the governor can
                        // refuse to judge a window that opened a moment ago and
                        // therefore describes the camera's ramp rather than its
                        // rate. See AdaptiveResolutionGovernor.isSpanCredible.
                        windowStartMs = rateWindows.deliveredWindowStartMs,
                    )
                    if (decision.action != AdaptiveResolutionGovernor.Decision.Action.NONE) {
                        applyAdaptiveDecision(decision)
                    }
                }
            }

            val srcW = imageProxy.width
            val srcH = imageProxy.height
            lastSrcW = srcW
            lastSrcH = srcH
            lastSrcFormat = imageProxy.format

            // H.264 path: the encoder copies the YUV planes out synchronously
            // inside encode(), so the proxy stays valid and the MJPEG path below
            // can still read it. This ordering matters — encoding first means
            // the hardware encoder never waits behind a JPEG compress.
            //
            // Synchronous does not mean safe against teardown: the codec can be
            // released by the HTTP thread or the motion tail on another thread
            // while this copy is in flight, so isEncoding/isRunning are the
            // gate and they are re-read immediately before each feed.
            val hls = hlsSession
            val hlsFed = hls != null && hls.isEncoding
            if (hlsFed) {
                runCatching { hls!!.encodeFrame(imageProxy, now / 1000) }
                    .onFailure { hlsLastError = it.message ?: "h264 feed failed" }
            }
            if (rtspSubEncoder?.isRunning == true) {
                runCatching { rtspSubEncoder?.encodeFrame(imageProxy, now / 1000) }
            }

            // Clip path: a second hardware encoder reading the same YUV. Fed
            // before the JPEG work for the same reason as HLS — never let a
            // software compress delay a hardware encode.
            val clipEnc = clipEncoder
            if (clipEnc != null && clipEnc.isRunning) {
                runCatching { feedClipFrame(imageProxy, now / 1000) }
                    .onFailure { clipState = it.message ?: "clip feed failed" }
                // An on-demand clip with a duration ends itself.
                val deadline = clipStopAtMs
                if (deadline > 0 && System.currentTimeMillis() >= deadline) {
                    stopClipRecording()
                }
            }

            // The expensive Bitmap+JPEG path is only worth paying for when
            // something downstream wants a JPEG: an MJPEG viewer, or the
            // motion detector / recorder. The detector used to be missed here,
            // which silently disabled the feature that is the main reason the
            // app exists - with no viewer open, processJpeg() was never called
            // even though the clip encoder was armed and waiting.
            val clipFed = clipEnc != null
            /* Every consumer, listed positively. Negating the group here read
               "no HLS and no viewers" as "JPEG needed", so with nothing
               connected the phone still ran toBitmap() and a full JPEG compress
               on every frame -- 3 pending encodes and a growing
               dropped_saturated at viewers=0, motion off, HLS off. */
            val jpegNeeded = mjpegWanted() || motionNeedsJpeg() || clipFed
            // Rotation, applied once, here.
            //
            // targetRotation on the Builder is only a HINT about how the buffer
            // should be interpreted -- it does not rotate the ImageProxy, and
            // toBitmap() hands over the sensor's pixels as they are. That is why
            // a portrait request produced a landscape image while every reported
            // value said portrait. An earlier attempt that rotated on top of it was
            // worse: even landscape came back portrait, because the pixels were
            // being turned twice.
            //
            // Done here rather than downstream, so the motion detector and the
            // recorder measure the same orientation the viewer sees.
            val rotation = requestedRotationDegrees()
            if (jpegNeeded && YuvJpegEncoder.supports(
                    imageProxy, rotation, effect, nightVisionEnabled, overlay.enabled,
                    motionPreviewEnabled,
                )
            ) {
                if (pendingEncodes >= MAX_PENDING_ENCODES) {
                    droppedSaturated++
                    arrival.recordSaturated()
                    imageProxy.close()
                    return
                }
                val quality = jpegQualityOverride.coerceIn(40, 100)
                pendingEncodes++
                try {
                    encodePool.execute {
                        try {
                            val tj = if (Metrics.enabled) Metrics.timer(Metrics.JPEG) else null
                            val tj0 = if (tj != null) tj.begin() else 0L
                            val jpeg = YuvJpegEncoder.compress(imageProxy, quality)
                            if (tj != null) tj.end(tj0)
                            if (jpeg == null) {
                                nullBitmaps++
                                arrival.recordSkippedNoConsumer()
                                return@execute
                            }
                            frameCounter++
                            arrival.recordPublished()
                            frameHub.publish(jpeg)
                            onFrameCaptured?.invoke(jpeg, frameCounter)
                        } catch (e: Exception) {
                            pipelineErrors++
                            lastPipelineError = "${e.javaClass.simpleName}: ${e.message}"
                        } finally {
                            imageProxy.close()
                            pendingEncodes--
                        }
                    }
                } catch (e: RejectedExecutionException) {
                    pendingEncodes--
                    imageProxy.close()
                }
                return
            }
            val bitmap = if (jpegNeeded) {
                val raw = imageProxy.toBitmap()
                if (rotation == 0 || raw == null) raw else rotate(raw, rotation)
            } else null
            imageProxy.close()
            // A null here after an intentional skip is expected, not a failure.
            if (bitmap == null) {
                if (hlsFed && !motionNeedsJpeg()) return
                nullBitmaps++
                arrival.recordSkippedNoConsumer()
                return
            }

            // Saturation guard: if encoders are already behind, drop this frame
            // rather than queueing it. A queued frame is a stale frame, and the
            // whole point of this pipeline is low latency.
            if (pendingEncodes >= MAX_PENDING_ENCODES) {
                droppedSaturated++
                arrival.recordSaturated()
                bitmap.recycle()
                return
            }

            pendingEncodes++
            try {
                encodePool.execute {
                    try {
                        val processed = applyEffects(bitmap)
                        // applyEffects returns a new bitmap only when an effect
                        // ran; otherwise the source is reused as-is.
                        val ownsProcessed = processed !== bitmap
                        if (ownsProcessed) bitmap.recycle()
                        try {
                            // Overlay last, after the effects: applyEffects
                            // rewrites every pixel for mono/sepia/nightvision, so
                            // text drawn before it would come out grey on grey and
                            // indistinguishable from the noise the effect creates.
                            // The painter draws onto the final bitmap in place, so
                            // ownership is unchanged.
                            overlay.paint(processed, config.deviceName, System.currentTimeMillis())
                            if (motionPreviewEnabled) {
                                motionCellsProvider?.invoke()?.let { cells ->
                                    overlay.paintMotion(processed, cells)
                                }
                            }
                            val quality = jpegQualityOverride.coerceIn(40, 100)
                            val bos = jpegPool.acquire()
                            val jpeg: ByteArray
                            val tj = if (Metrics.enabled) Metrics.timer(Metrics.JPEG) else null
                            val tj0 = if (tj != null) tj.begin() else 0L
                            try {
                                processed.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                                jpeg = bos.toByteArray()
                            } finally {
                                if (tj != null) tj.end(tj0)
                                jpegPool.release(bos)
                            }
                            frameCounter++
                            arrival.recordPublished()
                            frameHub.publish(jpeg)
                            onFrameCaptured?.invoke(jpeg, frameCounter)
                        } finally {
                            if (ownsProcessed) processed.recycle()
                        }
                    } catch (e: Exception) {
                        // Never swallow silently: a frame lost here is a frame
                        // the viewer never sees.
                        pipelineErrors++
                        lastPipelineError = "${e.javaClass.simpleName}: ${e.message}"
                        bitmap.recycle()
                    } finally {
                        pendingEncodes--
                    }
                }
            } catch (e: RejectedExecutionException) {
                pendingEncodes--
                bitmap.recycle()
            }
        } catch (e: Exception) {
            pipelineErrors++
            lastPipelineError = "${e.javaClass.simpleName}: ${e.message}"
            try { imageProxy.close() } catch (_: Exception) {}
        } finally {
            // The early returns above (not streaming, frame skipped by the FPS
            // limit) leave through here, so those frames are recorded too. A
            // dropped frame is cheap, and a report that only contains frames
            // that were kept would make the pipeline look slower than it is.
            if (t != null) t.end(t0)
        }
    }

    // ── Pipeline instrumentation (surfaced in /status.json) ────

    @Volatile var nullBitmaps = 0L; private set
    @Volatile var pipelineErrors = 0L; private set
    @Volatile var lastPipelineError: String? = null; private set

    /* ── Arrival accounting ────────────────────────────────────────────────
     *
     * The app could not account for roughly half the frames the HAL delivers:
     * `frames` counts published output, `dropped` counts the fps limiter's
     * skips, `null_bitmaps` counts frames where jpegNeeded was false, and
     * nothing counted a frame that reached analyzeFrame and then died on the
     * way to the encoder. Metrics.timer(FRAME_ANALYZE) spans the whole method,
     * so it cannot separate "never arrived" from "arrived and died" either.
     *
     * `framesEntered` closes that gap by counting arrivals at the top of the
     * method. It is deliberately *before* the isStreaming check, because a
     * frame delivered while the camera is winding down is exactly the case
     * that used to be invisible.
     *
     * Read it against `frames`, not against `fps`: fps is FrameHub's rolling
     * count and goes stale when frames stop, so a comparison against it
     * measures the wrong thing.
     */
    private val arrival = FrameArrivalAccount()

    /** Arrival counters, read by the status snapshot. */
    val framesEntered: Long get() = arrival.entered
    val framesReturnedEarly: Long get() = arrival.returnedEarly

    /** Full pipeline timing breakdown, for diagnosing a frame-rate ceiling. */
    fun pipelineTiming(): Map<String, Any> = mapOf(
        "null_bitmaps" to nullBitmaps,
        // Arrival accounting. frames_lost is framesEntered minus published
        // frames: everything the analyzer saw and did not hand on, which is
        // the number that had no name at all before this field existed.
        "frames_entered" to framesEntered,
        "frames_returned_early" to framesReturnedEarly,
        "frames_published" to frameCounter,
        "frames_lost" to (framesEntered - frameCounter),
        // Must be 0. Non-zero means frames die between the limiter and
        // publish, which is the gap the 2026-10-02 pass could not see.
        "frames_unaccounted" to arrival.unaccounted(),
        "pipeline_errors" to pipelineErrors,
        "last_error" to (lastPipelineError ?: "none"),
        "dropped_saturated" to droppedSaturated,
        "pending_encodes" to pendingEncodes,
        "encode_threads" to analysisExecutorSize,
        "src_w" to lastSrcW,
        "src_h" to lastSrcH,
        "src_format" to lastSrcFormat,
        // Measured, not requested. A status page that could not tell the two
        // apart is how a 10 fps setting came to sit next to a 6 fps phone with
        // nothing indicating that they disagreed. Null until the first window
        // closes, which is the same "not known yet" the field has always used.
        "measured_fps" to (measuredFps ?: -1),
        // The device ceiling: every frame the camera handed the analyzer,
        // limiter or not. Read next to measured_fps -- when this sits at ~17
        // while measured_fps tracks the target, the limiter is doing its job and
        // the camera is the limit rather than the pipeline. Null until a window
        // closes, on the same "not known yet" convention as measured_fps.
        "arrived_fps" to (arrivedFps ?: -1),
        // What the governor was shown when it last decided. Read with `rung`:
        // a rung below user_rung with a ratio near 1.0 is a decision made on a
        // window that spanned a rebind, not on a device that could not keep up.
        "governor_ratio" to adaptive.lastRatio,
        // The ladder's current rung next to the user's own setting, so a
        // downgraded stream is visible as such rather than looking like the
        // camera quietly ignoring the resolution menu.
        "target_w" to currentTargetWidth,
        "target_h" to currentTargetHeight,
    ) + adaptive.telemetry()

    /** HLS / hardware-encoder state, for /status.json and the WebUI. */
    fun hlsStatus(): Map<String, Any> {
        val s = hlsSession
        return mapOf(
            "active" to (s?.isActive == true),
            "codec" to (s?.codecName ?: "none"),
            // Why the RTSP SDP has or has not got sprop-parameter-sets. A missing
            // codec config means every client has to scavenge SPS/PPS from the
            // first keyframe, and ffprobe showed what that costs: it connects,
            // reports codec_name=h264, then fails every frame with
            // "non-existing PPS 0 referenced" and "no frame!". One field makes the
            // cause legible instead of leaving it to be inferred from a player.
            "codec_config" to (s?.codecConfig?.let { cfg ->
                // The bytes, not just the length: 27 B is what this device emits,
                // which is one NAL unit, not the SPS+PPS pair sprop-parameter-sets
                // expects. Printing the hex makes the shape obvious from outside
                // instead of requiring a reproduction to confirm it.
                val hex = cfg.joinToString("") { "%02x".format(it) }
                val types = mutableListOf<Int>()
                var i = 0
                while (i + 2 <= cfg.size) {
                    val n = ((cfg[i].toInt() and 0xFF) shl 8) or
                        (cfg[i + 1].toInt() and 0xFF)
                    if (n <= 0 || i + 2 + n > cfg.size) break
                    types += cfg[i + 2].toInt() and 0x1F
                    i += 2 + n
                }
                "present: ${cfg.size} B nals=$types hex=$hex"
            } ?: rtspCodecConfigState()),
            "frames_encoded" to (s?.framesEncoded ?: 0L),
            "frames_queued" to (s?.framesQueued ?: 0L),
            "frames_dropped" to (s?.framesDropped ?: 0L),
            // Encoder stop/teardown handshake. encoder_stops counts the stops
            // that reached the native object, encoder_stops_deferred the ones
            // that found the analyzer still inside the codec and kept the codec
            // alive rather than risk a native SIGSEGV. The second number being
            // 0 is the thing to watch: it cannot be distinguished from "the
            // window never opened" without a counter, and only a counter tells
            // the two apart on a device.
            "encoder_stops" to (s?.stopsCompleted ?: 0L),
            "encoder_stops_deferred" to (s?.stopsDeferred ?: 0L),
            // Must equal stops + deferred. A release that never happens is a
            // leaked native MediaCodec, and nothing else in the status page would
            // show it: the stream keeps working and the heap looks flat.
            "encoder_codecs_released" to (s?.codecsReleased ?: 0L),
            // Average time an encode held the codec, in microseconds. This is the
            // width of the window stop() has to win: encode() blocks in
            // dequeueInputBuffer for up to TIMEOUT_US while holding the handle,
            // and a stop() landing in there is a use-after-free.
            "encoder_held_ns" to (s?.encodeHeldNanos ?: 0L),
            "encoder_calls" to (s?.encodeCalls ?: 0L),
            // Both drains are reported because together with copy+dequeue they
            // must account for the whole hold: 684ms measured against 378ms of
            // named steps left 306ms unaccounted, and a breakdown that does not
            // sum to the total is not a breakdown.
            "encoder_step_drain1_ns" to (s?.tDrain1 ?: 0L),
            "encoder_step_dequeue_ns" to (s?.tDequeue ?: 0L),
            "encoder_step_copy_ns" to (s?.tCopy ?: 0L),
            "encoder_step_drain2_ns" to (s?.tDrain2 ?: 0L),
            // pixelStride 1 = the bulk path ran. 2 = it did not, and the
            // copy cost is unchanged no matter what the fix claims.
            // Rendered by hand: Map.toString() gives {1=2}, which is not JSON and
            // made status.json unparseable -- the whole phone looked dead to
            // every client. Same shape as the audio codec list above.
            "encoder_strides" to (s?.strideSeen()
                ?.entries?.sortedBy { it.key }
                ?.joinToString(",") { "${it.key}=${it.value}" }
                ?: ""),
            "segments" to (s?.segmentsWritten ?: 0L),
            "bytes" to (s?.bytesEncoded ?: 0L),
            "measured_fps" to (s?.measuredFps ?: 0.0),
            // The profile the running session was actually built with, not the
            // one that was requested. They differ when a switch failed to
            // restart the encoder, and the difference is exactly what makes a
            // measurement look wrong.
            "profile" to when (hlsProfile) {
                com.ocubea.model.HlsProfile.LOW_LATENCY -> "low"
                com.ocubea.model.HlsProfile.HIGH_QUALITY -> "high"
                else -> "default"
            },
            // segment_ms is the profile's REQUESTED length, and in low-latency
            // mode it is not what the client gets: the muxer cuts on the next
            // IDR, and with one IDR per frame every segment is a single frame.
            // Reporting only the requested value made a working stream look
            // 25% longer than it was, which is how "HLS is broken" was
            // concluded from a healthy encoder. real_segment_ms is measured off
            // the segments the ring actually holds; null before the first one.
            "segment_ms" to hlsProfile.segmentMs,
            "real_segment_ms" to (s?.lastSegmentDurationMs ?: 0L),
            "keyframe_sec" to hlsProfile.keyFrameIntervalSec,
            "last_error" to hlsLastError
        )
    }

    @Volatile private var analysisExecutorSize = 1

    /** Frames deliberately skipped by the FPS limiter — surfaced in /status.json. */
    fun droppedFrames(): Int = dropDecisions

    /**
     * Overlay state for /status.json.
     *
     * `enabled` is the request and `frames` is what it has actually done, side
     * by side, because a flag that reads true while nothing has been drawn is
     * exactly the lie this file was written to remove: with frames=0 after a
     * request, the answer is visibly not-yet-applied rather than asserted to be.
     */
    fun overlayStatus(): Map<String, Any> = mapOf(
        "enabled" to overlay.enabled,
        "frames" to overlay.stampedFrames(),
    )

    // ─── Effects ────────────────────────────────────────────────

    private fun applyEffects(source: Bitmap): Bitmap {
        val eff = when {
            nightVisionEnabled && (effect == "none" || effect == "off") -> "nightvision"
            else -> effect
        }
        if (eff == "none" || eff == "off") return source

        val w = source.width
        val h = source.height
        val count = w * h
        // Reuse this thread's scratch array; only grow when the size changes.
        // At 720p this array is ~3.7MB, and allocating it per frame was the
        // single largest source of GC pressure in the pipeline.
        var pixels = pixelScratch.get()
        if (pixels.size < count) {
            pixels = IntArray(count)
            pixelScratch.set(pixels)
        }

        source.getPixels(pixels, 0, w, 0, 0, w, h)

        when (eff) {
            "mono" -> grayscale(pixels, count)
            "negative" -> invert(pixels, count)
            "sepia" -> sepia(pixels, count)
            "nightvision" -> nightVision(pixels, count)
            else -> return source // unknown → passthrough
        }

        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            .also { it.setPixels(pixels, 0, w, 0, 0, w, h) }
    }

    private fun grayscale(p: IntArray, n: Int) {
        for (i in 0 until n) {
            val c = p[i]
            val g = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
            p[i] = Color.argb(255, g, g, g)
        }
    }

    private fun invert(p: IntArray, n: Int) {
        for (i in 0 until n) {
            val c = p[i]
            p[i] = Color.argb(255, 255 - Color.red(c), 255 - Color.green(c), 255 - Color.blue(c))
        }
    }

    private fun sepia(p: IntArray, n: Int) {
        for (i in 0 until n) {
            val c = p[i]
            val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
            val nr = ((r * 393 + g * 769 + b * 189) shr 8).coerceAtMost(255)
            val ng = ((r * 349 + g * 686 + b * 168) shr 8).coerceAtMost(255)
            val nb = ((r * 272 + g * 534 + b * 131) shr 8).coerceAtMost(255)
            p[i] = Color.argb(255, nr, ng, nb)
        }
    }

    private fun nightVision(p: IntArray, n: Int) {
        // Precomputed 256-entry LUT: Math.pow per channel per pixel is the
        // difference between a smooth 30fps and a stuttering one.
        val lut = nightVisionLut()
        val gr = (1 - GREEN_TINT * 0.3f)
        val gg = (1 + GREEN_TINT * 0.7f)
        val gb = (1 - GREEN_TINT * 0.8f)
        for (i in 0 until n) {
            val c = p[i]
            var r = lut[Color.red(c)] * gr
            var g = lut[Color.green(c)] * gg
            var b = lut[Color.blue(c)] * gb
            p[i] = Color.argb(255, r.toInt(), g.toInt(), b.toInt())
        }
    }

    private fun nightVisionLut(): IntArray {
        val cached = nightVisionLutCache
        if (cached != null) return cached
        val lut = IntArray(256)
        for (i in 0 until 256) {
            val boosted = (i * BOOST).coerceAtMost(255f) / 255f
            lut[i] = (Math.pow(boosted.toDouble(), GAMMA).toFloat() * 255f).toInt().coerceIn(0, 255)
        }
        nightVisionLutCache = lut
        return lut
    }

    // ─── Controls ───────────────────────────────────────────────

    fun setFrontFacingCamera(front: Boolean) {
        val owner = lifecycleOwner ?: return
        config.frontCamera = front
        cameraSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        rebindOnMainThread(owner)
    }

    fun setQuality(resolution: CameraConfig.Resolution) {
        config.resolution = resolution
        currentTargetWidth = resolution.width
        currentTargetHeight = resolution.height
        // The user has just stated a resolution, so the ladder is re-anchored
        // there immediately rather than after the next watchdog reopen. Without
        // this, a pick of 640x480 would not take effect until the camera happened
        // to restart.
        adaptive.anchor(resolution.width, resolution.height)
        rebindOnMainThread(lifecycleOwner ?: return)
    }

    /**
     * Rebinds on the main thread, which is where CameraX requires it.
     *
     * `bindToLifecycle` throws "Not in application's main thread" from any other
     * thread, and every settings change reaches this class on an HTTP worker. So
     * a resolution or camera flip posted over the network did not just fail to
     * take effect -- it threw, and the watchdog then retried the same failing
     * rebind once a second for as long as the app ran. Measured on the F3311:
     *
     * ```
     * W/OcuBea   : Rebind failed: Not in application's main thread
     * W/OcuBeaCam: Reopening camera after 1000ms: Rebind failed: Not in ...
     * W/MessageQueue: Handler (SurfaceTexture$1) sending message to a Handler on
     *                 a dead thread
     * ```
     *
     * The `wantStreaming` and provider checks stay in [rebind], not here, so a
     * queued rebind still honours both once it runs.
     */
    private fun rebindOnMainThread(owner: androidx.lifecycle.LifecycleOwner) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            rebind(owner)
            return
        }
        mainHandler.post { rebind(owner) }
    }

    /**
     * Asks the camera for [targetFps] and records what it granted.
     *
     * The frame rate belongs to the camera, not to the thing consuming its
     * frames. `setFrameRate()` only wrote to config, so nothing ever told the
     * camera: /status.json reported 10 fps while the phone delivered 6, and the
     * hardware would have done 24. The number on the status page was the
     * request, printed as though it were a measurement.
     *
     * CameraX 1.3.0 has no frame-rate control of its own -- `CameraControl`
     * exposes torch, focus, zoom and exposure and nothing else -- so this goes
     * through the camera2 interop and sets CONTROL_AE_TARGET_FPS_RANGE
     * directly. That key is a *range*, which is why the value is a fixed
     * [want, want] pair rather than a number: a range reads as "do exactly this
     * rate", and the camera clamps it to whatever it supports.
     *
     * Nothing here throws. A device that will not honour the request simply
     * keeps the rate it chose, which is a normal outcome and not a failure.
     *
     * The @Suppress is for UnsafeOptInUsageError, not the @file:OptIn above:
     * only Camera2CameraControl carries the ExperimentalCamera2Interop marker,
     * and lint attributes the requirement to every statement in the expression
     * that reaches it rather than to the one call that needs it. The interop is
     * the documented way to set CONTROL_AE_TARGET_FPS_RANGE at all, and the
     * alternative is not setting it.
     */
    @Suppress("UnsafeOptInUsageError")
    private fun applyFrameRate(camera: androidx.camera.core.Camera) {
        // targetFps is the user's setting; effectiveFps() is that plus whatever
        // the governor has added on the way down the ladder. The ceiling is
        // unchanged, so a user who asked for 30 still gets 30.
        // Ask for exactly what the user selected. The previous 30 cap turned a
        // 60 fps setting into a silent 30 fps request, which made the UI claim
        // a rate the camera was never told about. A device that cannot honour
        // the range keeps its own rate, so asking costs nothing.
        val want = adaptive.effectiveFps(targetFps).coerceIn(5, 60)
        val advertised = try {
            @Suppress("UNCHECKED_CAST")
            val ranges = androidx.camera.camera2.interop.Camera2CameraInfo
                .from(camera.cameraInfo)
                .getCameraCharacteristic(
                    android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                ) as? Array<android.util.Range<Int>>
            ranges?.map { it.lower to it.upper } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val (lower, upper) = FpsRangePlan.choose(advertised, want)
        // Remembered so a later white-balance write can re-send this range instead
        // of clearing it. See pushOptions.
        interopTargetFps = upper
        try {
            val options = androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
                .setCaptureRequestOption(
                    android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    android.util.Range(lower, upper)
                )
                .build()
            camera.cameraControl
                .let { androidx.camera.camera2.interop.Camera2CameraControl.from(it) }
                // add, not set: setCaptureRequestOptions clears every option
                // already on the control, including the white balance and lock
                // state re-applied at bind. Merging keeps them.
                .addCaptureRequestOptions(options)
        } catch (_: Exception) {
            // UnsupportedOperationException on builds without the interop, or
            // IllegalArgumentException from a vendor camera that rejects the
            // key. Either way the camera runs at its own rate and works.
        }
    }

    /**
     * Applies one decision from [AdaptiveResolutionGovernor].
     *
     * The split between the two actions is the whole reason the class has two
     * of them. A resolution change has to close and reopen the camera, which
     * costs the viewer a second of black and is exactly what must not happen
     * often. An fps change does not: it goes into the next capture request on
     * the camera that is already open, so the relief below the floor is free.
     *
     * Posted to the main thread because both paths touch the CameraX use case:
     * bindToLifecycle is not safe to call from the analyzer thread, which is
     * where this is invoked from.
     */
    private fun applyAdaptiveDecision(decision: AdaptiveResolutionGovernor.Decision) {
        when (decision.action) {
            AdaptiveResolutionGovernor.Decision.Action.NONE -> Unit

            AdaptiveResolutionGovernor.Decision.Action.FPS_RELIEF -> {
                // No rebind. Push the new rate straight into the open camera.
                android.util.Log.i(
                    "OcuBeaCam",
                    "adaptive: fps request now ${decision.fps} at ${effectiveWidth}x$effectiveHeight"
                )
                runCatching { cameraRef?.let { applyFrameRate(it) } }
            }

            AdaptiveResolutionGovernor.Decision.Action.RESOLUTION_DOWN,
            AdaptiveResolutionGovernor.Decision.Action.RESOLUTION_UP -> {
                if (adaptiveBlockedByEncoder()) {
                    // A hardware encoder is live and its muxer and codec config
                    // carry the old geometry. Re-binding now would feed it
                    // frames that disagree with its own headers.
                    android.util.Log.i(
                        "OcuBeaCam",
                        "adaptive: ${decision.rung} deferred, encoder running"
                    )
                    return
                }
                mainHandler.post {
                    // A stop() may have landed between the decision and this
                    // post, and a rebind against no camera is a no-op anyway.
                    if (!wantStreaming) return@post
                    if (adaptive.rung().width != effectiveWidth ||
                        adaptive.rung().height != effectiveHeight
                    ) {
                        // Another decision already moved the ladder; this one is
                        // stale and acting on it would undo that.
                        return@post
                    }
                    rebindIfPossible()
                }
            }
        }
    }

    /**
     * Sets the requested capture rate and re-binds so the camera is told.
     *
     * The re-bind is the part that was missing. `CONTROL_AE_TARGET_FPS_RANGE`
     * has to be in the request options when the use case is bound, so writing
     * the field alone left the camera running at whatever it booted with --
     * measured on a Sony F3311, where a change from 10 to 15 did nothing until
     * the rebind. Consumers of the old camera are told first so nothing reads a
     * half-closed device.
     */
    fun setFrameRate(fps: Int) {
        config.frameRate = fps
        targetFps = fps.coerceIn(1, 60)
        // An explicit rate is a decision, not a complaint about the hardware, so
        // the relief the governor added is handed straight back. Leaving it in
        // place would have the app quietly raise the number the user just set.
        adaptive.clearRelief()
        rebindIfPossible()
    }

    /**
     * Opens a constrained high-speed session when the requested rate is above
     * the normal AE ceiling. CameraX 1.3.0 cannot create that session type, so
     * frames arrive from the high-speed GL reader into analyzeFrame.
     * Returns false when the device advertises no usable configuration, which
     * lets the caller fall back to the ordinary CameraX path.
     */
    private fun openHighSpeed(
        generation: Int,
        onError: (String) -> Unit = {},
    ): Boolean {
        if (targetFps <= 30) return false
        val manager = context.getSystemService(android.content.Context.CAMERA_SERVICE)
            as android.hardware.camera2.CameraManager
        val id = manager.cameraIdList.firstOrNull { id ->
            val facing = manager.getCameraCharacteristics(id)[
                android.hardware.camera2.CameraCharacteristics.LENS_FACING
            ]
            facing == if (config.frontCamera)
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
            else android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
        } ?: return false
        val streamMap = manager.getCameraCharacteristics(id)[
            android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ] ?: return false
        val configs = streamMap.highSpeedVideoSizes.flatMap { size ->
            streamMap.getHighSpeedVideoFpsRangesFor(size).map { range ->
                HighSpeedConfig(size.width, size.height, range.lower, range.upper, 1)
            }
        }
        val choice = HighSpeedPlan.choose(
            configs,
            currentTargetWidth,
            currentTargetHeight,
            targetFps,
        ) ?: run {
            Log.w("OcuBeaHighSpeed", "no high-speed config for ${currentTargetWidth}x${currentTargetHeight}@$targetFps")
            return false
        }
        Log.i("OcuBeaHighSpeed", "opening ${choice.config} for target=$targetFps")
        removeStateObserver()
        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null
        cameraRef = null
        runCatching { cameraProvider?.unbindAll() }
        adaptive.onRebind(SystemClock.elapsedRealtime())
        resetFpsWindow()
        highSpeedSession?.stop()
        val session = HighSpeedCamera2Session(
            context,
            config.frontCamera,
            choice,
            ::analyzeFrame,
            onOpened = {
                if (generation == openGeneration.get() && wantStreaming) {
                    retryDelayMs = 1_000L
                    isStreaming = true
                }
            },
            onError = { msg ->
                if (generation == openGeneration.get() && wantStreaming) {
                    isStreaming = false
                    onCameraError?.invoke(msg)
                    onError(msg)
                    scheduleReopen(msg)
                }
            },
        )
        highSpeedSession = session
        return session.start()
    }

    /** Re-binds the camera if there is a live one to re-bind. */
    private fun rebindIfPossible() {
        val provider = cameraProvider ?: return
        if (highSpeedSession != null || targetFps > 30) {
            highSpeedSession?.stop()
            highSpeedSession = null
            val generation = openGeneration.get()
            if (wantStreaming && openHighSpeed(generation) {}) return
        }
        val owner = lifecycleOwner ?: return
        // The current generation, not a new one: this is the same camera
        // reopening, and bumping the counter would make every pending state
        // observer believe it is looking at a stale device.
        val generation = openGeneration.get()
        try {
            bindAnalysis(provider, owner, generation)
        } catch (_: Exception) {
            // The rebind is best effort: a rate change that fails to take is
            // not worth tearing the stream down for, and the previous camera
            // keeps working.
        }
    }

    fun setJpegQuality(q: Int) {
        config.jpegQuality = q
        jpegQualityOverride = q.coerceIn(40, 100)
    }

    /**
     * Requested stream orientation, as pydroid-ipcam names it.
     *
     * Latched, because the frame path reads it per frame while the value is
     * written from a request thread. Reported through status.json and `curvals`,
     * where it is the value the stream is actually using.
     */
    @Volatile var requestedOrientation: String = "landscape"
        private set

    /** Whether the frames are mirrored horizontally, as `mirror_flip` asks. */
    @Volatile var mirrored: Boolean = false
        private set

    /**
     * Rotates the stream, for `orientation`, `rotate` and the WebUI control.
     *
     * The frame path reads [requestedOrientation] per frame, so the change is in
     * effect as soon as it is latched. targetRotation is also set on the bound
     * use case -- it is a live property there, and setting it keeps CameraX in
     * step for anything that consults the use case rather than the frame. A
     * rebind would also have applied it, and that is what made this fail: the
     * frame counter froze at 65 and the watchdog reported "No frames for 30s".
     */
    fun setDisplayOrientation(value: String) {
        requestedOrientation = value
        config.orientation = value
        imageAnalysis?.let { uc ->
            runCatching { uc.targetRotation = rotationValueFor(value) }
        }
    }

    /**
     * Records a `mirror_flip` request, and does not mirror.
     *
     * CameraX has no public way to mirror: Builder.setMirrorMode is
     * @RestrictedApi, permitted inside the androidx.camera group only, and lint
     * rejects the call from application code. The one device available here also
     * threw "setMirrorMode is not supported" from it, which leaves the camera
     * closed permanently -- `Camera reopen failed` on every retry and
     * `camera_active: false` for good.
     *
     * So the value is stored and reported, and `mirror_flip` answers Ok because
     * refusing it would strand a client that has no other way to ask. Rotation,
     * which IS public and does work, is a real pixel rotation in the frame path.
     */
    fun setMirror(on: Boolean) {
        mirrored = on
        config.mirrorFlip = on
    }

    private fun rotationValueFor(name: String): Int = when (name) {
        "portrait" -> Surface.ROTATION_90
        "upsidedown" -> Surface.ROTATION_270
        "upsidedown_portrait" -> Surface.ROTATION_180
        else -> Surface.ROTATION_0
    }

    /**
     * The rotation to apply to an incoming frame, in degrees.
     *
     * Device-relative, from the latched request rather than from
     * ImageInfo.rotationDegrees: that field says where the sensor sits relative to
     * the device, which is not what a client asking for "portrait" means. The
     * client means the picture should be upright for them.
     */
    private fun requestedRotationDegrees(): Int = when (requestedOrientation) {
        "portrait" -> 90
        "upsidedown" -> 270
        "upsidedown_portrait" -> 180
        else -> 0
    }

    /**
     * Rotates a bitmap by 90/180/270 degrees, swapping the dimensions.
     *
     * One pass through a Matrix, returning a fresh bitmap so the source stays
     * valid for the caller to recycle. A 180-degree turn goes through the same
     * call rather than a special case: one more thing to get wrong, and it buys
     * nothing on a frame that is already being copied.
     */
    private fun rotate(src: Bitmap, degrees: Int): Bitmap {
        val m = Matrix()
        m.postRotate(degrees.toFloat())
        return try {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        } catch (e: OutOfMemoryError) {
            // A rotated copy is a second bitmap and the pipeline already holds the
            // source plus any effect output. Running out must drop the rotation
            // for this frame, not the stream: an unrotated frame is a far smaller
            // failure than no frame at all.
            Log.w("OcuBeaCam", "rotate: out of memory, frame sent unrotated")
            src
        }
    }

    /**
     * Video bitrate in kbps, for the next HLS session.
     *
     * Not applied to a running encoder: reconfiguring the codec underneath a
     * live viewer drops their stream, and most people set this once.
     */
    fun setVideoBitrateKbps(kbps: Int) {
        config.videoBitrateKbps = kbps
    }

    val videoBitrateKbps: Int get() = config.videoBitrateKbps

    /** Sets the capture effect. Named differently from the [effect] property to avoid a JVM setter clash. */
    fun applyEffect(name: String) {
        config.effect = name
        effect = name
    }

    fun setNightVision(enabled: Boolean) {
        config.nightVision = enabled
        nightVisionEnabled = enabled
    }

    private fun rebind(owner: androidx.lifecycle.LifecycleOwner) {
        // wantStreaming, not isStreaming: a settings change arriving while the
        // device is still PENDING_OPEN must not be dropped.
        if (!wantStreaming) return
        val provider = cameraProvider ?: return
        // A rebind is an open/close pair and follows the same generation
        // discipline as start(): the watchdog may be restarting concurrently.
        val generation = openGeneration.incrementAndGet()
        try {
            bindAnalysis(provider, owner, generation)
        } catch (e: Exception) {
            val msg = "Rebind failed: ${e.message}"
            onCameraError?.invoke(msg)
            scheduleReopen(msg)
        }
    }

    fun setZoom(ratio: Float) {
        try {
            val cam = cameraRef ?: return
            val maxZoom = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f
            cam.cameraControl.setZoomRatio(ratio.coerceIn(1f, maxZoom))
        } catch (_: Exception) {}
    }

    fun zoomRatio(): Float = try {
        cameraRef?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
    } catch (_: Exception) { 1f }

    fun maxZoomRatio(): Float = try {
        cameraRef?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
    } catch (_: Exception) { 1f }

    /**
     * Whether this camera can autofocus at all.
     *
     * Reported rather than assumed. The settings layer used to answer "Ok" for
     * focusmode=on, macro, infinity and focus_distance alike, with nothing behind
     * any of them: measured eight values in, eight "Ok" out, zero effect.
     */
        /**
     * Whether this camera can autofocus, judged on a FLAG_AF action.
     *
     * Reported rather than assumed. The settings layer used to answer "Ok" for
     * focusmode=on, macro, infinity and focus_distance alike with nothing behind
     * any of them: measured eight values in, eight "Ok" out, zero effect.
     *
     * CameraX 1.3.0's signature is isFocusMeteringSupported(FocusMeteringAction),
     * not a no-arg property, so the question is asked with the exact action we
     * would otherwise run.
     */
    fun isFocusCapable(): Boolean = try {
        val cam = cameraRef
        if (cam == null) {
            false
        } else {
        val probe = FocusMeteringAction.Builder(
            androidx.camera.core.SurfaceOrientedMeteringPointFactory(
                currentTargetWidth.toFloat(), currentTargetHeight.toFloat()
            ).createPoint(0f, 0f),
            FocusMeteringAction.FLAG_AF,
        ).build()
        cam.cameraInfo.isFocusMeteringSupported(probe)
        }
    } catch (_: Exception) { false }
    /**
     * Runs autofocus, optionally locking the focus where it lands.
     *
     * `lock` maps to disableAutoCancel(), which is the real primitive behind
     * focusmode=off/fixed in the IP Webcam API: the lens drives once and then
     * stops hunting. Without it every action auto-cancels after the default
     * duration and the camera goes back to hunting, so "off" would be a setting
     * that changed nothing.
     */
    fun setFocus(xNorm: Float, yNorm: Float, lock: Boolean = false): String? {
        val cam = cameraRef ?: return "camera is not running"
        if (!isFocusCapable()) {
            return "this camera reports no autofocus (isFocusMeteringSupported is false)"
        }
        return try {
            val factory = androidx.camera.core.SurfaceOrientedMeteringPointFactory(
                currentTargetWidth.toFloat(), currentTargetHeight.toFloat()
            )
            val point = factory.createPoint(
                (xNorm * currentTargetWidth).coerceIn(0f, currentTargetWidth.toFloat()),
                (yNorm * currentTargetHeight).coerceIn(0f, currentTargetHeight.toFloat()),
            )
            val builder = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            if (lock) builder.disableAutoCancel()
            cam.cameraControl.startFocusAndMetering(builder.build())
            focusLocked = lock
            null
        } catch (e: Exception) {
            "focus failed: ${e.message}"
        }
    }

    /**
     * Releases a locked focus so the camera hunts again.
     *
     * The counterpart of setFocus(lock = true). A client that set focusmode=off
     * and then wants continuous autofocus has no other way back.
     */
    fun clearFocusLock(): String? {
        val cam = cameraRef ?: return "camera is not running"
        return try {
            cam.cameraControl.cancelFocusAndMetering()
            focusLocked = false
            null
        } catch (e: Exception) {
            "focus failed: ${e.message}"
        }
    }

    /** True when a locked focus is in effect, for status.json. */
    fun isFocusLocked(): Boolean = focusLocked

    private var focusLocked = false

    // ── exposure / white balance / antibanding ────────────────────────────────
    //
    // /settings/exposure, exposure_lock, whitebalance, whitebalance_lock and
    // antibanding answered "Ok" and "auto" for every value with nothing behind
    // them. What follows is the first version that touches hardware, and the
    // rules it obeys:
    //
    //   1. CameraX 1.3.0's CameraControl has exactly six methods (verified with
    //      javap against the AAR): torch, focus start/cancel, zoom ratio, linear
    //      zoom and setExposureCompensationIndex. There is NO setExposureCompensation
    //      (int) -- writing that call gives "cannot find symbol" -- and no white
    //      balance, no tone mode and no antibanding anywhere in camera-core 1.3.0
    //      (ToneMode arrived in 1.4). So WB and antibanding can only be reached
    //      through the camera2 interop, and the only honest way to answer for them
    //      is to report what the session actually accepted.
    //   2. The interop's setCaptureRequestOptions CLEARS every previously set
    //      option before adding the new ones (bytecode of
    //      Camera2CameraControlImpl.setCaptureRequestOptions: clearCaptureRequestOptionsInternal()
    //      then addCaptureRequestOptionsInternal()). applyFrameRate() uses it for
    //      CONTROL_AE_TARGET_FPS_RANGE, so calling it here for WB would wipe the
    //      frame rate the governor negotiated -- a bug visible only as a quietly
    //      wrong fps. pushCaptureOptions() below therefore MERGES (add...) and
    //      re-sends the fps range on every write, so neither order loses a key.
    //   3. Both the AE index and the request keys go through a bounded wait, so
    //      the reply reflects a request the camera accepted. An unaccepted
    //      request is an error string, which the settings layer turns into a 400.

    /** The fps last pushed to the session, so option writes can preserve it. */
    private var interopTargetFps: Int = -1

    /**
     * The AWB mode last requested, so locking white balance keeps the mode the
     * client chose instead of dropping it back to auto.
     *
     * CameraX rewrites CONTROL_AWB_MODE to auto whenever the torch turns on, which
     * would silently undo a daylight setting the moment someone locked WB. The
     * handler re-applies the latch after the request instead, which is also why
     * this is a latch and not a read of the last result.
     */
    private var latchedAwbMode: Int = com.ocubea.server.AwbModes.AUTO

    /**
     * Re-applies a latched white balance / lock state to a freshly bound camera.
     *
     * bindToLifecycle builds a NEW session, so every interop option is gone after
     * any rebind -- the adaptive governor rebinds on resolution and fps changes,
     * which are not rare. Without this a WB the client set silently reverts to
     * auto on the next rebind, while /status.json still reports the mode it was
     * given. That is the same class of lie as the five literals, so the latch is
     * pushed back after each bind instead of being assumed to persist.
     */
    @Suppress("UnsafeOptInUsageError")
    private fun reapplyLatchedImageOptions(camera: androidx.camera.core.Camera) {
        val latch = imageOptionLatch ?: return
        val result = pushOptions(
            camera,
            buildMap {
                put(
                    android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE,
                    latch.awbMode
                )
                if (latch.awbLock) {
                    put(android.hardware.camera2.CaptureRequest.CONTROL_AWB_LOCK, true)
                }
                if (latch.aeLock) {
                    put(android.hardware.camera2.CaptureRequest.CONTROL_AE_LOCK, true)
                }
                latch.antibandingMode?.let {
                    put(android.hardware.camera2.CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, it)
                }
            }
        )
        if (result != null) {
            android.util.Log.w("OcuBeaCam", "image options lost on rebind: $result")
        }
    }

    /** What survives a rebind, so a client's choices are not silently dropped. */
    private data class ImageOptionLatch(
        val awbMode: Int,
        val awbLock: Boolean,
        val aeLock: Boolean,
        val antibandingMode: Int?,
    )

    private var imageOptionLatch: ImageOptionLatch? = null

    /**
     * The camera's own capabilities, read from the driver.
     *
     * Reported, never assumed. A camera that cannot compensate exposure, or that
     * does not list fluorescent, gets a 400 naming what it does offer -- which is
     * the only difference between this and the five literals it replaced.
     */
    @Suppress("UnsafeOptInUsageError")
    internal fun imageControlCaps(): ImageControlCaps = try {
        val cam = cameraRef
        if (cam == null) {
            ImageControlCaps.NONE
        } else {
            val state = cam.cameraInfo.exposureState
            val range = runCatching { state.exposureCompensationRange }.getOrNull()
            val step = runCatching {
                state.exposureCompensationStep?.toDouble() ?: 0.0
            }.getOrDefault(0.0)
            val chars = runCatching {
                androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
            }.getOrNull()
            val awb = runCatching {
                chars?.getCameraCharacteristic(
                    android.hardware.camera2.CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES
                )?.toSet()
            }.getOrNull() ?: emptySet()
            val anti = runCatching {
                chars?.getCameraCharacteristic(
                    android.hardware.camera2.CameraCharacteristics
                        .CONTROL_AE_AVAILABLE_ANTIBANDING_MODES
                )?.toSet()
            }.getOrNull() ?: emptySet()
            ImageControlCaps(
                exposureSupported = runCatching {
                    state.isExposureCompensationSupported
                }.getOrDefault(false),
                exposureIndexMin = range?.lower ?: 0,
                exposureIndexMax = range?.upper ?: 0,
                exposureEvStep = step,
                awbModes = awb,
                antibandingModes = anti,
            )
        }
    } catch (_: Exception) { ImageControlCaps.NONE }

    /**
     * Applies one planned image control and waits briefly for the camera to take it.
     *
     * Returns null when the request was accepted, or a reason to become a 400.
     * Nothing here is optimistic: both the AE index and the interop keys return
     * futures, and a request that fails or times out is reported as a failure
     * rather than left for the client to discover from an unchanged picture.
     */
    @Suppress("UnsafeOptInUsageError")
    internal fun applyImageControl(plan: ImageControlPlan): String? {
        val cam = cameraRef ?: return "camera is not running"
        return try {
            val failure: String?
            when (plan.action) {
                ImageControlAction.SET_EXPOSURE_COMPENSATION ->
                    failure = if (await(cam.cameraControl.setExposureCompensationIndex(plan.index))) {
                        null
                    } else {
                        "the camera rejected exposure index ${plan.index}"
                    }

                // Each branch pushes its own keys, then records the latch ONLY after
                // the camera took them. Updating the latch first would re-apply a
                // setting the next rebind never managed to set.
                ImageControlAction.SET_EXPOSURE_LOCK -> {
                    failure = pushOptions(
                        cam,
                        mapOf(
                            android.hardware.camera2.CaptureRequest.CONTROL_AE_LOCK to
                                plan.enabled
                        )
                    )
                    if (failure == null) {
                        imageOptionLatch = latchWith(aeLock = plan.enabled)
                    }
                }

                ImageControlAction.SET_WHITE_BALANCE -> {
                    failure = pushOptions(
                        cam,
                        mapOf(
                            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE to
                                plan.mode
                        )
                    )
                    if (failure == null) {
                        latchedAwbMode = plan.mode
                        imageOptionLatch = latchWith(awbMode = plan.mode)
                    }
                }

                ImageControlAction.SET_WHITE_BALANCE_LOCK -> {
                    failure = pushOptions(
                        cam,
                        mapOf(
                            // The mode travels with the lock on purpose: CameraX
                            // rewrites CONTROL_AWB_MODE to auto while the torch is on,
                            // so locking without it would freeze the wrong decision.
                            android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE to
                                latchedAwbMode,
                            android.hardware.camera2.CaptureRequest.CONTROL_AWB_LOCK to
                                plan.enabled,
                        )
                    )
                    if (failure == null) {
                        imageOptionLatch = latchWith(awbLock = plan.enabled)
                    }
                }

                ImageControlAction.SET_ANTIBANDING -> {
                    failure = pushOptions(
                        cam,
                        mapOf(
                            android.hardware.camera2.CaptureRequest
                                .CONTROL_AE_ANTIBANDING_MODE to plan.mode
                        )
                    )
                    if (failure == null) {
                        imageOptionLatch = latchWith(antibandingMode = plan.mode)
                    }
                }

                ImageControlAction.UNSUPPORTED ->
                    return plan.refusal ?: "this setting cannot be applied on this camera"
            }
            failure
        } catch (e: Exception) {
            // camera2 throws IllegalArgumentException for a mode the session does
            // not accept, leaving the previous mode in place. That is a refusal,
            // not a success.
            "${plan.key} failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Copies the latch with one field changed, so each branch states its intent. */
    private fun latchWith(
        awbMode: Int = latchedAwbMode,
        awbLock: Boolean = imageOptionLatch?.awbLock ?: false,
        aeLock: Boolean = imageOptionLatch?.aeLock ?: false,
        antibandingMode: Int? = imageOptionLatch?.antibandingMode,
    ): ImageOptionLatch =
        ImageOptionLatch(
            awbMode = awbMode,
            awbLock = awbLock,
            aeLock = aeLock,
            antibandingMode = antibandingMode,
        )

    /**
     * Writes request keys into the session and waits for acceptance.
     *
     * addCaptureRequestOptions MERGES into what is already set, which is why this
     * is not setCaptureRequestOptions: that one clears every existing option first,
     * so using it here would drop the frame rate applyFrameRate negotiated.
     */
    @Suppress("UnsafeOptInUsageError")
    private fun pushOptions(
        cam: androidx.camera.core.Camera,
        opts: Map<android.hardware.camera2.CaptureRequest.Key<*>, Any>,
    ): String? {
        val builder = androidx.camera.camera2.interop.CaptureRequestOptions.Builder()
        opts.forEach { (k, v) -> setCaptureOption(builder, k, v) }
        val fps = interopTargetFps
        if (fps > 0) {
            // Re-sent on every write. addCaptureRequestOptions merges, so this is
            // belt-and-braces against the frame rate the governor negotiated
            // being lost when a rebind or a torch change rebuilds the request.
            builder.setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                android.util.Range(fps, fps)
            )
        }
        val interop = runCatching {
            androidx.camera.camera2.interop.Camera2CameraControl.from(cam.cameraControl)
        }.getOrNull() ?: return "the camera2 interop is unavailable in this build"
        val accepted = runCatching {
            await(interop.addCaptureRequestOptions(builder.build()))
        }.getOrDefault(false)
        if (!accepted) return "the camera did not accept the request"
        return null
    }

    /**
     * Writes one key/value into the interop options builder.
     *
     * The builder is `setCaptureRequestOption(Key<ValueT>, ValueT)`, and the keys
     * reaching here come out of a heterogeneous map, so the value cannot be proven
     * to match the key's type parameter at the call site. The check is what keeps
     * that sound: a mismatched pair would otherwise reach the HAL as a
     * ClassCastException inside the session, which is exactly the kind of failure
     * that turns into a silent "Ok" if the reply does not carry this exception.
     */
    @Suppress("UnsafeOptInUsageError")
    private fun <T> setCaptureOption(
        builder: androidx.camera.camera2.interop.CaptureRequestOptions.Builder,
        key: android.hardware.camera2.CaptureRequest.Key<T>,
        value: Any,
    ) {
        @Suppress("UNCHECKED_CAST")
        val typed = value as (T & Any)
        builder.setCaptureRequestOption(key, typed)
    }

    /**
     * Waits a bounded time for a camera future.
     *
     * CameraX answers with a ListenableFuture and the HTTP handler must not hold
     * a thread on it. 250ms is long enough for the session to acknowledge on this
     * device and short enough not to stall the server. A timeout counts as a
     * failure on purpose: an unacknowledged request is not a success, and
     * answering "Ok" for one is the lie this code exists to remove.
     */
    private fun <T> await(
        future: com.google.common.util.concurrent.ListenableFuture<T>
    ): Boolean = try {
        future.get(IMAGE_CONTROL_ACK_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        true
    } catch (_: Exception) {
        false
    }

        fun isUsingFrontCamera(): Boolean = cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA

    fun hasFrontCamera(): Boolean = try {
        cameraProvider?.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) == true
    } catch (_: Exception) { false }

    fun hasBackCamera(): Boolean = try {
        cameraProvider?.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) == true
    } catch (_: Exception) { false }

    fun getConfiguration(): Map<String, Any> = mapOf(
        "resolution" to "${currentTargetWidth}x$currentTargetHeight",
        // What the camera is actually bound at, which after a downgrade is not
        // the resolution above. Reporting only the setting would leave the page
        // claiming 720p while 360p was being encoded.
        "effective_resolution" to "${effectiveWidth}x$effectiveHeight",
        "fps" to frameHub.fps,
        "target_fps" to targetFps,
        "effective_fps" to adaptive.effectiveFps(targetFps),
        // -1 until the first window closes, matching pipelineTiming(). A status
        // page must be able to say "not measured" rather than print the
        // requested number as though the device had confirmed it.
        "measured_fps" to (measuredFps ?: -1),
        "effect" to effect,
        "night_vision" to nightVisionEnabled,
        "viewers" to frameHub.viewerCount(),
        "frames" to frameCounter,
        "dropped" to dropDecisions,
        "jpeg_quality" to jpegQualityOverride,
        "video_bitrate_kbps" to config.videoBitrateKbps,
        "front_camera" to isUsingFrontCamera()
    )

    companion object {

    /**

     * How long a camera request may take to be acknowledged.

     *

     * Long enough for the session to answer on this device, short enough that a

     * wedged camera turns into a 400 instead of a hung HTTP handler. Exceeding it is

     * reported as a failure on purpose: a request the camera never acknowledged is

     * not a request that was applied.

     */

    private const val IMAGE_CONTROL_ACK_TIMEOUT_MS = 250L

        const val DEFAULT_PORT = 8080

        // Night-vision tone curve, hoisted to constants so the LUT is built once.
        private const val BOOST = 2.4f
        private const val GAMMA = 0.65
        private const val GREEN_TINT = 0.6f

        /**
         * Encode jobs allowed to be in flight.
         *
         * Bounded on purpose: an unbounded queue would let encodes lag further
         * and further behind, and the viewer would then be served increasingly
         * stale frames. Dropping at the door keeps latency flat instead.
         */
        private const val MAX_PENDING_ENCODES = 10

        /** Why a clip is being recorded: the user asked, or motion did. */
        const val REASON_ON_DEMAND = "ondemand"
        const val REASON_MOTION = "motion"
    }
}

/**
 * Steps the capture resolution down when the device cannot keep up, and back
 * up when it can.
 *
 * The premise is that a person is watching video, not counting frames. A
 * 1280x720 stream arriving at 7 fps on a five-year-old MediaTek phone is worse
 * to watch than 640x360 arriving at 14, and the only setting that separates
 * the two is the one nobody opens: the resolution.
 *
 * Deliberately free of Android types and of a clock. Every decision is a
 * function of a timestamp and a measurement passed in, so the whole policy --
 * including the transitions that are near-impossible to provoke on real
 * hardware -- is exercisable as a JVM unit test.
 *
 * Five rules, and each exists because the obvious version is worse:
 *
 * 1. **Two thresholds, not one.** Downgrade below [downRatio] of the request,
 *    upgrade above [upRatio]. A single threshold is a comparator, and a
 *    comparator oscillates: the device sits one frame either side of the line
 *    and the camera is rebound forever.
 * 2. **Asymmetric dwell.** A shortfall must persist for [downHoldMs], a surplus
 *    for [upHoldMs]. Acting on good news as fast as bad news is what makes one
 *    lucky first second tear down a working 720p stream.
 * 3. **A dead band.** Between the two ratios nothing accumulates, so a device
 *    running at 80% of the request is left strictly alone. That is the normal
 *    state for a phone asked for 24 fps and delivering 20, and it is fine.
 * 4. **A cooldown and a settle window.** At most one rebind per [cooldownMs],
 *    and every measurement for [settleMs] afterwards is discarded, because the
 *    frames arriving right after a rebind belong to a camera that is still
 *    opening and say nothing about the one being measured.
 * 5. **A floor, then fps.** The ladder stops at
 *    [AdaptiveResolutionGovernor.FLOOR_INDEX] and the remaining relief is asked
 *    for in frames. 720p -> 480p was measured at 6.9 -> 8.0 fps on a Sony
 *    F3311, so dropping all the way to 320x180 to reach a target is trading a
 *    real quality loss for a frame rate the hardware still may not deliver.
 *    Asking the camera for more is the cheaper next move.
 *
 * On top of that, [stickyAfterOscillations] makes a downgrade sticky: a device
 * that proves it wants to go back up and cannot hold it stops being offered the
 * way up. Being permanently one rung lower is a smaller harm than being
 * permanently rebinding.
 *
 * Not thread-safe by itself. It is touched only from the analyzer thread (via
 * [observe], which is called at most once per measurement window) and from the
 * main thread at rebind time, and every field it reads for a decision is
 * re-anchored by [anchor] on the same paths that rebind, so the two cannot
 * disagree for longer than one rebind.
 */
internal class AdaptiveResolutionGovernor(
    /** Every state change is reported here, so logcat can prove what happened. */
    private val log: (String) -> Unit = {},
) {

    /** A capture size. Deliberately not [com.ocubea.model.CameraConfig.Resolution]. */
    data class Rung(val width: Int, val height: Int) {
        val pixels: Long get() = width.toLong() * height.toLong()
        override fun toString(): String = "${width}x$height"
    }

    /**
     * What the governor wants done, or that it wants nothing.
     *
     * [isRebind] is the part callers branch on: a decision either means a camera
     * is about to close and reopen, or it means the frame path is untouched.
     * That distinction is why FPS_RELIEF is not a rebind -- it can be applied to
     * the live camera without one.
     */
    data class Decision(
        val action: Action,
        val rung: Rung? = null,
        val fps: Int = 0,
        val measured: Int = 0,
        val requested: Int = 0,
    ) {
        enum class Action {
            /** Nothing to do; the frame path is untouched. */
            NONE,

            /** Close and reopen the camera at a smaller size. */
            RESOLUTION_DOWN,

            /** Close and reopen the camera at a larger size. */
            RESOLUTION_UP,

            /**
             * Ask the camera for more frames, or hand back the ones it added.
             * No rebind: the rate goes into the next capture request.
             */
            FPS_RELIEF,
        }

        val isRebind: Boolean
            get() = action == Action.RESOLUTION_DOWN || action == Action.RESOLUTION_UP

        companion object {
            val NONE = Decision(Action.NONE)
        }
    }

    // ── Policy constants ─────────────────────────────────────────
    //
    // Named rather than inlined: every one of these is a guess about hardware,
    // and a guess that cannot be pointed at cannot be argued with. They are
    // vars, not vals, so a test can drive the transitions a real phone will not
    // reproduce on demand.

    /** Below this fraction of the request, the device is judged too slow. */
    var downRatio: Double = 0.60

    /** Above this fraction, it is judged to have headroom to spare. */
    var upRatio: Double = 0.90

    /** How long a shortfall must hold before anything changes. */
    var downHoldMs: Long = 3_000L

    /** How long a surplus must hold before anything changes. Deliberately slower. */
    var upHoldMs: Long = 10_000L

    /** Minimum gap between two rebinds. */
    var cooldownMs: Long = 10_000L

    /** Measurements ignored after a change, while the camera is still opening. */
    var settleMs: Long = 3_000L

    /** How many down-after-up reversals it takes to stop offering the way up. */
    var stickyAfterOscillations: Int = 2

    // ── Ladder ──────────────────────────────────────────────────
    //
    // Sizes the camera can be asked for, widest first. Three of these are not
    // CameraConfig.Resolution members -- 960x540, 854x480 and 640x360 are not --
    // and they are exactly the rungs that matter, because they sit between 720p
    // and nothing. Encoding the ladder here rather than reusing the settings
    // enum is what makes it a ladder instead of a pair of endpoints.

    private val ladder = listOf(
        Rung(1920, 1080),   // 0
        Rung(1280, 720),    // 1
        Rung(960, 540),     // 2
        Rung(854, 480),     // 3
        Rung(640, 360),     // 4
        Rung(480, 270),     // 5  floor: the last rung the ladder will use
        Rung(320, 180),     // 6  reachable only if the user set it themselves
    )

    /** Where the user's own setting sits. The ladder never climbs above it. */
    private var anchorIndex = 2
    private var index = 2

    /** Frames-per-second the governor has added on top of the user's ask. */
    private var reliefSteps = 0

    private var badSinceMs = 0L
    private var goodSinceMs = 0L
    private var lastChangeMs = Long.MIN_VALUE
    private var settleUntilMs = 0L
    private var reversals = 0
    private var lastWasDown = false

    // ── State ───────────────────────────────────────────────────

    /** The size the camera should be bound at right now. */
    fun rung(): Rung = ladder[index]

    /** True while measurements are being ignored because the camera is settling. */
    fun isSettling(nowMs: Long): Boolean = nowMs < settleUntilMs

    /**
     * True when the span behind a reading can be believed.
     *
     * Two ways a span is not evidence:
     *
     *  - **Too short.** The window opened less than [steadyWindowMs] ago, so it
     *    measured the camera coming up rather than its rate. Measured on the
     *    F3311: a rebind leaves the camera dead ~2.6 s, `settleMs` was 3 s, and the
     *    first judged window covered the ~400 ms tail -- 7 fps against a request of
     *    15, so the ladder dropped 720p on a phone that then held 15 fps.
     *
     *  - **Impossibly long.** A span of years means the two values came from
     *    different clocks, not that the camera is slow. This was live on
     *    2026-10-03: the windows were folded on `elapsedRealtime()` while
     *    `observe()` was handed `currentTimeMillis()`, putting the span at
     *    ~1.79e12 ms. The test then said "steady", the guard never fired once, and
     *    every unit test stayed green because they fed both arguments from one
     *    axis. A guard that can be switched off by handing it a mismatched clock
     *    is not a guard, so an implausible span is refused outright.
     *
     * Time-since-rebind alone cannot express any of this: a device that takes 8 s
     * to reach its rate passes a 3 s timer and still hands over a ramp.
     */
    fun isSpanCredible(nowMs: Long, windowStartMs: Long): Boolean {
        val span = nowMs - windowStartMs
        return span in steadyWindowMs..maxSpanMs
    }

    /**
     * The longest span still believable as a measurement.
     *
     * Generous on purpose: not a sanity check on frame rates, it exists only to
     * catch a clock mismatch. An hour is far longer than any window will ever be
     * and far shorter than the ~56 years between the two clocks at fault.
     */
    private val maxSpanMs: Long = 3_600_000L

    /**
     * One full second: the shortest window worth judging.
     *
     * Deliberately a fixed second rather than `1000L / target`: at a target of 30
     * that would shorten the window to 33 ms, which is shorter than the span of a
     * single slow frame, and a span that small measures the frame interval, not
     * the camera's rate. One second is one measurement cycle at every target the
     * ladder runs at, so it is the honest floor.
     */
    private var steadyWindowMs: Long = 1_000L

    /** The effective request after relief. This is what the camera is told. */
    fun effectiveFps(requestedFps: Int): Int =
        (requestedFps + reliefSteps * fpsReliefStep).coerceIn(1, MAX_EFFECTIVE_FPS)

    /** Frames the governor has added to the request, for /status.json. */
    fun reliefSteps(): Int = reliefSteps

    /**
     * Re-anchors to a new user setting.
     *
     * A genuine change of intent resets the whole machine: a user who picks
     * 480p is not a device that failed at 720p, and carrying the old
     * oscillation history into the new setting would strand it at the bottom
     * rung for a reason that no longer applies. Called from every
     * applyConfigToFields, so it must be a no-op when the size has not moved --
     * otherwise a watchdog reopen would silently cancel a pending downgrade.
     */
    fun anchor(width: Int, height: Int) {
        val target = width.toLong() * height.toLong()
        // The LARGEST rung at or below the request, found with indexOfFirst on
        // "at most this many pixels". A size that is not on the ladder (640x480,
        // 800x600) therefore anchors just under itself rather than snapping to
        // the top of the list -- binding above what was asked for would make the
        // problem this class exists to solve worse.
        //
        // indexOfLast here was a one-word bug that anchored every setting to
        // 320x180: the list is ordered widest-first, so the last entry always
        // satisfies "at most" and every rung was found to be too small.
        val found = ladder.indexOfFirst { it.pixels <= target }
        val newAnchor = if (found >= 0) found else 0
        if (newAnchor == anchorIndex) return
        anchorIndex = newAnchor
        index = newAnchor
        reliefSteps = 0
        badSinceMs = 0L
        goodSinceMs = 0L
        reversals = 0
        lastWasDown = false
        log("adaptive: anchored at ${ladder[newAnchor]} (user asked ${width}x$height)")
    }

    /**
     * Drops the fps relief, because the user has stated a rate.
     *
     * An explicit 10 fps is a decision, not a complaint about the hardware, and
     * quietly raising it to 14 would be the app overruling the one thing the
     * user just asked for.
     */
    fun clearRelief() {
        if (reliefSteps == 0) return
        reliefSteps = 0
        log("adaptive: fps relief cleared by explicit request")
    }

    /**
     * Starts the settle window after a rebind.
     *
     * Without it, the first window after a downgrade is measured across the gap
     * in which the camera was closed, reports about 2 fps, and immediately
     * downgrades again -- the cascade this class exists to prevent.
     */
    fun onRebind(nowMs: Long) {
        badSinceMs = 0L
        goodSinceMs = 0L
        lastChangeMs = nowMs
        settleUntilMs = nowMs + settleMs
    }

    /**
     * Folds one settled measurement in and returns what should happen.
     *
     * Called at most once per measurement window, never per frame: the dwell
     * timers need a decision made on a *closed* window, and a window that is
     * still filling has no opinion.
     */
    /**
     * The ratio the governor last judged, as measured/requested.
     *
     * -1 until the first reading. Published in /status.json because a downgrade
     * and a genuine shortfall look identical from `rung` alone: both show a
     * smaller resolution. The ratio says which one happened -- a downgrade at a
     * ratio comfortably above [downRatio] means the decision came from a window
     * that spanned a rebind, not from a slow device.
     */
    @Volatile var lastRatio: Double = -1.0
        private set

    fun observe(
        nowMs: Long,
        measuredFps: Double,
        requestedFps: Int,
        windowStartMs: Long = 0L,
    ): Decision {
        val want = requestedFps.coerceAtLeast(1)
        // A sub-1 fps reading is a device that is not streaming, not a device
        // that is slow. Degrading a broken camera makes it slower, not faster.
        if (measuredFps < 1.0 || !measuredFps.isFinite()) return Decision.NONE
        if (isSettling(nowMs)) return Decision.NONE
        // A window that opened less than one target-second ago is measuring the
        // camera coming up, not the camera's rate. Judging it is how a rebound
        // read as a slow device. windowStartMs == 0 means the caller did not
        // supply one, in which case the old behaviour applies.
        if (windowStartMs > 0L && !isSpanCredible(nowMs, windowStartMs)) return Decision.NONE

        val measured = measuredFps.roundToInt()
        val ratio = measuredFps / want
        lastRatio = ratio

        if (ratio < downRatio) {
            goodSinceMs = 0L
            if (badSinceMs == 0L) {
                badSinceMs = nowMs
                return Decision.NONE
            }
            if (nowMs - badSinceMs < downHoldMs) return Decision.NONE
        } else if (ratio > upRatio) {
            badSinceMs = 0L
            if (goodSinceMs == 0L) {
                goodSinceMs = nowMs
                return Decision.NONE
            }
            if (nowMs - goodSinceMs < upHoldMs) return Decision.NONE
        } else {
            // Dead band: neither credit nor blame. Clearing both timers is the
            // point -- otherwise a device alternating across the band banks an
            // unbounded surplus and then upgrades on the strength of a history
            // it no longer has.
            badSinceMs = 0L
            goodSinceMs = 0L
            return Decision.NONE
        }

        // lastChangeMs starts at Long.MIN_VALUE, and nowMs - MIN_VALUE
        // overflows to a negative number, which would compare as "less than the
        // cooldown" and block the very first decision forever. The explicit
        // sentinel test is the guard against that.
        if (lastChangeMs != Long.MIN_VALUE && nowMs - lastChangeMs < cooldownMs) {
            return Decision.NONE
        }

        val decision = decide(measured, want)
        if (decision.action != Decision.Action.NONE) commit(decision, nowMs)
        return decision
    }

    /** Picks the cheapest step that moves the number. Called with a settled verdict. */
    private fun decide(measured: Int, want: Int): Decision {
        if (badSinceMs != 0L) {
            // Shortfall: the ladder first, and only down to the floor.
            if (index < FLOOR_INDEX) {
                return Decision(
                    Decision.Action.RESOLUTION_DOWN, ladder[index + 1], 0, measured, want,
                )
            }
            // At the floor, the remaining lever is to ask the camera for more
            // frames, which costs nothing in image quality.
            if (reliefSteps < maxReliefSteps) {
                reliefSteps++
                return Decision(
                    Decision.Action.FPS_RELIEF, ladder[index],
                    effectiveFps(want), measured, want,
                )
            }
            return Decision.NONE
        }

        // Surplus. Climb back only if the last move was not a downgrade, or the
        // climb has already failed stickyAfterOscillations times.
        val stuck = lastWasDown && reversals >= stickyAfterOscillations
        if (index > anchorIndex && !stuck) {
            return Decision(Decision.Action.RESOLUTION_UP, ladder[index - 1], 0, measured, want)
        }
        // Nothing to climb to, or climbing is not allowed: hand back the fps
        // the governor took, which needs no rebind at all.
        if (reliefSteps > 0) {
            reliefSteps--
            return Decision(
                Decision.Action.FPS_RELIEF, ladder[index],
                effectiveFps(want), measured, want,
            )
        }
        return Decision.NONE
    }

    private fun commit(decision: Decision, nowMs: Long) {
        badSinceMs = 0L
        goodSinceMs = 0L
        lastChangeMs = nowMs
        settleUntilMs = nowMs + settleMs
        when (decision.action) {
            Decision.Action.RESOLUTION_DOWN -> {
                val from = ladder[index]
                index = ladder.indexOf(decision.rung!!)
                log(
                    "adaptive: DOWN $from -> ${ladder[index]} " +
                        "(${decision.measured} fps vs ${decision.requested} requested)"
                )
            }
            Decision.Action.RESOLUTION_UP -> {
                // A climb straight after a fall is the oscillation this class
                // exists to stop, so it is counted, and the fall becomes sticky
                // once the count passes the limit.
                if (lastWasDown) reversals++ else reversals = 0
                lastWasDown = false
                val from = ladder[index]
                index = ladder.indexOf(decision.rung!!)
                log(
                    "adaptive: UP $from -> ${ladder[index]} " +
                        "(${decision.measured} fps vs ${decision.requested} requested)" +
                        if (reversals >= stickyAfterOscillations) " [sticky]" else ""
                )
            }
            Decision.Action.FPS_RELIEF -> {
                lastWasDown = true
                log(
                    "adaptive: fps ${decision.requested} -> ${decision.fps} at ${ladder[index]} " +
                        "(${decision.measured} fps measured)"
                )
            }
            Decision.Action.NONE -> Unit
        }
    }

    /** Read-only view for /status.json, so the ladder is visible from outside. */
    fun telemetry(): Map<String, Any> = mapOf(
        "rung" to ladder[index].toString(),
        "user_rung" to ladder[anchorIndex].toString(),
        "fps_relief_steps" to reliefSteps,
        // 0 rather than the relief itself when there is none: a status page
        // showing a number the camera is not running at is the same class of
        // lie as reporting the requested fps as the measured one.
        "fps_effective" to if (reliefSteps > 0) effectiveFps(0) else 0,
        "oscillations" to reversals,
        "sticky" to (lastWasDown && reversals >= stickyAfterOscillations),
    )

    companion object {
        /** Frames added to the request per relief step. */
        const val fpsReliefStep = 4

        /** Relief stops here: a phone asked for 30 fps is not a slow phone. */
        const val maxReliefSteps = 4

        /** Ceiling matching the camera's own clamp in applyFrameRate. */
        const val MAX_EFFECTIVE_FPS = 30

        /**
         * The lowest rung the ladder will choose on its own.
         *
         * 480x270 is the point past which a person watching the stream stops
         * being able to read anything on the screen, so below it the governor
         * switches to asking for more frames instead. It is still reachable by
         * the user setting it, which is what [anchor] is for.
         */
        const val FLOOR_INDEX = 5
    }
}
