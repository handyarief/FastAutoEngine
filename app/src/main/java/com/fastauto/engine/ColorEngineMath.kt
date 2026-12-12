package com.fastauto.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Modul matematika murni & pemindai warna Center-Out (Zero-Allocation Hot Path)
 * untuk FastAutoEngine V3.0.
 *
 * Bebas dependensi Android agar 100% dapat diuji otomatis via JUnit di JVM.
 */
object ColorEngineMath {

    const val COLOR_MODE_DUAL_SIMULTANEOUS = 1
    const val COLOR_MODE_SINGLE = 2
    const val COLOR_MODE_PICK_ONE = 3

    const val PICK_ONE_COLOR_1 = 1
    const val PICK_ONE_COLOR_2 = 2

    const val LOGIC_AND = 0
    const val LOGIC_OR = 1

    const val MIN_RADIUS = 1
    const val MAX_RADIUS = 600
    const val MIN_STEP = 1
    const val MAX_STEP = 24
    const val MIN_TOLERANCE = 0
    const val MAX_TOLERANCE = 255
    const val MIN_MATCHES = 1
    const val MAX_MATCHES = 500

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F'
    )

    data class RoiEvaluation(
        val matched: Boolean,
        val matchedCount: Int,
        val actualHex1: String = "",
        val actualHex2: String = ""
    )

    fun packPoint(x: Int, y: Int): Long =
        (x.toLong() shl 32) or (y.toLong() and 0xFFFF_FFFFL)

    fun unpackX(packed: Long): Int = (packed ushr 32).toInt()

    fun unpackY(packed: Long): Int = packed.toInt()

    fun packDualCounts(count1: Int, count2: Int): Long =
        (count1.toLong() shl 32) or (count2.toLong() and 0xFFFF_FFFFL)

    fun unpackCount1(packed: Long): Int = (packed ushr 32).toInt()

    fun unpackCount2(packed: Long): Int = packed.toInt()

    /**
     * Mem-parsing string Hex warna (#RRGGBB atau RRGGBB) menjadi Int 0x00RRGGBB.
     * Ketat: menolak karakter tanda (+/-) atau panjang selain 6 digit heksadesimal.
     */
    fun parseHexToIntOrNull(hex: String?): Int? {
        if (hex == null) return null
        var start = 0
        var end = hex.length
        while (start < end && hex[start] <= ' ') start++
        while (end > start && hex[end - 1] <= ' ') end--
        if (start < end && hex[start] == '#') start++
        if (end - start != 6) return null

        var value = 0
        var i = start
        while (i < end) {
            val digit = hexDigitValue(hex[i])
            if (digit < 0) return null
            value = (value shl 4) or digit
            i++
        }
        return value and 0xFFFFFF
    }

    private fun hexDigitValue(c: Char): Int = when (c) {
        in '0'..'9' -> c.code - '0'.code
        in 'a'..'f' -> c.code - 'a'.code + 10
        in 'A'..'F' -> c.code - 'A'.code + 10
        else -> -1
    }

    fun formatRgbHex(rgb: Int): String {
        val v = rgb and 0xFFFFFF
        val chars = CharArray(7)
        chars[0] = '#'
        chars[1] = HEX_CHARS[(v ushr 20) and 0xF]
        chars[2] = HEX_CHARS[(v ushr 16) and 0xF]
        chars[3] = HEX_CHARS[(v ushr 12) and 0xF]
        chars[4] = HEX_CHARS[(v ushr 8) and 0xF]
        chars[5] = HEX_CHARS[(v ushr 4) and 0xF]
        chars[6] = HEX_CHARS[v and 0xF]
        return String(chars)
    }

    fun normalizeHexOrDefault(raw: String?, fallback: String): String {
        val parsed = parseHexToIntOrNull(raw)
        return if (parsed != null) formatRgbHex(parsed) else fallback
    }

    /**
     * Memetakan koordinat referensi (x, y, refW, refH, refRot) ke buffer layar aktif
     * dengan hasil bit-packed Long (zero-allocation).
     */
    fun mapCoordinatePacked(
        x: Int,
        y: Int,
        refW: Int,
        refH: Int,
        refRot: Int,
        bufW: Int,
        bufH: Int,
        bufRot: Int
    ): Long {
        if (bufW <= 0 || bufH <= 0) return packPoint(0, 0)
        val safeX = x.coerceAtLeast(0)
        val safeY = y.coerceAtLeast(0)

        val srcW = if (refW > 0) refW else bufW
        val srcH = if (refH > 0) refH else bufH

        val rotDiff = ((bufRot - refRot) % 4 + 4) % 4
        val mappedX: Int
        val mappedY: Int

        when (rotDiff) {
            1 -> {
                mappedX = ((safeY.toLong() * bufW) / srcH).toInt()
                mappedY = (((srcW - 1 - safeX).coerceAtLeast(0).toLong() * bufH) / srcW).toInt()
            }
            3 -> {
                mappedX = (((srcH - 1 - safeY).coerceAtLeast(0).toLong() * bufW) / srcH).toInt()
                mappedY = ((safeX.toLong() * bufH) / srcW).toInt()
            }
            2 -> {
                mappedX = (((srcW - 1 - safeX).coerceAtLeast(0).toLong() * bufW) / srcW).toInt()
                mappedY = (((srcH - 1 - safeY).coerceAtLeast(0).toLong() * bufH) / srcH).toInt()
            }
            else -> {
                mappedX = ((safeX.toLong() * bufW) / srcW).toInt()
                mappedY = ((safeY.toLong() * bufH) / srcH).toInt()
            }
        }

        return packPoint(
            mappedX.coerceIn(0, bufW - 1),
            mappedY.coerceIn(0, bufH - 1)
        )
    }

    fun mapCoordinateToCurrentBuffer(
        x: Int,
        y: Int,
        refW: Int,
        refH: Int,
        refRot: Int,
        bufW: Int,
        bufH: Int,
        bufRot: Int
    ): Pair<Int, Int> {
        val packed = mapCoordinatePacked(x, y, refW, refH, refRot, bufW, bufH, bufRot)
        return Pair(unpackX(packed), unpackY(packed))
    }

    fun mapRadiusToCurrentBuffer(
        radius: Int,
        refW: Int,
        refH: Int,
        bufW: Int,
        bufH: Int
    ): Int {
        val safeRad = radius.coerceIn(MIN_RADIUS, MAX_RADIUS)
        if (bufW <= 0 || bufH <= 0) return safeRad
        val srcMin = minOf(
            if (refW > 0) refW else bufW,
            if (refH > 0) refH else bufH
        ).coerceAtLeast(1)
        val dstMin = minOf(bufW, bufH).coerceAtLeast(1)
        return ((safeRad.toLong() * dstMin) / srcMin).toInt().coerceIn(MIN_RADIUS, MAX_RADIUS)
    }

    @Suppress("NOTHING_TO_INLINE")
    inline fun isColorMatch(
        r: Int,
        g: Int,
        b: Int,
        tr: Int,
        tg: Int,
        tb: Int,
        rMin: Int,
        rMax: Int,
        gMin: Int,
        gMax: Int,
        bMin: Int,
        bMax: Int,
        maxDistSq: Int
    ): Boolean {
        if (r < rMin || r > rMax || g < gMin || g > gMax || b < bMin || b > bMax) return false
        val dr = r - tr
        val dg = g - tg
        val db = b - tb
        return (dr * dr + dg * dg + db * db) <= maxDistSq
    }

    /**
     * Membaca piksel RGBA_8888 langsung dari ByteBuffer menjadi 0x00RRGGBB,
     * atau -1 jika di luar batas.
     */
    fun readRgbFromBuffer(
        buf: ByteBuffer,
        limit: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        x: Int,
        y: Int
    ): Int {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return -1
        val px = x.coerceIn(0, width - 1)
        val py = y.coerceIn(0, height - 1)
        val off = py * rowStride + px * pixelStride
        if (off < 0 || off + 2 >= limit) return -1

        buf.order(ByteOrder.LITTLE_ENDIAN)
        val r: Int
        val g: Int
        val b: Int
        if (off + 3 < limit) {
            val pixel = buf.getInt(off)
            r = pixel and 0xFF
            g = (pixel ushr 8) and 0xFF
            b = (pixel ushr 16) and 0xFF
        } else {
            r = buf.get(off).toInt() and 0xFF
            g = buf.get(off + 1).toInt() and 0xFF
            b = buf.get(off + 2).toInt() and 0xFF
        }
        return (r shl 16) or (g shl 8) or b
    }

    fun readRgbHexFromBuffer(
        buf: ByteBuffer,
        limit: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        x: Int,
        y: Int
    ): String? {
        val rgb = readRgbFromBuffer(buf, limit, width, height, rowStride, pixelStride, x, y)
        return if (rgb >= 0) formatRgbHex(rgb) else null
    }

    /**
     * Membaca piksel RGBA_8888 dari snapshot ByteArray (digunakan Picker Frame Cache nol-lag).
     */
    fun readRgbFromByteArray(
        data: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        x: Int,
        y: Int
    ): Int {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return -1
        val px = x.coerceIn(0, width - 1)
        val py = y.coerceIn(0, height - 1)
        val off = py * rowStride + px * pixelStride
        if (off < 0 || off + 2 >= data.size) return -1
        val r = data[off].toInt() and 0xFF
        val g = data[off + 1].toInt() and 0xFF
        val b = data[off + 2].toInt() and 0xFF
        return (r shl 16) or (g shl 8) or b
    }

    fun readRgbHexFromByteArray(
        data: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        x: Int,
        y: Int
    ): String? {
        val rgb = readRgbFromByteArray(data, width, height, rowStride, pixelStride, x, y)
        return if (rgb >= 0) formatRgbHex(rgb) else null
    }

    /**
     * Evaluasi penuh ROI untuk seluruh 3 mode warna (Single, Dual AND/OR, Pick-One)
     * langsung dari ByteBuffer RGBA_8888, dilengkapi pembacaan Hex aktual di titik pusat.
     */
    fun evaluateBufferRoi(
        buf: ByteBuffer,
        limit: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        useColor1: Boolean,
        useColor2: Boolean,
        colorLogic: Int,
        cx1: Int,
        cy1: Int,
        rgb1: Int,
        cx2: Int,
        cy2: Int,
        rgb2: Int,
        radius: Int,
        step: Int,
        tolerance: Int,
        minMatches: Int
    ): RoiEvaluation {
        buf.order(ByteOrder.LITTLE_ENDIAN)

        val safeCx1 = cx1.coerceIn(0, width - 1)
        val safeCy1 = cy1.coerceIn(0, height - 1)
        val safeCx2 = cx2.coerceIn(0, width - 1)
        val safeCy2 = cy2.coerceIn(0, height - 1)

        val actualHex1 = if (useColor1) {
            readRgbHexFromBuffer(buf, limit, width, height, rowStride, pixelStride, safeCx1, safeCy1) ?: ""
        } else {
            ""
        }
        val actualHex2 = if (useColor2) {
            if (useColor1 && safeCx1 == safeCx2 && safeCy1 == safeCy2) {
                actualHex1
            } else {
                readRgbHexFromBuffer(buf, limit, width, height, rowStride, pixelStride, safeCx2, safeCy2) ?: ""
            }
        } else {
            ""
        }

        // Jalur cepat single-pass: Mode 1 dengan koordinat sama dipindai sekali sapuan Center-Out
        if (useColor1 && useColor2 && safeCx1 == safeCx2 && safeCy1 == safeCy2) {
            val packed = countMatchesDualSameBoxCenterOut(
                buf = buf,
                limit = limit,
                width = width,
                height = height,
                rowStride = rowStride,
                pixelStride = pixelStride,
                centerX = safeCx1,
                centerY = safeCy1,
                radius = radius,
                step = step,
                targetRgb1 = rgb1,
                targetRgb2 = rgb2,
                tolerance = tolerance,
                minMatches = minMatches,
                colorLogic = colorLogic
            )
            val m1 = unpackCount1(packed)
            val m2 = unpackCount2(packed)
            val matched = if (colorLogic == LOGIC_OR) {
                m1 >= minMatches || m2 >= minMatches
            } else {
                m1 >= minMatches && m2 >= minMatches
            }
            val count = if (colorLogic == LOGIC_OR) maxOf(m1, m2) else minOf(m1, m2)
            return RoiEvaluation(matched, count, actualHex1, actualHex2)
        }

        val count1 = if (useColor1) {
            val c = countMatchesCenterOut(
                buf = buf,
                limit = limit,
                width = width,
                height = height,
                rowStride = rowStride,
                pixelStride = pixelStride,
                centerX = safeCx1,
                centerY = safeCy1,
                radius = radius,
                step = step,
                targetRgb = rgb1,
                tolerance = tolerance,
                minMatches = minMatches
            )
            if (useColor2 && colorLogic == LOGIC_AND && c < minMatches) {
                return RoiEvaluation(false, c, actualHex1, actualHex2)
            }
            if (useColor2 && colorLogic == LOGIC_OR && c >= minMatches) {
                return RoiEvaluation(true, c, actualHex1, actualHex2)
            }
            c
        } else {
            0
        }

        val count2 = if (useColor2) {
            countMatchesCenterOut(
                buf = buf,
                limit = limit,
                width = width,
                height = height,
                rowStride = rowStride,
                pixelStride = pixelStride,
                centerX = safeCx2,
                centerY = safeCy2,
                radius = radius,
                step = step,
                targetRgb = rgb2,
                tolerance = tolerance,
                minMatches = minMatches
            )
        } else {
            0
        }

        val matched = when {
            useColor1 && useColor2 -> {
                if (colorLogic == LOGIC_OR) {
                    count1 >= minMatches || count2 >= minMatches
                } else {
                    count1 >= minMatches && count2 >= minMatches
                }
            }
            useColor1 -> count1 >= minMatches
            useColor2 -> count2 >= minMatches
            else -> false
        }

        val totalMatched = when {
            useColor1 && useColor2 -> if (colorLogic == LOGIC_OR) maxOf(count1, count2) else minOf(count1, count2)
            useColor1 -> count1
            else -> count2
        }

        return RoiEvaluation(matched, totalMatched, actualHex1, actualHex2)
    }

    /**
     * Pemindai 1 warna pola Center-Out (pusat -> cincin konsentris melebar keluar).
     * Menjamin titik pusat (centerX, centerY) selalu dicek pertama kali, 0 duplikasi piksel,
     * dan langsung berhenti dini (early-exit) begitu minMatches tercapai.
     */
    fun countMatchesCenterOut(
        buf: ByteBuffer,
        limit: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        centerX: Int,
        centerY: Int,
        radius: Int,
        step: Int,
        targetRgb: Int,
        tolerance: Int,
        minMatches: Int
    ): Int {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || minMatches <= 0) return 0
        buf.order(ByteOrder.LITTLE_ENDIAN)

        val safeRadius = radius.coerceIn(0, MAX_RADIUS)
        val safeStep = step.coerceIn(MIN_STEP, MAX_STEP)
        val safeTol = tolerance.coerceIn(MIN_TOLERANCE, MAX_TOLERANCE)

        val cx = centerX.coerceIn(0, width - 1)
        val cy = centerY.coerceIn(0, height - 1)

        val tr = (targetRgb ushr 16) and 0xFF
        val tg = (targetRgb ushr 8) and 0xFF
        val tb = targetRgb and 0xFF

        val rMin = tr - safeTol
        val rMax = tr + safeTol
        val gMin = tg - safeTol
        val gMax = tg + safeTol
        val bMin = tb - safeTol
        val bMax = tb + safeTol
        val maxDistSq = safeTol * safeTol

        val left = (cx - safeRadius).coerceIn(0, width - 1)
        val right = (cx + safeRadius).coerceIn(0, width - 1)
        val top = (cy - safeRadius).coerceIn(0, height - 1)
        val bottom = (cy + safeRadius).coerceIn(0, height - 1)

        val fastStride4 = (pixelStride == 4)
        var matches = 0

        // Cincin d = 0: titik pusat bidikan wajib selalu diperiksa pertama kali
        run {
            val off = cy * rowStride + if (fastStride4) (cx shl 2) else (cx * pixelStride)
            if (off >= 0 && off + 2 < limit) {
                val r: Int
                val g: Int
                val b: Int
                if (off + 3 < limit) {
                    val pixel = buf.getInt(off)
                    r = pixel and 0xFF
                    g = (pixel ushr 8) and 0xFF
                    b = (pixel ushr 16) and 0xFF
                } else {
                    r = buf.get(off).toInt() and 0xFF
                    g = buf.get(off + 1).toInt() and 0xFF
                    b = buf.get(off + 2).toInt() and 0xFF
                }
                if (isColorMatch(r, g, b, tr, tg, tb, rMin, rMax, gMin, gMax, bMin, bMax, maxDistSq)) {
                    matches++
                    if (matches >= minMatches) return matches
                }
            }
        }

        if (safeRadius == 0) return matches

        var d = if (safeStep > safeRadius) safeRadius else safeStep
        while (true) {
            val xMin = cx - d
            val xMax = cx + d
            val hasXOverlap = (xMax >= left && xMin <= right)

            if (hasXOverlap) {
                val xStart = if (xMin < left) {
                    xMin + ((left - xMin + safeStep - 1) / safeStep) * safeStep
                } else {
                    xMin
                }
                val xClampedEnd = if (xMax > right) right else xMax
                val xFirst = if (xStart > xClampedEnd && xMax <= right) xMax else xStart

                // 1. Sisi Atas (y = cy - d)
                val yTop = cy - d
                if (yTop in top..bottom) {
                    val rowBase = yTop * rowStride
                    var x = xFirst
                    while (x <= xClampedEnd) {
                        val off = rowBase + if (fastStride4) (x shl 2) else (x * pixelStride)
                        if (off >= 0 && off + 2 < limit) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (off + 3 < limit) {
                                val pixel = buf.getInt(off)
                                r = pixel and 0xFF
                                g = (pixel ushr 8) and 0xFF
                                b = (pixel ushr 16) and 0xFF
                            } else {
                                r = buf.get(off).toInt() and 0xFF
                                g = buf.get(off + 1).toInt() and 0xFF
                                b = buf.get(off + 2).toInt() and 0xFF
                            }
                            if (isColorMatch(r, g, b, tr, tg, tb, rMin, rMax, gMin, gMax, bMin, bMax, maxDistSq)) {
                                matches++
                                if (matches >= minMatches) return matches
                            }
                        }
                        if (x == xClampedEnd) break
                        val nextX = x + safeStep
                        x = if (nextX > xClampedEnd) {
                            if (xClampedEnd == xMax) xClampedEnd else xClampedEnd + 1
                        } else {
                            nextX
                        }
                    }
                }

                // 2. Sisi Bawah (y = cy + d)
                val yBot = cy + d
                if (yBot in top..bottom) {
                    val rowBase = yBot * rowStride
                    var x = xFirst
                    while (x <= xClampedEnd) {
                        val off = rowBase + if (fastStride4) (x shl 2) else (x * pixelStride)
                        if (off >= 0 && off + 2 < limit) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (off + 3 < limit) {
                                val pixel = buf.getInt(off)
                                r = pixel and 0xFF
                                g = (pixel ushr 8) and 0xFF
                                b = (pixel ushr 16) and 0xFF
                            } else {
                                r = buf.get(off).toInt() and 0xFF
                                g = buf.get(off + 1).toInt() and 0xFF
                                b = buf.get(off + 2).toInt() and 0xFF
                            }
                            if (isColorMatch(r, g, b, tr, tg, tb, rMin, rMax, gMin, gMax, bMin, bMax, maxDistSq)) {
                                matches++
                                if (matches >= minMatches) return matches
                            }
                        }
                        if (x == xClampedEnd) break
                        val nextX = x + safeStep
                        x = if (nextX > xClampedEnd) {
                            if (xClampedEnd == xMax) xClampedEnd else xClampedEnd + 1
                        } else {
                            nextX
                        }
                    }
                }
            }

            // 3 & 4. Sisi Kiri & Kanan (strictly di antara sudut atas & bawah agar 0 duplikasi)
            val yMin = cy - d + safeStep
            val yMax = cy + d - 1
            if (yMin <= yMax && yMax >= top && yMin <= bottom) {
                val yFirst = if (yMin < top) {
                    yMin + ((top - yMin + safeStep - 1) / safeStep) * safeStep
                } else {
                    yMin
                }
                val yEnd = if (yMax > bottom) bottom else yMax

                if (xMin in left..right) {
                    val xOff = if (fastStride4) (xMin shl 2) else (xMin * pixelStride)
                    var y = yFirst
                    while (y <= yEnd) {
                        val off = y * rowStride + xOff
                        if (off >= 0 && off + 2 < limit) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (off + 3 < limit) {
                                val pixel = buf.getInt(off)
                                r = pixel and 0xFF
                                g = (pixel ushr 8) and 0xFF
                                b = (pixel ushr 16) and 0xFF
                            } else {
                                r = buf.get(off).toInt() and 0xFF
                                g = buf.get(off + 1).toInt() and 0xFF
                                b = buf.get(off + 2).toInt() and 0xFF
                            }
                            if (isColorMatch(r, g, b, tr, tg, tb, rMin, rMax, gMin, gMax, bMin, bMax, maxDistSq)) {
                                matches++
                                if (matches >= minMatches) return matches
                            }
                        }
                        y += safeStep
                    }
                }

                if (xMax in left..right) {
                    val xOff = if (fastStride4) (xMax shl 2) else (xMax * pixelStride)
                    var y = yFirst
                    while (y <= yEnd) {
                        val off = y * rowStride + xOff
                        if (off >= 0 && off + 2 < limit) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (off + 3 < limit) {
                                val pixel = buf.getInt(off)
                                r = pixel and 0xFF
                                g = (pixel ushr 8) and 0xFF
                                b = (pixel ushr 16) and 0xFF
                            } else {
                                r = buf.get(off).toInt() and 0xFF
                                g = buf.get(off + 1).toInt() and 0xFF
                                b = buf.get(off + 2).toInt() and 0xFF
                            }
                            if (isColorMatch(r, g, b, tr, tg, tb, rMin, rMax, gMin, gMax, bMin, bMax, maxDistSq)) {
                                matches++
                                if (matches >= minMatches) return matches
                            }
                        }
                        y += safeStep
                    }
                }
            }

            if (d >= safeRadius) break
            val nextD = d + safeStep
            d = if (nextD > safeRadius) safeRadius else nextD
        }

        return matches
    }

    /**
     * Pemindai 2 warna sekaligus dalam 1 kotak ROI pola Center-Out (single-pass, zero-allocation).
     * Mengembalikan bit-packed Long (count1 di 32-bit atas, count2 di 32-bit bawah).
     */
    fun countMatchesDualSameBoxCenterOut(
        buf: ByteBuffer,
        limit: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        centerX: Int,
        centerY: Int,
        radius: Int,
        step: Int,
        targetRgb1: Int,
        targetRgb2: Int,
        tolerance: Int,
        minMatches: Int,
        colorLogic: Int
    ): Long {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || minMatches <= 0) {
            return packDualCounts(0, 0)
        }
        buf.order(ByteOrder.LITTLE_ENDIAN)

        val safeRadius = radius.coerceIn(0, MAX_RADIUS)
        val safeStep = step.coerceIn(MIN_STEP, MAX_STEP)
        val safeTol = tolerance.coerceIn(MIN_TOLERANCE, MAX_TOLERANCE)

        val cx = centerX.coerceIn(0, width - 1)
        val cy = centerY.coerceIn(0, height - 1)

        val tr1 = (targetRgb1 ushr 16) and 0xFF
        val tg1 = (targetRgb1 ushr 8) and 0xFF
        val tb1 = targetRgb1 and 0xFF

        val tr2 = (targetRgb2 ushr 16) and 0xFF
        val tg2 = (targetRgb2 ushr 8) and 0xFF
        val tb2 = targetRgb2 and 0xFF

        val rMin1 = tr1 - safeTol; val rMax1 = tr1 + safeTol
        val gMin1 = tg1 - safeTol; val gMax1 = tg1 + safeTol
        val bMin1 = tb1 - safeTol; val bMax1 = tb1 + safeTol

        val rMin2 = tr2 - safeTol; val rMax2 = tr2 + safeTol
        val gMin2 = tg2 - safeTol; val gMax2 = tg2 + safeTol
        val bMin2 = tb2 - safeTol; val bMax2 = tb2 + safeTol

        val maxDistSq = safeTol * safeTol

        val left = (cx - safeRadius).coerceIn(0, width - 1)
        val right = (cx + safeRadius).coerceIn(0, width - 1)
        val top = (cy - safeRadius).coerceIn(0, height - 1)
        val bottom = (cy + safeRadius).coerceIn(0, height - 1)

        val fastStride4 = (pixelStride == 4)
        val isOr = (colorLogic == LOGIC_OR)
        var m1 = 0
        var m2 = 0

        // Cincin d = 0: titik pusat bidikan
        run {
            val off = cy * rowStride + if (fastStride4) (cx shl 2) else (cx * pixelStride)
            if (off >= 0 && off + 2 < limit) {
                val r: Int
                val g: Int
                val b: Int
                if (off + 3 < limit) {
                    val pixel = buf.getInt(off)
                    r = pixel and 0xFF
                    g = (pixel ushr 8) and 0xFF
                    b = (pixel ushr 16) and 0xFF
                } else {
                    r = buf.get(off).toInt() and 0xFF
                    g = buf.get(off + 1).toInt() and 0xFF
                    b = buf.get(off + 2).toInt() and 0xFF
                }
                if (isColorMatch(r, g, b, tr1, tg1, tb1, rMin1, rMax1, gMin1, gMax1, bMin1, bMax1, maxDistSq)) m1++
                if (isColorMatch(r, g, b, tr2, tg2, tb2, rMin2, rMax2, gMin2, gMax2, bMin2, bMax2, maxDistSq)) m2++
                if (isOr) {
                    if (m1 >= minMatches || m2 >= minMatches) return packDualCounts(m1, m2)
                } else {
                    if (m1 >= minMatches && m2 >= minMatches) return packDualCounts(m1, m2)
                }
            }
        }

        if (safeRadius == 0) return packDualCounts(m1, m2)

        var d = if (safeStep > safeRadius) safeRadius else safeStep
        while (true) {
            val xMin = cx - d
            val xMax = cx + d
            val hasXOverlap = (xMax >= left && xMin <= right)

            if (hasXOverlap) {
                val xStart = if (xMin < left) {
                    xMin + ((left - xMin + safeStep - 1) / safeStep) * safeStep
                } else {
                    xMin
                }
                val xClampedEnd = if (xMax > right) right else xMax
                val xFirst = if (xStart > xClampedEnd && xMax <= right) xMax else xStart

                // 1. Sisi Atas
                val yTop = cy - d
                if (yTop in top..bottom) {
                    val rowBase = yTop * rowStride
                    var x = xFirst
                    while (x <= xClampedEnd) {
                        val off = rowBase + if (fastStride4) (x shl 2) else (x * pixelStride)
                        if (off >= 0 && off + 2 < limit) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (off + 3 < limit) {
                                val pixel = buf.getInt(off)
                                r = pixel and 0xFF
                                g = (pixel ushr 8) and 0xFF
                                b = (pixel ushr 16) and 0xFF
                            } else {
                                r = buf.get(off).toInt() and 0xFF
                                g = buf.get(off + 1).toInt() and 0xFF
                                b = buf.get(off + 2).toInt() and 0xFF
                            }
                            if (isColorMatch(r, g, b, tr1, tg1, tb1, rMin1, rMax1, gMin1, gMax1, bMin1, bMax1, maxDistSq)) m1++
                            if (isColorMatch(r, g, b, tr2, tg2, tb2, rMin2, rMax2, gMin2, gMax2, bMin2, bMax2, maxDistSq)) m2++
                            if (isOr) {
                                if (m1 >= minMatches || m2 >= minMatches) return packDualCounts(m1, m2)
                            } else {
                                if (m1 >= minMatches && m2 >= minMatches) return packDualCounts(m1, m2)
                            }
                        }
                        if (x == xClampedEnd) break
                        val nextX = x + safeStep
                        x = if (nextX > xClampedEnd) {
                            if (xClampedEnd == xMax) xClampedEnd else xClampedEnd + 1
                        } else {
                            nextX
                        }
                    }
                }

                // 2. Sisi Bawah
                val yBot = cy + d
                if (yBot in top..bottom) {
                    val rowBase = yBot * rowStride
                    var x = xFirst
                    while (x <= xClampedEnd) {
                        val off = rowBase + if (fastStride4) (x shl 2) else (x * pixelStride)
                        if (off >= 0 && off + 2 < limit) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (off + 3 < limit) {
                                val pixel = buf.getInt(off)
                                r = pixel and 0xFF
                                g = (pixel ushr 8) and 0xFF
                                b = (pixel ushr 16) and 0xFF
                            } else {
                                r = buf.get(off).toInt() and 0xFF
                                g = buf.get(off + 1).toInt() and 0xFF
                                b = buf.get(off + 2).toInt() and 0xFF
                            }
                            if (isColorMatch(r, g, b, tr1, tg1, tb1, rMin1, rMax1, gMin1, gMax1, bMin1, bMax1, maxDistSq)) m1++
                            if (isColorMatch(r, g, b, tr2, tg2, tb2, rMin2, rMax2, gMin2, gMax2, bMin2, bMax2, maxDistSq)) m2++
                            if (isOr) {
                                if (m1 >= minMatches || m2 >= minMatches) return packDualCounts(m1, m2)
                            } else {
                                if (m1 >= minMatches && m2 >= minMatches) return packDualCounts(m1, m2)
                            }
                        }
                        if (x == xClampedEnd) break
                        val nextX = x + safeStep
                        x = if (nextX > xClampedEnd) {
                            if (xClampedEnd == xMax) xClampedEnd else xClampedEnd + 1
                        } else {
                            nextX
                        }
                    }
                }
            }

            // 3 & 4. Sisi Kiri & Kanan
            val yMin = cy - d + safeStep
            val yMax = cy + d - 1
            if (yMin <= yMax && yMax >= top && yMin <= bottom) {
                val yFirst = if (yMin < top) {
                    yMin + ((top - yMin + safeStep - 1) / safeStep) * safeStep
                } else {
                    yMin
                }
                val yEnd = if (yMax > bottom) bottom else yMax

                if (xMin in left..right) {
                    val xOff = if (fastStride4) (xMin shl 2) else (xMin * pixelStride)
                    var y = yFirst
                    while (y <= yEnd) {
                        val off = y * rowStride + xOff
                        if (off >= 0 && off + 2 < limit) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (off + 3 < limit) {
                                val pixel = buf.getInt(off)
                                r = pixel and 0xFF
                                g = (pixel ushr 8) and 0xFF
                                b = (pixel ushr 16) and 0xFF
                            } else {
                                r = buf.get(off).toInt() and 0xFF
                                g = buf.get(off + 1).toInt() and 0xFF
                                b = buf.get(off + 2).toInt() and 0xFF
                            }
                            if (isColorMatch(r, g, b, tr1, tg1, tb1, rMin1, rMax1, gMin1, gMax1, bMin1, bMax1, maxDistSq)) m1++
                            if (isColorMatch(r, g, b, tr2, tg2, tb2, rMin2, rMax2, gMin2, gMax2, bMin2, bMax2, maxDistSq)) m2++
                            if (isOr) {
                                if (m1 >= minMatches || m2 >= minMatches) return packDualCounts(m1, m2)
                            } else {
                                if (m1 >= minMatches && m2 >= minMatches) return packDualCounts(m1, m2)
                            }
                        }
                        y += safeStep
                    }
                }

                if (xMax in left..right) {
                    val xOff = if (fastStride4) (xMax shl 2) else (xMax * pixelStride)
                    var y = yFirst
                    while (y <= yEnd) {
                        val off = y * rowStride + xOff
                        if (off >= 0 && off + 2 < limit) {
                            val r: Int
                            val g: Int
                            val b: Int
                            if (off + 3 < limit) {
                                val pixel = buf.getInt(off)
                                r = pixel and 0xFF
                                g = (pixel ushr 8) and 0xFF
                                b = (pixel ushr 16) and 0xFF
                            } else {
                                r = buf.get(off).toInt() and 0xFF
                                g = buf.get(off + 1).toInt() and 0xFF
                                b = buf.get(off + 2).toInt() and 0xFF
                            }
                            if (isColorMatch(r, g, b, tr1, tg1, tb1, rMin1, rMax1, gMin1, gMax1, bMin1, bMax1, maxDistSq)) m1++
                            if (isColorMatch(r, g, b, tr2, tg2, tb2, rMin2, rMax2, gMin2, gMax2, bMin2, bMax2, maxDistSq)) m2++
                            if (isOr) {
                                if (m1 >= minMatches || m2 >= minMatches) return packDualCounts(m1, m2)
                            } else {
                                if (m1 >= minMatches && m2 >= minMatches) return packDualCounts(m1, m2)
                            }
                        }
                        y += safeStep
                    }
                }
            }

            if (d >= safeRadius) break
            val nextD = d + safeStep
            d = if (nextD > safeRadius) safeRadius else nextD
        }

        return packDualCounts(m1, m2)
    }
}
