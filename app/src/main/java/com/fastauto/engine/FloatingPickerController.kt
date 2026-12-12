package com.fastauto.engine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Controller overlay alat bidik (Panel Kontrol, Crosshair Berlubang, D-Pad 1px)
 * yang berjalan di bawah siklus hidup ScreenCaptureService.
 *
 * Keunggulan V3.0:
 * - Tahan background: tetap hidup meski MainActivity ditutup atau dibunuh OS.
 * - Zero-Lag: memanfaatkan Picker Frame Cache milik ScreenCaptureService saat menggeser.
 * - Anti-Hex Basi: mengunci konsistensi (X, Y, Hex) dan menolak simpan jika pembacaan gagal (N/A).
 * - Akurat Lintas Orientasi: menyimpan snapshot resolusi & rotasi per slot Area 1 & Area 2.
 */
class FloatingPickerController(context: Context) : ScreenCaptureService.PickerOverlayHost {

    companion object {
        const val PREFS_NAME = "fast_auto_prefs"

        const val KEY_X1 = "picked_x"
        const val KEY_Y1 = "picked_y"
        const val KEY_HEX1 = "picked_hex"
        const val KEY_REF_W1 = "picked_ref_w"
        const val KEY_REF_H1 = "picked_ref_h"
        const val KEY_REF_ROT1 = "picked_ref_rot"

        const val KEY_X2 = "picked_x2"
        const val KEY_Y2 = "picked_y2"
        const val KEY_HEX2 = "picked_hex2"
        const val KEY_REF_W2 = "picked_ref_w2"
        const val KEY_REF_H2 = "picked_ref_h2"
        const val KEY_REF_ROT2 = "picked_ref_rot2"

        private const val SAMPLE_THROTTLE_MS = 40L
        private const val DELAYED_FRESH_SAMPLE_MS = 45L
        private const val MAX_FORCE_SAMPLE_RETRIES = 8
    }

    private val appContext: Context = context.applicationContext
    private val uiHandler = Handler(Looper.getMainLooper())

    private var hostService: ScreenCaptureService? = null
    private var pickerExecutor: ExecutorService? = null
    private val isSamplingInFlight = AtomicBoolean(false)
    private val sampleSeq = AtomicLong(0L)
    private var lastSampleUptimeMs = 0L

    private var floatingView: View? = null
    private var crosshairView: View? = null
    private var dpadView: View? = null

    private var panelParamsRef: WindowManager.LayoutParams? = null
    private var cParamsRef: WindowManager.LayoutParams? = null
    private var dpadParamsRef: WindowManager.LayoutParams? = null

    private var infoTvRef: TextView? = null
    private var hexTvRef: TextView? = null
    private var colorPreviewDrawable: GradientDrawable? = null

    private var repeatRunnable: Runnable? = null
    private var delayedSampleRunnable: Runnable? = null

    private var lastPickedX = 360
    private var lastPickedY = 800
    private var lastPickedHex = "#FF0000"
    private var hasValidHexSample = false
    private var lastSampledX = -1
    private var lastSampledY = -1

    private var statusOffsetX = 0
    private var statusOffsetY = 0

