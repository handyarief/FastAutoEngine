package com.fastauto.engine

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ScreenCaptureService : Service() {

    enum class EvalStatus {
        MATCHED,
        NOT_MATCHED,
        ERR_ENGINE_NOT_READY,
        ERR_CAPTURE_FAILED,
        ERR_INVALID_CONFIG
    }

    data class EvalOutcome(
        val status: EvalStatus,
        val matchedCount: Int = 0,
        val detail: String = "",
        val actualHex1: String = "",
        val actualHex2: String = "",
        val latencyMs: Long = 0L
    )

    /**
     * Kontrak host overlay alat bidik agar siklus hidup overlay menempel pada Service
     * (tidak ikut hancur saat MainActivity ditutup atau dibunuh OS).
     */
    interface PickerOverlayHost {
        fun show(service: ScreenCaptureService)
        fun hide()
        fun onDisplayChanged()
        fun isShowing(): Boolean
    }

    private class ReaderSession(
        val generation: Long,
        val reader: ImageReader
    ) {
        var inFlightOps: Int = 0
        var retired: Boolean = false
        var closed: Boolean = false

        fun closeLocked() {
            if (!closed) {
                closed = true
                try { reader.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
                try { reader.close() } catch (_: Throwable) {}
            }
        }
    }

    private class PickerFrameSnapshot(
        val data: ByteArray,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val pixelStride: Int
    )

    companion object {
        const val ACTION_STOP_SERVICE = "com.fastauto.engine.action.STOP_SERVICE"
        const val ACTION_SHOW_PICKER = "com.fastauto.engine.action.SHOW_PICKER"
        const val ACTION_HIDE_PICKER = "com.fastauto.engine.action.HIDE_PICKER"

        const val EXTRA_RESULT_CODE = "com.fastauto.engine.extra.RESULT_CODE"
        const val EXTRA_DATA = "com.fastauto.engine.extra.DATA"

        const val COLOR_MODE_DUAL_SIMULTANEOUS = ColorEngineMath.COLOR_MODE_DUAL_SIMULTANEOUS
        const val COLOR_MODE_SINGLE = ColorEngineMath.COLOR_MODE_SINGLE
        const val COLOR_MODE_PICK_ONE = ColorEngineMath.COLOR_MODE_PICK_ONE

        const val PICK_ONE_COLOR_1 = ColorEngineMath.PICK_ONE_COLOR_1
        const val PICK_ONE_COLOR_2 = ColorEngineMath.PICK_ONE_COLOR_2

        const val LOGIC_AND = ColorEngineMath.LOGIC_AND
        const val LOGIC_OR = ColorEngineMath.LOGIC_OR

        private const val NOTIFICATION_ID = 1
        private const val ALERT_NOTIFICATION_ID = 2
        private const val CHANNEL_ID = "fastauto_capture_channel"
        private const val ALERT_CHANNEL_ID = "fastauto_alert_channel"

        // Tunggu adaptif: bangun instan dalam belasan ms saat frame tiba,
        // namun tetap tahan layar statis hingga 280 ms dengan compositor nudge di 75 ms.
        private const val ADAPTIVE_FRAME_WAIT_MS = 280L
        private const val NUDGE_TRIGGER_MS = 75L
        private const val NUDGE_REMOVE_DELAY_MS = 24L
        private const val NUDGE_COOLDOWN_MS = 160L
        private const val MAX_FRAME_WAIT_SLICE_MS = 25L

        @Volatile var screenWidth: Int = 0
        @Volatile var screenHeight: Int = 0
        @Volatile var screenDensity: Int = 0
        @Volatile var screenRotation: Int = Surface.ROTATION_0
        @Volatile var capturedContentVisible: Boolean = true

        private val stateLock = Object()
        private val frameLock = Object()
        private val pickerCacheLock = Object()

        @Volatile private var serviceInstance: ScreenCaptureService? = null
        @Volatile private var pickerHostFactory: ((Context) -> PickerOverlayHost)? = null

        private var mediaProjection: MediaProjection? = null
        private var projectionCallback: MediaProjection.Callback? = null
        private var virtualDisplay: VirtualDisplay? = null
        private var currentSession: ReaderSession? = null
        private var sessionGenCounter: Long = 0L

        private var frameThread: HandlerThread? = null
        private var frameHandler: Handler? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        private var pickerActiveFlag: Boolean = false
        private var pickerHoldsReader: Boolean = false
        private var frameCounter: Long = 0L

        private var pickerFrameCache: PickerFrameSnapshot? = null
        private val lastNudgeUptimeMs = AtomicLong(0L)
        private val stateListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()

        private val frameAvailableListener = ImageReader.OnImageAvailableListener {
            synchronized(frameLock) {
                frameCounter++
                frameLock.notifyAll()
            }
        }

        fun registerPickerHostFactory(factory: (Context) -> PickerOverlayHost) {
            pickerHostFactory = factory
        }

        fun addStateListener(listener: (Boolean) -> Unit) {
            stateListeners.add(listener)
        }

        fun removeStateListener(listener: (Boolean) -> Unit) {
            stateListeners.remove(listener)
        }

        private fun notifyEngineStateChanged(ready: Boolean) {
            if (stateListeners.isEmpty()) return
            mainHandler.post {
                for (listener in stateListeners) {
                    try {
                        listener(ready)
                    } catch (_: Throwable) {}
                }
            }
        }

        fun isReady(): Boolean {
            synchronized(stateLock) {
                return mediaProjection != null && virtualDisplay != null && screenWidth > 0 && screenHeight > 0
            }
        }

        fun isPickerOverlayShowing(): Boolean {
            return serviceInstance?.isOverlayShowingInternal() == true
        }

        fun setPickerActive(active: Boolean) {
            synchronized(stateLock) {
                pickerActiveFlag = active
                if (active) {
                    if (!pickerHoldsReader && mediaProjection != null && virtualDisplay != null) {
                        if (ensureCurrentSessionLocked(maxImages = 2) != null) {
                            pickerHoldsReader = true
                        }
                    }
                } else {
                    pickerHoldsReader = false
                    clearPickerFrameCache()
                    val s = currentSession
                    if (s != null && s.inFlightOps <= 0) {
                        retireCurrentSessionLocked()
                    }
                }
            }
        }

        fun clearPickerFrameCache() {
            synchronized(pickerCacheLock) {
                pickerFrameCache = null
            }
        }

        fun evaluateOneShot(
            colorMode: Int,
            pickOneTarget: Int,
            colorLogic: Int,
            x1: Int, y1: Int, rgb1: Int,
            x2: Int, y2: Int, rgb2: Int,
            refWidth: Int, refHeight: Int, refRotation: Int,
            radius: Int, step: Int, tolerance: Int, minMatches: Int
        ): EvalOutcome {
            val startNanos = System.nanoTime()

            val activeMode = when (colorMode) {
                COLOR_MODE_DUAL_SIMULTANEOUS -> COLOR_MODE_DUAL_SIMULTANEOUS
                COLOR_MODE_SINGLE -> COLOR_MODE_SINGLE
                COLOR_MODE_PICK_ONE -> COLOR_MODE_PICK_ONE
                else -> return EvalOutcome(
                    status = EvalStatus.ERR_INVALID_CONFIG,
                    matchedCount = 0,
                    detail = "INVALID_COLOR_MODE",
                    latencyMs = elapsedMsSince(startNanos)
                )
            }

            val useColor1: Boolean
            val useColor2: Boolean
            when (activeMode) {
                COLOR_MODE_SINGLE -> {
                    useColor1 = true
                    useColor2 = false
                }
                COLOR_MODE_PICK_ONE -> {
                    when (pickOneTarget) {
                        PICK_ONE_COLOR_2 -> {
                            useColor1 = false
                            useColor2 = true
                        }
                        PICK_ONE_COLOR_1 -> {
                            useColor1 = true
                            useColor2 = false
                        }
                        else -> return EvalOutcome(
                            status = EvalStatus.ERR_INVALID_CONFIG,
                            matchedCount = 0,
                            detail = "INVALID_PICK_ONE_TARGET",
                            latencyMs = elapsedMsSince(startNanos)
                        )
                    }
                }
                COLOR_MODE_DUAL_SIMULTANEOUS -> {
                    useColor1 = true
                    useColor2 = true
                }
                else -> return EvalOutcome(
                    status = EvalStatus.ERR_INVALID_CONFIG,
                    matchedCount = 0,
                    detail = "INVALID_COLOR_MODE",
                    latencyMs = elapsedMsSince(startNanos)
                )
            }

            val rad = radius.coerceIn(ColorEngineMath.MIN_RADIUS, ColorEngineMath.MAX_RADIUS)
            val stp = step.coerceIn(ColorEngineMath.MIN_STEP, ColorEngineMath.MAX_STEP)
            val tol = tolerance.coerceIn(ColorEngineMath.MIN_TOLERANCE, ColorEngineMath.MAX_TOLERANCE)
            val reqMatches = minMatches.coerceIn(ColorEngineMath.MIN_MATCHES, ColorEngineMath.MAX_MATCHES)

            val deadlineNanos = startNanos + (ADAPTIVE_FRAME_WAIT_MS * 1_000_000L)
            var session: ReaderSession? = null
            var curRot = Surface.ROTATION_0
            var prevFrameSeq = 0L

            synchronized(stateLock) {
                if (mediaProjection == null || virtualDisplay == null || screenWidth <= 0 || screenHeight <= 0) {
                    return EvalOutcome(
                        status = EvalStatus.ERR_ENGINE_NOT_READY,
                        matchedCount = 0,
                        detail = "ENGINE_NOT_READY",
                        latencyMs = elapsedMsSince(startNanos)
                    )
                }
                curRot = screenRotation
                prevFrameSeq = synchronized(frameLock) { frameCounter }
                val s = acquireSessionForOpLocked(maxImages = 2)
                if (s == null) {
                    return EvalOutcome(
                        status = EvalStatus.ERR_CAPTURE_FAILED,
                        matchedCount = 0,
                        detail = "READER_ATTACH_FAILED",
                        latencyMs = elapsedMsSince(startNanos)
                    )
                }
                session = s
            }

            try {
                var activeSession = session!!
                var image: Image? = tryAcquireLatestImage(activeSession)
                var nudgeSent = false

                while (image == null) {
                    val nowNanos = System.nanoTime()
                    val remNanos = deadlineNanos - nowNanos
                    if (remNanos <= 0L) break

                    // Jika terjadi resize/rotasi saat menunggu frame, pindah aman ke sesi terbaru
                    if (isSessionRetired(activeSession)) {
                        releaseSessionForOp(activeSession)
                        session = null
                        val nextSession = synchronized(stateLock) {
                            if (mediaProjection == null || virtualDisplay == null || screenWidth <= 0 || screenHeight <= 0) {
                                null
                            } else {
                                curRot = screenRotation
                                prevFrameSeq = synchronized(frameLock) { frameCounter }
                                acquireSessionForOpLocked(maxImages = 2)
                            }
                        } ?: return EvalOutcome(
                            status = EvalStatus.ERR_ENGINE_NOT_READY,
                            matchedCount = 0,
                            detail = "ENGINE_STOPPED_DURING_CAPTURE",
                            latencyMs = elapsedMsSince(startNanos)
                        )
                        session = nextSession
                        activeSession = nextSession
                        image = tryAcquireLatestImage(activeSession)
                        if (image != null) break
                    }

                    val elapsedMs = (nowNanos - startNanos) / 1_000_000L
                    if (!nudgeSent && elapsedMs >= NUDGE_TRIGGER_MS) {
                        nudgeSent = true
                        val avoidTopLeft = (useColor1 && x1 <= 8 && y1 <= 8) || (useColor2 && x2 <= 8 && y2 <= 8)
                        triggerCompositorNudge(avoidTopLeft)
                    }

                    val waitMs = ((remNanos + 999_999L) / 1_000_000L).coerceIn(1L, MAX_FRAME_WAIT_SLICE_MS)
                    synchronized(frameLock) {
                        if (frameCounter == prevFrameSeq) {
                            try {
                                frameLock.wait(waitMs)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return EvalOutcome(
                                    status = EvalStatus.ERR_CAPTURE_FAILED,
                                    matchedCount = 0,
                                    detail = "INTERRUPTED",
                                    latencyMs = elapsedMsSince(startNanos)
                                )
                            }
                        }
                        prevFrameSeq = frameCounter
                    }
                    image = tryAcquireLatestImage(activeSession)
                }

                val captured = image ?: return EvalOutcome(
                    status = EvalStatus.ERR_CAPTURE_FAILED,
                    matchedCount = 0,
                    detail = "NO_FRESH_FRAME",
                    latencyMs = elapsedMsSince(startNanos)
                )

                return try {
                    val imgW = captured.width
                    val imgH = captured.height
                    if (imgW <= 0 || imgH <= 0) {
                        EvalOutcome(
                            status = EvalStatus.ERR_CAPTURE_FAILED,
                            matchedCount = 0,
                            detail = "INVALID_IMAGE_SIZE",
                            latencyMs = elapsedMsSince(startNanos)
                        )
                    } else {
                        val planes = try { captured.planes } catch (_: Throwable) { null }
                        if (planes == null || planes.isEmpty()) {
                            EvalOutcome(
                                status = EvalStatus.ERR_CAPTURE_FAILED,
                                matchedCount = 0,
                                detail = "EMPTY_PLANES",
                                latencyMs = elapsedMsSince(startNanos)
                            )
                        } else {
                            val plane = planes[0]
                            val buf = plane.buffer
                            val rs = plane.rowStride
                            val ps = plane.pixelStride
                            if (rs <= 0 || ps <= 0) {
                                EvalOutcome(
                                    status = EvalStatus.ERR_CAPTURE_FAILED,
                                    matchedCount = 0,
                                    detail = "INVALID_STRIDE",
                                    latencyMs = elapsedMsSince(startNanos)
                                )
                            } else {
                                val p1 = ColorEngineMath.mapCoordinatePacked(
                                    x1, y1, refWidth, refHeight, refRotation,
                                    imgW, imgH, curRot
                                )
                                val p2 = ColorEngineMath.mapCoordinatePacked(
                                    x2, y2, refWidth, refHeight, refRotation,
                                    imgW, imgH, curRot
                                )
                                val mappedRad = ColorEngineMath.mapRadiusToCurrentBuffer(
                                    rad, refWidth, refHeight, imgW, imgH
                                )

                                val eval = ColorEngineMath.evaluateBufferRoi(
                                    buf = buf,
                                    limit = buf.limit(),
                                    width = imgW,
                                    height = imgH,
                                    rowStride = rs,
                                    pixelStride = ps,
                                    useColor1 = useColor1,
                                    useColor2 = useColor2,
                                    colorLogic = colorLogic,
                                    cx1 = ColorEngineMath.unpackX(p1),
                                    cy1 = ColorEngineMath.unpackY(p1),
                                    rgb1 = rgb1,
                                    cx2 = ColorEngineMath.unpackX(p2),
                                    cy2 = ColorEngineMath.unpackY(p2),
                                    rgb2 = rgb2,
                                    radius = mappedRad,
                                    step = stp,
                                    tolerance = tol,
                                    minMatches = reqMatches
                                )

                                EvalOutcome(
                                    status = if (eval.matched) EvalStatus.MATCHED else EvalStatus.NOT_MATCHED,
                                    matchedCount = eval.matchedCount,
                                    detail = if (eval.matched) "MATCHED" else "NOT_MATCHED",
                                    actualHex1 = eval.actualHex1,
                                    actualHex2 = eval.actualHex2,
                                    latencyMs = elapsedMsSince(startNanos)
                                )
                            }
                        }
                    }
                } finally {
                    try { captured.close() } catch (_: Throwable) {}
                }
            } finally {
                session?.let { releaseSessionForOp(it) }
            }
        }

        /**
         * Membaca warna Hex pada koordinat (x, y) untuk alat bidik.
         * Menggunakan Picker Frame Cache nol-lag selama alat bidik aktif agar geser crosshair
         * dan D-pad 1 piksel tidak pernah macet atau menampilkan "N/A" di layar statis.
         */
        fun getPixelHex(x: Int, y: Int, forceFresh: Boolean = false): String? {
            var session: ReaderSession? = null
            var prevSeq = 0L
            var pickerMode = false
            var curW = 0
            var curH = 0

            synchronized(stateLock) {
                if (mediaProjection == null || virtualDisplay == null || screenWidth <= 0 || screenHeight <= 0) {
                    return null
                }
                pickerMode = pickerHoldsReader
                curW = screenWidth
                curH = screenHeight
                prevSeq = synchronized(frameLock) { frameCounter }
                session = acquireSessionForOpLocked(maxImages = 2) ?: return null
            }

            val activeSession = session!!
            try {
                // 1. Ambil frame segar secara non-blocking terlebih dahulu jika tersedia
                var img: Image? = tryAcquireLatestImage(activeSession)
                if (img != null) {
                    return try {
                        if (pickerMode) {
                            updatePickerFrameCache(img)
                        }
                        readRgbHexFromImage(img, x, y)
                    } finally {
                        try { img.close() } catch (_: Throwable) {}
                    }
                }

                // 2. Jalur cepat nol-lag (< 0.1 ms) saat layar diam dan cache alat bidik sudah siap
                if (pickerMode && !forceFresh) {
                    val cachedHex = readFromPickerFrameCache(x, y, curW, curH)
                    if (cachedHex != null) return cachedHex
                }

                // 3. Tunggu frame baru secara adaptif + compositor nudge jika cache belum ada / forceFresh
                val startNanos = System.nanoTime()
                val deadlineNanos = startNanos + (ADAPTIVE_FRAME_WAIT_MS * 1_000_000L)
                var nudgeSent = false

                while (img == null) {
                    val nowNanos = System.nanoTime()
                    val remNanos = deadlineNanos - nowNanos
                    if (remNanos <= 0L || isSessionRetired(activeSession)) break

                    val elapsedMs = (nowNanos - startNanos) / 1_000_000L
                    if (!nudgeSent && elapsedMs >= NUDGE_TRIGGER_MS) {
                        nudgeSent = true
                        triggerCompositorNudge(avoidTopLeft = (x <= 8 && y <= 8))
                    }

                    val waitMs = ((remNanos + 999_999L) / 1_000_000L).coerceIn(1L, MAX_FRAME_WAIT_SLICE_MS)
                    synchronized(frameLock) {
                        if (frameCounter == prevSeq) {
                            try {
                                frameLock.wait(waitMs)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return null
                            }
                        }
                        prevSeq = frameCounter
                    }
                    img = tryAcquireLatestImage(activeSession)
                }

                val target = img
                if (target != null) {
                    return try {
                        if (pickerMode) {
                            updatePickerFrameCache(target)
                        }
                        readRgbHexFromImage(target, x, y)
                    } finally {
                        try { target.close() } catch (_: Throwable) {}
                    }
                }

                // 4. Fallback ke cache terakhir yang masih valid agar alat bidik tidak berkedip "N/A"
                if (pickerMode) {
                    return readFromPickerFrameCache(x, y, curW, curH)
                }
                return null
            } finally {
                releaseSessionForOp(activeSession)
            }
        }

        fun parseHexToIntOrNull(hex: String?): Int? =
            ColorEngineMath.parseHexToIntOrNull(hex)

        fun mapCoordinateToCurrentBuffer(
            x: Int,
            y: Int,
            refW: Int,
            refH: Int,
            refRot: Int,
            bufW: Int,
            bufH: Int,
            bufRot: Int
        ): Pair<Int, Int> =
            ColorEngineMath.mapCoordinateToCurrentBuffer(x, y, refW, refH, refRot, bufW, bufH, bufRot)

        private fun elapsedMsSince(startNanos: Long): Long =
            ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)

        private fun updatePickerFrameCache(img: Image) {
            try {
                val planes = img.planes
                if (planes.isEmpty()) return
                val plane = planes[0]
                val buf = plane.buffer
                val size = buf.limit()
                val w = img.width
                val h = img.height
                val rs = plane.rowStride
                val ps = plane.pixelStride
                if (w <= 0 || h <= 0 || rs <= 0 || ps <= 0 || size <= 0) return

                synchronized(pickerCacheLock) {
                    val existing = pickerFrameCache
                    val targetArray = if (existing != null && existing.data.size == size) {
                        existing.data
                    } else {
                        ByteArray(size)
                    }
                    val dup = buf.duplicate()
                    dup.position(0)
                    dup.limit(size)
                    dup.get(targetArray, 0, size)
                    pickerFrameCache = PickerFrameSnapshot(targetArray, w, h, rs, ps)
                }
            } catch (_: Throwable) {}
        }

        private fun readFromPickerFrameCache(x: Int, y: Int, expectedW: Int, expectedH: Int): String? {
            synchronized(pickerCacheLock) {
                val snap = pickerFrameCache ?: return null
                if (expectedW > 0 && expectedH > 0 && (snap.width != expectedW || snap.height != expectedH)) {
                    return null
                }
                return ColorEngineMath.readRgbHexFromByteArray(
                    data = snap.data,
                    width = snap.width,
                    height = snap.height,
                    rowStride = snap.rowStride,
                    pixelStride = snap.pixelStride,
                    x = x,
                    y = y
                )
            }
        }

        private fun readRgbHexFromImage(img: Image, x: Int, y: Int): String? {
            return try {
                val planes = img.planes
                if (planes.isEmpty()) return null
                val plane = planes[0]
                val buf = plane.buffer
                ColorEngineMath.readRgbHexFromBuffer(
                    buf = buf,
                    limit = buf.limit(),
                    width = img.width,
                    height = img.height,
                    rowStride = plane.rowStride,
                    pixelStride = plane.pixelStride,
                    x = x,
                    y = y
                )
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Memicu penyegaran SurfaceFlinger super-ringan (overlay 1x1 piksel alpha 1/255 selama 24 ms)
         * khusus saat layar 100% statis dan belum ada frame masuk, tanpa pernah mengaktifkan polling idle.
         */
        private fun triggerCompositorNudge(avoidTopLeft: Boolean) {
            val svc = serviceInstance ?: return
            val ctx = svc.applicationContext
            if (!Settings.canDrawOverlays(ctx)) return

            val now = SystemClock.uptimeMillis()
            val prev = lastNudgeUptimeMs.get()
            if (now - prev < NUDGE_COOLDOWN_MS) return
            if (!lastNudgeUptimeMs.compareAndSet(prev, now)) return

            mainHandler.post {
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
                val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val nudgeView = View(ctx).apply {
                    setBackgroundColor(0x01000000)
                }

                val params = WindowManager.LayoutParams(
                    1,
                    1,
                    overlayType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = if (avoidTopLeft) {
                        Gravity.BOTTOM or Gravity.END
                    } else {
                        Gravity.TOP or Gravity.START
                    }
                    x = 0
                    y = 0
                }

                val added = try {
                    wm.addView(nudgeView, params)
                    true
                } catch (_: Throwable) {
                    false
                }

                if (added) {
                    mainHandler.postDelayed({
                        try {
                            wm.removeViewImmediate(nudgeView)
                        } catch (_: Throwable) {
                            try { wm.removeView(nudgeView) } catch (_: Throwable) {}
                        }
                    }, NUDGE_REMOVE_DELAY_MS)
                }
            }
        }

        private fun isSessionRetired(session: ReaderSession): Boolean {
            synchronized(stateLock) {
                return session.retired || session.closed
            }
        }

        private fun tryAcquireLatestImage(session: ReaderSession): Image? {
            if (isSessionRetired(session)) return null
            return try {
                session.reader.acquireLatestImage()
            } catch (_: Throwable) {
                null
            }
        }

        private fun ensureCurrentSessionLocked(maxImages: Int): ReaderSession? {
            val vd = virtualDisplay ?: return null
            if (mediaProjection == null) return null
            val w = screenWidth
            val h = screenHeight
            if (w <= 0 || h <= 0) return null

            val existing = currentSession
            if (existing != null && !existing.retired && !existing.closed) {
                return existing
            }

            val reader = try {
                ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, maxImages)
            } catch (_: Throwable) {
                return null
            }

            reader.setOnImageAvailableListener(frameAvailableListener, frameHandler)
            val created = ReaderSession(++sessionGenCounter, reader)
            currentSession = created

            return try {
                vd.setSurface(reader.surface)
                created
            } catch (_: Throwable) {
                currentSession = null
                created.retired = true
                created.closeLocked()
                null
            }
        }

        private fun acquireSessionForOpLocked(maxImages: Int): ReaderSession? {
            val session = ensureCurrentSessionLocked(maxImages) ?: return null
            session.inFlightOps++
            return session
        }

        private fun releaseSessionForOp(session: ReaderSession) {
            synchronized(stateLock) {
                if (session.inFlightOps > 0) {
                    session.inFlightOps--
                }
                if (session.inFlightOps <= 0) {
                    session.inFlightOps = 0
                    if (session.retired) {
                        session.closeLocked()
                    } else if (session === currentSession && !pickerHoldsReader) {
                        retireCurrentSessionLocked()
                    }
                }
            }
        }

        private fun retireCurrentSessionLocked() {
            try { virtualDisplay?.setSurface(null) } catch (_: Throwable) {}
            val session = currentSession
            currentSession = null
            if (session != null) {
                session.retired = true
                try { session.reader.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
                if (session.inFlightOps <= 0) {
                    session.closeLocked()
                }
            }
        }
    }

    private var displayManager: DisplayManager? = null
    private val pickerHostLock = Object()
    private var pickerHost: PickerOverlayHost? = null
    private var lastOverlayW: Int = 0
    private var lastOverlayH: Int = 0
    private var lastOverlayRot: Int = Surface.ROTATION_0
    private val userInitiatedStop = AtomicBoolean(false)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                syncDisplayMetrics()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceInstance = this
        userInitiatedStop.set(false)
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        displayManager?.registerDisplayListener(displayListener, mainHandler)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                userInitiatedStop.set(true)
                hidePickerOverlayInternal(releaseHost = true)
                shutdownServiceCompletely()
                return START_NOT_STICKY
            }
            ACTION_SHOW_PICKER -> {
                showPickerOverlayInternal()
                return START_NOT_STICKY
            }
            ACTION_HIDE_PICKER -> {
                hidePickerOverlayInternal()
                if (!isReady()) {
                    stopSelf()
                }
                return START_NOT_STICKY
            }
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode == Activity.RESULT_OK && data != null) {
            userInitiatedStop.set(false)
            cancelRevokedAlertNotification()
            try {
                startForegroundNotification()
                val ok = startProjection(resultCode, data)
                if (!ok) {
                    userInitiatedStop.set(true)
                    shutdownServiceCompletely()
                }
            } catch (_: Throwable) {
                userInitiatedStop.set(true)
                shutdownServiceCompletely()
            }
        } else if (!isReady() && !isOverlayShowingInternal()) {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncDisplayMetrics()
    }

    private fun isOverlayShowingInternal(): Boolean {
        val host = synchronized(pickerHostLock) { pickerHost }
        return host?.isShowing() == true
    }

    private fun showPickerOverlayInternal() {
        val showAction = Runnable {
            val host = synchronized(pickerHostLock) {
                pickerHost ?: (pickerHostFactory?.invoke(this) ?: FloatingPickerController(this)).also {
                    pickerHost = it
                }
            }
            val (size, meta) = readDisplayMetrics()
            lastOverlayW = size.first
            lastOverlayH = size.second
            lastOverlayRot = meta.second
            try {
                host.show(this)
            } catch (_: Throwable) {}
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showAction.run()
        } else {
            mainHandler.post(showAction)
        }
    }

    private fun hidePickerOverlayInternal(releaseHost: Boolean = false) {
        val host = synchronized(pickerHostLock) {
            val current = pickerHost
            if (releaseHost) {
                pickerHost = null
            }
            current
        } ?: return

        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                host.hide()
            } catch (_: Throwable) {}
        } else {
            mainHandler.post {
                try {
                    host.hide()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun notifyOverlayDisplayChanged() {
        val host = synchronized(pickerHostLock) { pickerHost } ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                if (host.isShowing()) host.onDisplayChanged()
            } catch (_: Throwable) {}
        } else {
            mainHandler.post {
                try {
                    if (host.isShowing()) host.onDisplayChanged()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun readDisplayMetrics(): Pair<Pair<Int, Int>, Pair<Int, Int>> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = displayManager ?: (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
        val densityDpi = resources.configuration.densityDpi.coerceAtLeast(120)
        val rotation = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: wm.defaultDisplay.rotation
            }
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }

        val size = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Pair(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1))
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            Pair(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
        }

        return Pair(size, Pair(densityDpi, rotation))
    }

    private fun syncDisplayMetrics() {
        val (size, meta) = readDisplayMetrics()
        val (w, h) = size
        val (dpi, rot) = meta
        val notifiedByProjection = applyResize(w, h, dpi, rot)
        if (!notifiedByProjection && isOverlayShowingInternal()) {
            if (w != lastOverlayW || h != lastOverlayH || rot != lastOverlayRot) {
                lastOverlayW = w
                lastOverlayH = h
                lastOverlayRot = rot
                notifyOverlayDisplayChanged()
            }
        }
    }

    private fun applyResize(newW: Int, newH: Int, newDpi: Int, newRot: Int): Boolean {
        if (newW <= 0 || newH <= 0) return false
        var changed = false
        synchronized(stateLock) {
            val vd = virtualDisplay ?: return false
            if (newW == screenWidth && newH == screenHeight && newDpi == screenDensity && newRot == screenRotation) {
                return false
            }
            changed = true
            screenWidth = newW
            screenHeight = newH
            screenDensity = newDpi
            screenRotation = newRot

            clearPickerFrameCache()
            val hadSession = (currentSession != null)
            if (hadSession) {
                retireCurrentSessionLocked()
            }

            try {
                vd.resize(newW, newH, newDpi)
            } catch (_: Throwable) {}

            if (pickerHoldsReader) {
                ensureCurrentSessionLocked(maxImages = 2)
            }
        }

        if (changed) {
            lastOverlayW = newW
            lastOverlayH = newH
            lastOverlayRot = newRot
            synchronized(frameLock) {
                frameLock.notifyAll()
            }
            notifyOverlayDisplayChanged()
        }
        return changed
    }

    private fun startProjection(resultCode: Int, data: Intent): Boolean {
        stopProjection()

        val (size, meta) = readDisplayMetrics()
        val (w, h) = size
        val (dpi, rot) = meta

        val thread = HandlerThread("FastColorFrameThread", Process.THREAD_PRIORITY_DISPLAY)
        thread.start()
        val handler = Handler(thread.looper)

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpManager.getMediaProjection(resultCode, data) ?: run {
            try { thread.quitSafely() } catch (_: Throwable) {}
            return false
        }

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                val revokedBySystem = !userInitiatedStop.get()
                if (revokedBySystem) {
                    showRevokedAlertNotification()
                }
                hidePickerOverlayInternal(releaseHost = true)
                shutdownServiceCompletely()
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                val (_, metaNow) = readDisplayMetrics()
                applyResize(width, height, metaNow.first, metaNow.second)
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                capturedContentVisible = isVisible
            }
        }
        projection.registerCallback(cb, handler)

        val vd = projection.createVirtualDisplay(
            "FastAutoColorEngine",
            w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null,
            null,
            handler
        ) ?: run {
            try { projection.unregisterCallback(cb) } catch (_: Throwable) {}
            try { projection.stop() } catch (_: Throwable) {}
            try { thread.quitSafely() } catch (_: Throwable) {}
            return false
        }

        synchronized(stateLock) {
            screenWidth = w
            screenHeight = h
            screenDensity = dpi
            screenRotation = rot
            capturedContentVisible = true
            frameThread = thread
            frameHandler = handler
            projectionCallback = cb
            mediaProjection = projection
            virtualDisplay = vd

            if (pickerActiveFlag && !pickerHoldsReader) {
                if (ensureCurrentSessionLocked(maxImages = 2) != null) {
                    pickerHoldsReader = true
                }
            }
        }
        notifyEngineStateChanged(true)
        return true
    }

    private fun shutdownServiceCompletely() {
        stopProjection()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {}
        stopSelf()
    }

    private fun stopProjection() {
        val threadToQuit: HandlerThread?
        val vdToRelease: VirtualDisplay?
        val mpToStop: MediaProjection?
        val cbToUnregister: MediaProjection.Callback?
        val wasReady: Boolean

        synchronized(stateLock) {
            wasReady = (mediaProjection != null && virtualDisplay != null)
            pickerHoldsReader = false
            clearPickerFrameCache()
            retireCurrentSessionLocked()

            vdToRelease = virtualDisplay
            virtualDisplay = null
            cbToUnregister = projectionCallback
            projectionCallback = null
            mpToStop = mediaProjection
            mediaProjection = null
            threadToQuit = frameThread
            frameThread = null
            frameHandler = null
        }

        synchronized(frameLock) {
            frameLock.notifyAll()
        }

        try { vdToRelease?.release() } catch (_: Throwable) {}
        if (mpToStop != null && cbToUnregister != null) {
            try { mpToStop.unregisterCallback(cbToUnregister) } catch (_: Throwable) {}
        }
        try { mpToStop?.stop() } catch (_: Throwable) {}
        try { threadToQuit?.quitSafely() } catch (_: Throwable) {}

        if (wasReady) {
            notifyEngineStateChanged(false)
        }
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "FastAuto Area Engine",
                NotificationManager.IMPORTANCE_MIN
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FastAuto Area Engine")
            .setContentText("One-Shot Area Color Scanner (True-Idle)")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showRevokedAlertNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val alertChannel = NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "Peringatan Status Mesin",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(alertChannel)
            }

            val launchIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = PendingIntent.getActivity(this, 100, launchIntent, piFlags)

            val alertNotif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setContentTitle("FastAuto Engine Dihentikan Sistem")
                .setContentText("Izin rekam layar dicabut OS. Ketuk untuk mengaktifkan ulang.")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            nm.notify(ALERT_NOTIFICATION_ID, alertNotif)
        } catch (_: Throwable) {}
    }

    private fun cancelRevokedAlertNotification() {
        try {
            getSystemService(NotificationManager::class.java)?.cancel(ALERT_NOTIFICATION_ID)
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        userInitiatedStop.set(true)
        try { displayManager?.unregisterDisplayListener(displayListener) } catch (_: Throwable) {}
        hidePickerOverlayInternal(releaseHost = true)
        stopProjection()
        if (serviceInstance === this) {
            serviceInstance = null
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
