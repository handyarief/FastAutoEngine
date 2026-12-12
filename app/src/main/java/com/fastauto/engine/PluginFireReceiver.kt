package com.fastauto.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class PluginFireReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_QUERY_CONDITION = "com.twofortyfouram.locale.intent.action.QUERY_CONDITION"
        const val EXTRA_BUNDLE = "com.twofortyfouram.locale.intent.extra.BUNDLE"

        const val EXTRA_VARIABLE_BUNDLE = "net.dinglisch.android.tasker.extras.VARIABLES"
        const val EXTRA_RELEVANT_VARIABLES = "net.dinglisch.android.tasker.RELEVANT_VARIABLES"

        const val RESULT_CONDITION_SATISFIED = 16
        const val RESULT_CONDITION_UNSATISFIED = 17
        const val RESULT_CONDITION_UNKNOWN = 18

        const val EXTRA_OUT_STATUS = "com.fastauto.engine.extra.STATUS"
        const val EXTRA_OUT_DETAIL = "com.fastauto.engine.extra.DETAIL"
        const val EXTRA_OUT_MATCH_COUNT = "com.fastauto.engine.extra.MATCH_COUNT"
        const val EXTRA_OUT_ACTUAL_HEX1 = "com.fastauto.engine.extra.ACTUAL_HEX1"
        const val EXTRA_OUT_ACTUAL_HEX2 = "com.fastauto.engine.extra.ACTUAL_HEX2"
        const val EXTRA_OUT_LATENCY_MS = "com.fastauto.engine.extra.LATENCY_MS"

        // Pengaman antrean anti-tumpuk & anti-ANR saat Automate melakukan polling sangat rapat
        private const val MAX_QUEUED_REQUESTS = 4
        private const val MAX_QUEUE_AGE_MS = 1500L

        private val oneShotExecutor = ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(MAX_QUEUED_REQUESTS),
            { runnable ->
                Thread(runnable, "FastOneShotWorker").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY + 1
                }
            },
            ThreadPoolExecutor.AbortPolicy()
        )
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_QUERY_CONDITION) return

        val receivedUptimeMs = SystemClock.uptimeMillis()
        val isOrdered = isOrderedBroadcast
        val bundle = try {
            @Suppress("DEPRECATION")
            intent.getBundleExtra(EXTRA_BUNDLE)
        } catch (_: Throwable) {
            null
        }

        if (bundle == null) {
            finishWithResult(
                isOrdered = isOrdered,
                pendingResult = null,
                code = RESULT_CONDITION_UNKNOWN,
                status = "UNKNOWN",
                detail = "MISSING_BUNDLE",
                matchCount = 0
            )
            return
        }

        if (!ScreenCaptureService.isReady()) {
            finishWithResult(
                isOrdered = isOrdered,
                pendingResult = null,
                code = RESULT_CONDITION_UNKNOWN,
                status = "UNKNOWN",
                detail = "ENGINE_NOT_READY",
                matchCount = 0
            )
            return
        }

        val colorMode = bundle.getInt("colorMode", ScreenCaptureService.COLOR_MODE_SINGLE)
        if (colorMode != ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS &&
            colorMode != ScreenCaptureService.COLOR_MODE_SINGLE &&
            colorMode != ScreenCaptureService.COLOR_MODE_PICK_ONE
        ) {
            finishWithResult(
                isOrdered = isOrdered,
                pendingResult = null,
                code = RESULT_CONDITION_UNKNOWN,
                status = "UNKNOWN",
                detail = "INVALID_COLOR_MODE",
                matchCount = 0
            )
            return
        }

        val pickOneTarget = bundle.getInt("pickOneTarget", ScreenCaptureService.PICK_ONE_COLOR_1)
        if (colorMode == ScreenCaptureService.COLOR_MODE_PICK_ONE &&
            pickOneTarget != ScreenCaptureService.PICK_ONE_COLOR_1 &&
            pickOneTarget != ScreenCaptureService.PICK_ONE_COLOR_2
        ) {
            finishWithResult(
                isOrdered = isOrdered,
                pendingResult = null,
                code = RESULT_CONDITION_UNKNOWN,
                status = "UNKNOWN",
                detail = "INVALID_PICK_ONE_TARGET",
                matchCount = 0
            )
            return
        }

        val useColor1 = when (colorMode) {
            ScreenCaptureService.COLOR_MODE_SINGLE -> true
            ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS -> true
            ScreenCaptureService.COLOR_MODE_PICK_ONE -> pickOneTarget == ScreenCaptureService.PICK_ONE_COLOR_1
            else -> false
        }
        val useColor2 = when (colorMode) {
            ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS -> true
            ScreenCaptureService.COLOR_MODE_PICK_ONE -> pickOneTarget == ScreenCaptureService.PICK_ONE_COLOR_2
            else -> false
        }

        var x1 = 0
        var y1 = 0
        var rgb1 = 0
        if (useColor1) {
            x1 = bundle.getInt("x", -1)
            y1 = bundle.getInt("y", -1)
            if (x1 < 0 || y1 < 0) {
                finishWithResult(
                    isOrdered = isOrdered,
                    pendingResult = null,
                    code = RESULT_CONDITION_UNKNOWN,
                    status = "UNKNOWN",
                    detail = "INVALID_COORD_1",
                    matchCount = 0
                )
                return
            }
            val parsed1 = if (bundle.containsKey("rgb1")) {
                bundle.getInt("rgb1") and 0xFFFFFF
            } else {
                ColorEngineMath.parseHexToIntOrNull(bundle.getString("hex"))
            }
            if (parsed1 == null) {
                finishWithResult(
                    isOrdered = isOrdered,
                    pendingResult = null,
                    code = RESULT_CONDITION_UNKNOWN,
                    status = "UNKNOWN",
                    detail = "INVALID_HEX_1",
                    matchCount = 0
                )
                return
            }
            rgb1 = parsed1
        }

        var x2 = 0
        var y2 = 0
        var rgb2 = 0
        if (useColor2) {
            x2 = bundle.getInt("x2", -1)
            y2 = bundle.getInt("y2", -1)
            if (x2 < 0 || y2 < 0) {
                finishWithResult(
                    isOrdered = isOrdered,
                    pendingResult = null,
                    code = RESULT_CONDITION_UNKNOWN,
                    status = "UNKNOWN",
                    detail = "INVALID_COORD_2",
                    matchCount = 0
                )
                return
            }
            val parsed2 = if (bundle.containsKey("rgb2")) {
                bundle.getInt("rgb2") and 0xFFFFFF
            } else {
                ColorEngineMath.parseHexToIntOrNull(bundle.getString("hex2"))
            }
            if (parsed2 == null) {
                finishWithResult(
                    isOrdered = isOrdered,
                    pendingResult = null,
                    code = RESULT_CONDITION_UNKNOWN,
                    status = "UNKNOWN",
                    detail = "INVALID_HEX_2",
                    matchCount = 0
                )
                return
            }
            rgb2 = parsed2
        }

        val colorLogic = bundle.getInt("colorLogic", ScreenCaptureService.LOGIC_AND)

        // Baca referensi layar per slot (V3.0) dengan fallback penuh ke referensi lama
        val legacyRefW = bundle.getInt("refWidth", 0)
        val legacyRefH = bundle.getInt("refHeight", 0)
        val legacyRefRot = bundle.getInt("refRotation", 0)

        val refW1 = bundle.getInt("refWidth1", 0).takeIf { it > 0 } ?: legacyRefW
        val refH1 = bundle.getInt("refHeight1", 0).takeIf { it > 0 } ?: legacyRefH
        val refRot1 = if (bundle.containsKey("refRotation1")) bundle.getInt("refRotation1", 0) else legacyRefRot

        val refW2 = bundle.getInt("refWidth2", 0).takeIf { it > 0 } ?: legacyRefW
        val refH2 = bundle.getInt("refHeight2", 0).takeIf { it > 0 } ?: legacyRefH
        val refRot2 = if (bundle.containsKey("refRotation2")) bundle.getInt("refRotation2", 0) else legacyRefRot

        val effRefW: Int
        val effRefH: Int
        val effRefRot: Int
        var effX2 = x2
        var effY2 = y2

        if (!useColor1 && useColor2) {
            effRefW = refW2
            effRefH = refH2
            effRefRot = refRot2
        } else {
            effRefW = refW1
            effRefH = refH1
            effRefRot = refRot1
            // Jika Mode 1 memiliki slot 1 & slot 2 dari orientasi/resolusi berbeda,
            // selaraskan koordinat Area 2 ke ruang referensi Area 1 secara presisi.
            if (useColor1 && useColor2 &&
                effRefW > 0 && effRefH > 0 &&
                refW2 > 0 && refH2 > 0 &&
                (refW2 != effRefW || refH2 != effRefH || refRot2 != effRefRot)
            ) {
                val aligned2 = ColorEngineMath.mapCoordinatePacked(
                    x = x2,
                    y = y2,
                    refW = refW2,
                    refH = refH2,
                    refRot = refRot2,
                    bufW = effRefW,
                    bufH = effRefH,
                    bufRot = effRefRot
                )
                effX2 = ColorEngineMath.unpackX(aligned2)
                effY2 = ColorEngineMath.unpackY(aligned2)
            }
        }

        val radius = bundle.getInt("radius", 40)
            .coerceIn(ColorEngineMath.MIN_RADIUS, ColorEngineMath.MAX_RADIUS)
        val step = bundle.getInt("step", 2)
            .coerceIn(ColorEngineMath.MIN_STEP, ColorEngineMath.MAX_STEP)
        val tolerance = bundle.getInt("tolerance", 20)
            .coerceIn(ColorEngineMath.MIN_TOLERANCE, ColorEngineMath.MAX_TOLERANCE)
        val minMatches = bundle.getInt("minMatches", 1)
            .coerceIn(ColorEngineMath.MIN_MATCHES, ColorEngineMath.MAX_MATCHES)

        val pendingResult = goAsync()

        try {
            oneShotExecutor.execute {
                var code = RESULT_CONDITION_UNKNOWN
                var status = "UNKNOWN"
                var detail = "UNEXPECTED_ERROR"
                var matchCount = 0
                var actualHex1 = ""
                var actualHex2 = ""
                var latencyMs = 0L

                try {
                    val queueAgeMs = SystemClock.uptimeMillis() - receivedUptimeMs
                    if (queueAgeMs > MAX_QUEUE_AGE_MS) {
                        code = RESULT_CONDITION_UNKNOWN
                        status = "UNKNOWN"
                        detail = "REQUEST_EXPIRED"
                        latencyMs = queueAgeMs
                    } else {
                        val outcome = ScreenCaptureService.evaluateOneShot(
                            colorMode = colorMode,
                            pickOneTarget = pickOneTarget,
                            colorLogic = colorLogic,
                            x1 = x1, y1 = y1, rgb1 = rgb1,
                            x2 = effX2, y2 = effY2, rgb2 = rgb2,
                            refWidth = effRefW, refHeight = effRefH, refRotation = effRefRot,
                            radius = radius, step = step, tolerance = tolerance, minMatches = minMatches
                        )
                        matchCount = outcome.matchedCount
                        detail = outcome.detail
                        actualHex1 = outcome.actualHex1
                        actualHex2 = outcome.actualHex2
                        latencyMs = outcome.latencyMs

                        when (outcome.status) {
                            ScreenCaptureService.EvalStatus.MATCHED -> {
                                code = RESULT_CONDITION_SATISFIED
                                status = "SATISFIED"
                            }
                            ScreenCaptureService.EvalStatus.NOT_MATCHED -> {
                                code = RESULT_CONDITION_UNSATISFIED
                                status = "UNSATISFIED"
                            }
                            ScreenCaptureService.EvalStatus.ERR_ENGINE_NOT_READY,
                            ScreenCaptureService.EvalStatus.ERR_CAPTURE_FAILED,
                            ScreenCaptureService.EvalStatus.ERR_INVALID_CONFIG -> {
                                code = RESULT_CONDITION_UNKNOWN
                                status = "UNKNOWN"
                            }
                        }
                    }
                } catch (_: Throwable) {
                    code = RESULT_CONDITION_UNKNOWN
                    status = "UNKNOWN"
                    detail = "EXCEPTION"
                    latencyMs = (SystemClock.uptimeMillis() - receivedUptimeMs).coerceAtLeast(0L)
                } finally {
                    finishWithResult(
                        isOrdered = isOrdered,
                        pendingResult = pendingResult,
                        code = code,
                        status = status,
                        detail = detail,
                        matchCount = matchCount,
                        actualHex1 = actualHex1,
                        actualHex2 = actualHex2,
                        latencyMs = latencyMs
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
            finishWithResult(
                isOrdered = isOrdered,
                pendingResult = pendingResult,
                code = RESULT_CONDITION_UNKNOWN,
                status = "UNKNOWN",
                detail = "EXECUTOR_BUSY",
                matchCount = 0,
                latencyMs = (SystemClock.uptimeMillis() - receivedUptimeMs).coerceAtLeast(0L)
            )
        } catch (_: Throwable) {
            finishWithResult(
                isOrdered = isOrdered,
                pendingResult = pendingResult,
                code = RESULT_CONDITION_UNKNOWN,
                status = "UNKNOWN",
                detail = "DISPATCH_ERROR",
                matchCount = 0,
                latencyMs = (SystemClock.uptimeMillis() - receivedUptimeMs).coerceAtLeast(0L)
            )
        }
    }

    private fun finishWithResult(
        isOrdered: Boolean,
        pendingResult: PendingResult?,
        code: Int,
        status: String,
        detail: String,
        matchCount: Int,
        actualHex1: String = "",
        actualHex2: String = "",
        latencyMs: Long = 0L
    ) {
        val taskerVars = Bundle().apply {
            putString("%fastauto_status", status)
            putString("%fastauto_detail", detail)
            putString("%fastauto_match_count", matchCount.toString())
            putString("%fastauto_actual_hex1", actualHex1)
            putString("%fastauto_actual_hex2", actualHex2)
            putString("%fastauto_latency_ms", latencyMs.toString())
        }
        val extras = Bundle().apply {
            putString(EXTRA_OUT_STATUS, status)
            putString(EXTRA_OUT_DETAIL, detail)
            putInt(EXTRA_OUT_MATCH_COUNT, matchCount)
            putString(EXTRA_OUT_ACTUAL_HEX1, actualHex1)
            putString(EXTRA_OUT_ACTUAL_HEX2, actualHex2)
            putLong(EXTRA_OUT_LATENCY_MS, latencyMs)
            putBundle(EXTRA_VARIABLE_BUNDLE, taskerVars)
        }
        try {
            if (isOrdered) {
                if (pendingResult != null) {
                    pendingResult.resultCode = code
                    try {
                        pendingResult.setResultExtras(extras)
                    } catch (_: Throwable) {
                        setResultExtras(extras)
                    }
                } else {
                    resultCode = code
                    setResultExtras(extras)
                }
            }
        } catch (_: Throwable) {}

        try {
            pendingResult?.finish()
        } catch (_: Throwable) {}
    }
}