    private val engineStateListener: (Boolean) -> Unit = { ready ->
        if (isShowing()) {
            if (ready) {
                ScreenCaptureService.setPickerActive(true)
            }
            syncAndRefreshFromCrosshair(forceSample = true, forceFreshFrame = ready)
        }
    }

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).toInt()

    private fun crosshairSizePx(): Int = dp(48).coerceAtLeast(36)

    private fun getWindowManager(): WindowManager =
        appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private fun getExactScreenSize(): Pair<Int, Int> {
        val wm = getWindowManager()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            Pair(b.width().coerceAtLeast(1), b.height().coerceAtLeast(1))
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            Pair(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1))
        }
    }

    private fun getCurrentDisplayRotation(): Int {
        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                    ?: getWindowManager().defaultDisplay.rotation
            }
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }
    }

    private fun getCurrentBufferReference(): Triple<Int, Int, Int> {
        val bufW = ScreenCaptureService.screenWidth
        val bufH = ScreenCaptureService.screenHeight
        if (bufW > 0 && bufH > 0) {
            return Triple(bufW, bufH, ScreenCaptureService.screenRotation)
        }
        val (physW, physH) = getExactScreenSize()
        return Triple(physW, physH, getCurrentDisplayRotation())
    }

    private fun applyCutoutMode(params: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun ensureExecutor(): ExecutorService {
        val existing = pickerExecutor
        if (existing != null && !existing.isShutdown) return existing
        return Executors.newSingleThreadExecutor { r ->
            Thread(r, "FastPickerSampleThread").apply { isDaemon = true }
        }.also { pickerExecutor = it }
    }

    override fun isShowing(): Boolean = floatingView != null

    override fun show(service: ScreenCaptureService) {
        hostService = service
        if (floatingView != null) {
            syncAndRefreshFromCrosshair(forceSample = true, forceFreshFrame = true)
            return
        }
        if (!Settings.canDrawOverlays(appContext)) {
            Toast.makeText(
                appContext,
                "Izin overlay diperlukan untuk menampilkan alat bidik",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val (w, h) = getExactScreenSize()
        lastPickedX = prefs.getInt(KEY_X1, w / 2).coerceAtLeast(0)
        lastPickedY = prefs.getInt(KEY_Y1, h / 2).coerceAtLeast(0)
        lastPickedHex = ColorEngineMath.normalizeHexOrDefault(prefs.getString(KEY_HEX1, "#FF0000"), "#FF0000")
        hasValidHexSample = false
        lastSampledX = -1
        lastSampledY = -1

        val wm = getWindowManager()
        ensureExecutor()
        ScreenCaptureService.setPickerActive(true)
        ScreenCaptureService.addStateListener(engineStateListener)

        try {
            showControlPanel(wm)
            showHollowCrosshair(wm)
            showDraggableJoystick(wm)
            syncAndRefreshFromCrosshair(forceSample = true, forceFreshFrame = true)
        } catch (_: Throwable) {
            hide()
            Toast.makeText(appContext, "Gagal menampilkan overlay alat bidik", Toast.LENGTH_SHORT).show()
        }
    }

    override fun hide() {
        ScreenCaptureService.removeStateListener(engineStateListener)
        ScreenCaptureService.setPickerActive(false)
        stopRepeatMove()
        delayedSampleRunnable?.let { uiHandler.removeCallbacks(it) }
        delayedSampleRunnable = null
        uiHandler.removeCallbacksAndMessages(null)
        sampleSeq.incrementAndGet()
        isSamplingInFlight.set(false)

        val wm = getWindowManager()
        crosshairView?.let {
            it.setOnTouchListener(null)
            try { wm.removeViewImmediate(it) } catch (_: Throwable) {
                try { wm.removeView(it) } catch (_: Throwable) {}
            }
            crosshairView = null
        }
        floatingView?.let {
            it.setOnTouchListener(null)
            try { wm.removeViewImmediate(it) } catch (_: Throwable) {
                try { wm.removeView(it) } catch (_: Throwable) {}
            }
            floatingView = null
        }
        dpadView?.let {
            it.setOnTouchListener(null)
            try { wm.removeViewImmediate(it) } catch (_: Throwable) {
                try { wm.removeView(it) } catch (_: Throwable) {}
            }
            dpadView = null
        }

        panelParamsRef = null
        cParamsRef = null
        dpadParamsRef = null
        infoTvRef = null
        hexTvRef = null
        colorPreviewDrawable = null
        hasValidHexSample = false
        lastSampledX = -1
        lastSampledY = -1

        pickerExecutor?.shutdownNow()
        pickerExecutor = null

        val svc = hostService
        hostService = null
        if (svc != null && !ScreenCaptureService.isReady()) {
            try { svc.stopSelf() } catch (_: Throwable) {}
        }
    }

    override fun onDisplayChanged() {
        if (!isShowing()) return
        val wm = getWindowManager()
        val (maxW, maxH) = getExactScreenSize()
        val sizePx = crosshairSizePx()

        cParamsRef?.let { cp ->
            cp.x = cp.x.coerceIn(0, (maxW - sizePx).coerceAtLeast(0))
            cp.y = cp.y.coerceIn(0, (maxH - sizePx).coerceAtLeast(0))
            crosshairView?.let { cv ->
                try { wm.updateViewLayout(cv, cp) } catch (_: Throwable) {}
            }
        }

        panelParamsRef?.let { pp ->
            val pW = (floatingView?.width ?: dp(215)).coerceAtLeast(dp(140))
            val pH = (floatingView?.height ?: dp(90)).coerceAtLeast(dp(60))
            pp.x = pp.x.coerceIn(0, (maxW - pW).coerceAtLeast(0))
            pp.y = pp.y.coerceIn(0, (maxH - pH).coerceAtLeast(0))
            floatingView?.let { fv ->
                try { wm.updateViewLayout(fv, pp) } catch (_: Throwable) {}
            }
        }

        dpadParamsRef?.let { dpParams ->
            val dW = (dpadView?.width ?: dp(120)).coerceAtLeast(dp(90))
            val dH = (dpadView?.height ?: dp(120)).coerceAtLeast(dp(90))
            dpParams.x = dpParams.x.coerceIn(0, (maxW - dW).coerceAtLeast(0))
            dpParams.y = dpParams.y.coerceIn(0, (maxH - dH).coerceAtLeast(0))
            dpadView?.let { dv ->
                try { wm.updateViewLayout(dv, dpParams) } catch (_: Throwable) {}
            }
        }

        syncAndRefreshFromCrosshair(forceSample = true, forceFreshFrame = true)
    }

    private fun showControlPanel(wm: WindowManager) {
        val panel = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6141414"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1).coerceAtLeast(2), Color.parseColor("#00E676"))
            }
        }

        val topRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val initialColor = try {
            Color.parseColor(lastPickedHex)
        } catch (_: Throwable) {
            Color.RED
        }

        val swatchBg = GradientDrawable().apply {
            setColor(initialColor)
            cornerRadius = dp(6).toFloat()
            setStroke(dp(2), Color.WHITE)
        }
        colorPreviewDrawable = swatchBg

        val colorPreview = View(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                setMargins(0, 0, dp(8), 0)
            }
            background = swatchBg
        }

        val textCol = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val infoTv = TextView(appContext).apply {
            text = "X: $lastPickedX   Y: $lastPickedY"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor("#E0E0E0"))
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setSingleLine(true)
        }
        infoTvRef = infoTv

        val hexTv = TextView(appContext).apply {
            text = if (ScreenCaptureService.isReady()) "..." else "MESIN MATI"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor("#00E676"))
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setSingleLine(true)
        }
        hexTvRef = hexTv

        textCol.addView(infoTv)
        textCol.addView(hexTv)

        val closeBtn = TextView(appContext).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#C62828"))
                cornerRadius = dp(6).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                setMargins(dp(6), 0, 0, 0)
            }
            setOnClickListener { hide() }
        }

        topRow.addView(colorPreview)
        topRow.addView(textCol)
        topRow.addView(closeBtn)

        val btnRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, dp(6), 0, 0)
            }
        }

        val saveBtn1 = TextView(appContext).apply {
            text = "🎯 Area 1"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E88E5"))
                cornerRadius = dp(6).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(4), 0)
            }
            setOnClickListener { saveAreaSlot(1) }
        }

        val saveBtn2 = TextView(appContext).apply {
            text = "🎯 Area 2"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#8E24AA"))
                cornerRadius = dp(6).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, 0, 0)
            }
            setOnClickListener { saveAreaSlot(2) }
        }

        btnRow.addView(saveBtn1)
        btnRow.addView(saveBtn2)

        panel.addView(topRow)
        panel.addView(btnRow)

        val (physW, physH) = getExactScreenSize()
        val panelW = dp(215).coerceAtMost((physW - dp(24)).coerceAtLeast(dp(140)))

        val params = WindowManager.LayoutParams(
            panelW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(100).coerceAtMost((physH - dp(120)).coerceAtLeast(0))
            applyCutoutMode(this)
        }
        panelParamsRef = params

        makeDraggable(panel, params, wm, refreshOnMove = false)
        wm.addView(panel, params)
        floatingView = panel
    }

    private fun showHollowCrosshair(wm: WindowManager) {
        val sizePx = crosshairSizePx()
        val target = object : View(appContext) {
            private val paintRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.YELLOW
                style = Paint.Style.STROKE
                strokeWidth = dp(2).toFloat().coerceAtLeast(2f)
            }
            private val paintLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#00E676")
                style = Paint.Style.STROKE
                strokeWidth = dp(2).toFloat().coerceAtLeast(2f)
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val cx = width / 2f
                val cy = height / 2f
                val ringRadius = (sizePx * 0.23f).coerceAtLeast(8f)
                val gap = (sizePx * 0.18f).coerceAtLeast(6f)
                canvas.drawCircle(cx, cy, ringRadius, paintRing)

                canvas.drawLine(0f, cy, cx - gap, cy, paintLine)
                canvas.drawLine(cx + gap, cy, width.toFloat(), cy, paintLine)
                canvas.drawLine(cx, 0f, cx, cy - gap, paintLine)
                canvas.drawLine(cx, cy + gap, cx, height.toFloat(), paintLine)
            }
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val (physW, physH) = getExactScreenSize()
        val bufW = if (ScreenCaptureService.screenWidth > 0) ScreenCaptureService.screenWidth else physW
        val bufH = if (ScreenCaptureService.screenHeight > 0) ScreenCaptureService.screenHeight else physH
        val initPhysX = ((lastPickedX.toLong() * physW) / bufW).toInt().coerceIn(0, physW - 1)
        val initPhysY = ((lastPickedY.toLong() * physH) / bufH).toInt().coerceIn(0, physH - 1)

        val cParams = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayWindowType(),
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initPhysX - sizePx / 2
            y = initPhysY - sizePx / 2
            applyCutoutMode(this)
        }
        cParamsRef = cParams

        target.setOnTouchListener(object : View.OnTouchListener {
            var initX = 0
            var initY = 0
            var touchX = 0f
            var touchY = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = cParams.x
                        initY = cParams.y
                        touchX = e.rawX
                        touchY = e.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        cParams.x = initX + (e.rawX - touchX).toInt()
                        cParams.y = initY + (e.rawY - touchY).toInt()
                        try { wm.updateViewLayout(target, cParams) } catch (_: Throwable) {}
                        syncAndRefreshFromCrosshair(forceSample = false, forceFreshFrame = false)
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        cParams.x = initX + (e.rawX - touchX).toInt()
                        cParams.y = initY + (e.rawY - touchY).toInt()
                        try { wm.updateViewLayout(target, cParams) } catch (_: Throwable) {}
                        syncAndRefreshFromCrosshair(forceSample = true, forceFreshFrame = true)
                        return true
                    }
                }
                return false
            }
        })

        wm.addView(target, cParams)
        crosshairView = target
    }

    private fun showDraggableJoystick(wm: WindowManager) {
        if (dpadView != null) return

        val (physW, physH) = getExactScreenSize()
        val btnSize = dp(32)
        val gap = dp(2)
        val approxDpadW = (btnSize * 3) + (gap * 6) + dp(12)
        val safeX = (physW - approxDpadW - dp(8)).coerceAtLeast(dp(8))
        val safeY = dp(100).coerceAtMost((physH - dp(150)).coerceAtLeast(dp(8)))

        val dpadParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = safeX
            y = safeY
            applyCutoutMode(this)
        }
        dpadParamsRef = dpadParams

        val container = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D9181818"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1).coerceAtLeast(2), Color.parseColor("#00E676"))
            }
        }

        fun createDirBtn(symbol: String, dx: Int, dy: Int): TextView {
            return TextView(appContext).apply {
                text = symbol
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                val normalBg = GradientDrawable().apply {
                    setColor(Color.parseColor("#2C2C2C"))
                    cornerRadius = dp(7).toFloat()
                    setStroke(1, Color.parseColor("#555555"))
                }
                val pressedBg = GradientDrawable().apply {
                    setColor(Color.parseColor("#00897B"))
                    cornerRadius = dp(7).toFloat()
                }
                background = normalBg
                layoutParams = LinearLayout.LayoutParams(btnSize, btnSize).apply {
                    setMargins(gap, gap, gap, gap)
                }

                setOnTouchListener { v, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            v.background = pressedBg
                            moveCrosshairBy(dx, dy, finalStep = false)
                            stopRepeatMove()
                            repeatRunnable = object : Runnable {
                                override fun run() {
                                    moveCrosshairBy(dx, dy, finalStep = false)
                                    uiHandler.postDelayed(this, 45L)
                                }
                            }
                            uiHandler.postDelayed(repeatRunnable!!, 300L)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.background = normalBg
                            stopRepeatMove()
                            moveCrosshairBy(0, 0, finalStep = true)
                            true
                        }
                        else -> false
                    }
                }
            }
        }

        val centerDragBtn = TextView(appContext).apply {
            text = "✥"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#00E676"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F1F1F"))
                cornerRadius = dp(7).toFloat()
                setStroke(1, Color.parseColor("#00E676"))
            }
            layoutParams = LinearLayout.LayoutParams(btnSize, btnSize).apply {
                setMargins(gap, gap, gap, gap)
            }
        }

        val rowTop = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(createDirBtn("▲", 0, -1))
        }

        val rowMid = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(createDirBtn("◀", -1, 0))
            addView(centerDragBtn)
            addView(createDirBtn("▶", 1, 0))
        }

        val rowBot = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(createDirBtn("▼", 0, 1))
        }

        container.addView(rowTop)
        container.addView(rowMid)
        container.addView(rowBot)

        makeDraggable(centerDragBtn, dpadParams, wm, container, refreshOnMove = false)
        makeDraggable(container, dpadParams, wm, container, refreshOnMove = false)

        wm.addView(container, dpadParams)
        dpadView = container
    }

    private fun makeDraggable(
        touchView: View,
        layoutParams: WindowManager.LayoutParams,
        wm: WindowManager,
        targetViewToUpdate: View = touchView,
        refreshOnMove: Boolean = true
    ) {
        touchView.setOnTouchListener(object : View.OnTouchListener {
            var initX = 0
            var initY = 0
            var touchX = 0f
            var touchY = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = layoutParams.x
                        initY = layoutParams.y
                        touchX = e.rawX
                        touchY = e.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        layoutParams.x = initX + (e.rawX - touchX).toInt()
                        layoutParams.y = initY + (e.rawY - touchY).toInt()
                        try { wm.updateViewLayout(targetViewToUpdate, layoutParams) } catch (_: Throwable) {}
                        if (refreshOnMove) {
                            syncAndRefreshFromCrosshair(forceSample = false, forceFreshFrame = false)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        layoutParams.x = initX + (e.rawX - touchX).toInt()
                        layoutParams.y = initY + (e.rawY - touchY).toInt()
                        try { wm.updateViewLayout(targetViewToUpdate, layoutParams) } catch (_: Throwable) {}
                        if (refreshOnMove) {
                            syncAndRefreshFromCrosshair(forceSample = true, forceFreshFrame = true)
                        }
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun moveCrosshairBy(dx: Int, dy: Int, finalStep: Boolean = false) {
        val wm = getWindowManager()
        val target = crosshairView ?: return
        val cParams = cParamsRef ?: return

        val (maxW, maxH) = getExactScreenSize()
        val sizePx = crosshairSizePx()

        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val currentScreenX = loc[0] + (target.width / 2)
        val currentScreenY = loc[1] + (target.height / 2)

        val nextScreenX = (currentScreenX + dx).coerceIn(0, maxW - 1)
        val nextScreenY = (currentScreenY + dy).coerceIn(0, maxH - 1)

        cParams.x = nextScreenX - (sizePx / 2) - statusOffsetX
        cParams.y = nextScreenY - (sizePx / 2) - statusOffsetY

        try { wm.updateViewLayout(target, cParams) } catch (_: Throwable) {}

        syncAndRefreshFromCrosshair(forceSample = finalStep, forceFreshFrame = finalStep)
    }

    private fun stopRepeatMove() {
        repeatRunnable?.let { uiHandler.removeCallbacks(it) }
        repeatRunnable = null
    }

    private fun syncAndRefreshFromCrosshair(
        forceSample: Boolean = true,
        forceFreshFrame: Boolean = false,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        val target = crosshairView ?: run {
            onDone?.invoke(false)
            return
        }
        target.post {
            if (crosshairView !== target) {
                onDone?.invoke(false)
                return@post
            }
            val loc = IntArray(2)
            target.getLocationOnScreen(loc)

            val cParams = cParamsRef
            if (cParams != null) {
                statusOffsetX = loc[0] - cParams.x
                statusOffsetY = loc[1] - cParams.y
            }

            if (forceSample) {
                delayedSampleRunnable?.let { uiHandler.removeCallbacks(it) }
                delayedSampleRunnable = null
            }

            val trueCenterX = loc[0] + (target.width / 2)
            val trueCenterY = loc[1] + (target.height / 2)
            updateCoordinatesAndSample(
                rawX = trueCenterX,
                rawY = trueCenterY,
                forceSample = forceSample,
                forceFreshFrame = forceFreshFrame,
                onDone = onDone
            )

            if (forceSample && onDone == null) {
                delayedSampleRunnable = Runnable {
                    val curTarget = crosshairView ?: return@Runnable
                    val locAfter = IntArray(2)
                    curTarget.getLocationOnScreen(locAfter)
                    val cx = locAfter[0] + (curTarget.width / 2)
                    val cy = locAfter[1] + (curTarget.height / 2)
                    updateCoordinatesAndSample(
                        rawX = cx,
                        rawY = cy,
                        forceSample = true,
                        forceFreshFrame = true
                    )
                }
                uiHandler.postDelayed(delayedSampleRunnable!!, DELAYED_FRESH_SAMPLE_MS)
            }
        }
    }

    private fun updateCoordinatesAndSample(
        rawX: Int,
        rawY: Int,
        forceSample: Boolean,
        forceFreshFrame: Boolean,
        onDone: ((Boolean) -> Unit)? = null,
        retryCount: Int = 0
    ) {
        val (physW, physH) = getExactScreenSize()
        val bufW = if (ScreenCaptureService.screenWidth > 0) ScreenCaptureService.screenWidth else physW
        val bufH = if (ScreenCaptureService.screenHeight > 0) ScreenCaptureService.screenHeight else physH

        val calibratedX = ((rawX.toLong() * bufW) / physW).toInt().coerceIn(0, bufW - 1)
        val calibratedY = ((rawY.toLong() * bufH) / physH).toInt().coerceIn(0, bufH - 1)

        if (calibratedX != lastPickedX || calibratedY != lastPickedY) {
            lastPickedX = calibratedX
            lastPickedY = calibratedY
            hasValidHexSample = false
        }
        infoTvRef?.text = "X: $lastPickedX   Y: $lastPickedY"

        if (!ScreenCaptureService.isReady()) {
            hasValidHexSample = false
            hexTvRef?.text = "MESIN MATI"
            try { colorPreviewDrawable?.setColor(Color.parseColor("#333333")) } catch (_: Throwable) {}
            onDone?.invoke(false)
            return
        }

        val now = SystemClock.uptimeMillis()
        if (!forceSample && (now - lastSampleUptimeMs < SAMPLE_THROTTLE_MS)) {
            onDone?.invoke(hasValidHexSample)
            return
        }

        if (!isSamplingInFlight.compareAndSet(false, true)) {
            if (forceSample) {
                if (retryCount < MAX_FORCE_SAMPLE_RETRIES) {
                    uiHandler.postDelayed({
                        if (isShowing()) {
                            val liveTarget = crosshairView
                            var nextRawX = rawX
                            var nextRawY = rawY
                            if (liveTarget != null) {
                                val loc = IntArray(2)
                                liveTarget.getLocationOnScreen(loc)
                                nextRawX = loc[0] + (liveTarget.width / 2)
                                nextRawY = loc[1] + (liveTarget.height / 2)
                            }
                            updateCoordinatesAndSample(
                                rawX = nextRawX,
                                rawY = nextRawY,
                                forceSample = true,
                                forceFreshFrame = forceFreshFrame,
                                onDone = onDone,
                                retryCount = retryCount + 1
                            )
                        } else {
                            onDone?.invoke(false)
                        }
                    }, 25L)
                } else {
                    onDone?.invoke(false)
                }
            } else {
                onDone?.invoke(hasValidHexSample)
            }
            return
        }

        lastSampleUptimeMs = now
        val reqSeq = sampleSeq.incrementAndGet()
        val targetX = calibratedX
        val targetY = calibratedY

        val executor = ensureExecutor()
        try {
            executor.execute {
                val hex = try {
                    ScreenCaptureService.getPixelHex(targetX, targetY, forceFresh = forceFreshFrame)
                } catch (_: Throwable) {
                    null
                } finally {
                    isSamplingInFlight.set(false)
                }

                uiHandler.post {
                    if (!isShowing()) {
                        onDone?.invoke(false)
                        return@post
                    }
                    // Abaikan hasil pembacaan usang jika crosshair sudah berpindah ke posisi lebih baru
                    if (reqSeq != sampleSeq.get()) {
                        onDone?.invoke(false)
                        return@post
                    }

                    if (hex != null) {
                        lastPickedHex = hex
                        lastSampledX = targetX
                        lastSampledY = targetY
                        hasValidHexSample = (targetX == lastPickedX && targetY == lastPickedY)
                        hexTvRef?.text = hex
                        try {
                            colorPreviewDrawable?.setColor(Color.parseColor(hex))
                        } catch (_: Throwable) {}
                        onDone?.invoke(hasValidHexSample)
                    } else {
                        hasValidHexSample = false
                        hexTvRef?.text = "N/A"
                        try {
                            colorPreviewDrawable?.setColor(Color.parseColor("#333333"))
                        } catch (_: Throwable) {}
                        onDone?.invoke(false)
                    }
                }
            }
        } catch (_: Throwable) {
            isSamplingInFlight.set(false)
            onDone?.invoke(false)
        }
    }

    private fun saveAreaSlot(slot: Int) {
        if (!ScreenCaptureService.isReady()) {
            Toast.makeText(
                appContext,
                "Aktifkan Mesin Area RAM terlebih dahulu sebelum menyimpan warna",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        syncAndRefreshFromCrosshair(forceSample = true, forceFreshFrame = true) { ok ->
            if (!ok || !hasValidHexSample || lastSampledX != lastPickedX || lastSampledY != lastPickedY) {
                Toast.makeText(
                    appContext,
                    "Gagal membaca piksel layar (N/A). Pastikan target terlihat lalu tekan ulang.",
                    Toast.LENGTH_SHORT
                ).show()
                return@syncAndRefreshFromCrosshair
            }

            val (refW, refH, refRot) = getCurrentBufferReference()
            val xKey = if (slot == 1) KEY_X1 else KEY_X2
            val yKey = if (slot == 1) KEY_Y1 else KEY_Y2
            val hexKey = if (slot == 1) KEY_HEX1 else KEY_HEX2
            val refWKey = if (slot == 1) KEY_REF_W1 else KEY_REF_W2
            val refHKey = if (slot == 1) KEY_REF_H1 else KEY_REF_H2
            val refRotKey = if (slot == 1) KEY_REF_ROT1 else KEY_REF_ROT2
            val labelPrefix = if (slot == 1) "Area 1" else "Area 2"
            val clipLabel = if (slot == 1) "color1" else "color2"

            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putInt(xKey, lastSampledX)
                .putInt(yKey, lastSampledY)
                .putString(hexKey, lastPickedHex)
                .putInt(refWKey, refW)
                .putInt(refHKey, refH)
                .putInt(refRotKey, refRot)
                .apply()

            try {
                val cb = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText(clipLabel, lastPickedHex))
            } catch (_: Throwable) {}

            Toast.makeText(
                appContext,
                "$labelPrefix Tersimpan: ($lastSampledX, $lastSampledY) $lastPickedHex [${refW}x${refH}]",
                Toast.LENGTH_SHORT
            ).show()
        }
    }
}
