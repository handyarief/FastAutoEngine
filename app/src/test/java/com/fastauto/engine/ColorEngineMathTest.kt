package com.fastauto.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rangkaian Unit Test JUnit menyeluruh untuk ColorEngineMath (FastAutoEngine V3.0).
 * Menguji parser Hex, pemetaan rotasi 0/90/180/270 derajat, pemindai Center-Out
 * bebas duplikasi, jaminan cek titik pusat, seluruh 3 mode warna, dan cache ByteArray.
 */
class ColorEngineMathTest {

    private fun createRgbaBuffer(
        width: Int,
        height: Int,
        fillRgb: Int = 0x000000,
        rowPaddingBytes: Int = 0,
        pixelStride: Int = 4
    ): Pair<ByteBuffer, Int> {
        val rowStride = width * pixelStride + rowPaddingBytes
        val totalBytes = rowStride * height
        val buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN)
        val r = ((fillRgb ushr 16) and 0xFF).toByte()
        val g = ((fillRgb ushr 8) and 0xFF).toByte()
        val b = (fillRgb and 0xFF).toByte()
        for (y in 0 until height) {
            val rowBase = y * rowStride
            for (x in 0 until width) {
                val off = rowBase + x * pixelStride
                buf.put(off, r)
                buf.put(off + 1, g)
                buf.put(off + 2, b)
                if (pixelStride >= 4) {
                    buf.put(off + 3, 0xFF.toByte())
                }
            }
        }
        return Pair(buf, rowStride)
    }

    private fun setPixel(
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        x: Int,
        y: Int,
        rgb: Int
    ) {
        val off = y * rowStride + x * pixelStride
        buf.put(off, ((rgb ushr 16) and 0xFF).toByte())
        buf.put(off + 1, ((rgb ushr 8) and 0xFF).toByte())
        buf.put(off + 2, (rgb and 0xFF).toByte())
        if (pixelStride >= 4) {
            buf.put(off + 3, 0xFF.toByte())
        }
    }

    // ==================== 1. PARSER & FORMATTER HEX ====================

    @Test
    fun parseHex_validFormatsAndBlackColor() {
        assertEquals(0xFF0000, ColorEngineMath.parseHexToIntOrNull("#FF0000"))
        assertEquals(0x00FF88, ColorEngineMath.parseHexToIntOrNull("00ff88"))
        assertEquals(0x000000, ColorEngineMath.parseHexToIntOrNull("#000000"))
        assertEquals(0xFFFFFF, ColorEngineMath.parseHexToIntOrNull("  #fFfFfF  "))
        assertEquals("#000000", ColorEngineMath.formatRgbHex(0x000000))
        assertEquals("#0A1B2C", ColorEngineMath.formatRgbHex(0x0A1B2C))
        assertEquals("#ABCDEF", ColorEngineMath.normalizeHexOrDefault("abcdef", "#000000"))
        assertEquals("#112233", ColorEngineMath.normalizeHexOrDefault("INVALID", "#112233"))
    }

    @Test
    fun parseHex_rejectsInvalidAndSignedInputs() {
        assertNull(ColorEngineMath.parseHexToIntOrNull(null))
        assertNull(ColorEngineMath.parseHexToIntOrNull(""))
        assertNull(ColorEngineMath.parseHexToIntOrNull("#FFF"))
        assertNull(ColorEngineMath.parseHexToIntOrNull("#12345678"))
        assertNull(ColorEngineMath.parseHexToIntOrNull("#GGGGGG"))
        assertNull(ColorEngineMath.parseHexToIntOrNull("+12345"))
        assertNull(ColorEngineMath.parseHexToIntOrNull("-12345"))
        assertNull(ColorEngineMath.parseHexToIntOrNull("#+12345"))
    }

    // ==================== 2. ROTASI & SKALA KOORDINAT ====================

    @Test
    fun mapCoordinate_allFourRotationsAndScaling() {
        // 0 derajat (identik)
        assertEquals(
            Pair(20, 40),
            ColorEngineMath.mapCoordinateToCurrentBuffer(20, 40, 100, 200, 0, 100, 200, 0)
        )
        // 0 derajat dengan skala 2x
        assertEquals(
            Pair(40, 80),
            ColorEngineMath.mapCoordinateToCurrentBuffer(20, 40, 100, 200, 0, 200, 400, 0)
        )
        // Rotasi +90 derajat (rotDiff = 1)
        assertEquals(
            Pair(40, 79),
            ColorEngineMath.mapCoordinateToCurrentBuffer(20, 40, 100, 200, 0, 200, 100, 1)
        )
        // Rotasi 180 derajat (rotDiff = 2)
        assertEquals(
            Pair(79, 159),
            ColorEngineMath.mapCoordinateToCurrentBuffer(20, 40, 100, 200, 0, 100, 200, 2)
        )
        // Rotasi 270 derajat (rotDiff = 3)
        assertEquals(
            Pair(159, 20),
            ColorEngineMath.mapCoordinateToCurrentBuffer(20, 40, 100, 200, 0, 200, 100, 3)
        )
        // Clamping batas layar
        assertEquals(
            Pair(99, 199),
            ColorEngineMath.mapCoordinateToCurrentBuffer(9999, 9999, 100, 200, 0, 100, 200, 0)
        )
        assertEquals(
            Pair(0, 0),
            ColorEngineMath.mapCoordinateToCurrentBuffer(-50, -50, 100, 200, 0, 100, 200, 0)
        )
    }

    @Test
    fun mapRadius_scalesProportionallyAndClamps() {
        assertEquals(80, ColorEngineMath.mapRadiusToCurrentBuffer(40, 1080, 2400, 2160, 4800))
        assertEquals(20, ColorEngineMath.mapRadiusToCurrentBuffer(40, 1080, 2400, 540, 1200))
        assertEquals(ColorEngineMath.MIN_RADIUS, ColorEngineMath.mapRadiusToCurrentBuffer(0, 1080, 2400, 1080, 2400))
        assertEquals(ColorEngineMath.MAX_RADIUS, ColorEngineMath.mapRadiusToCurrentBuffer(9999, 1080, 2400, 1080, 2400))
    }

    // ==================== 3. PEMINDAI CENTER-OUT & JAMINAN PUSAT ====================

    @Test
    fun centerOut_alwaysChecksCenterEvenWhenRadiusNotDivisibleByStep() {
        val (buf, rs) = createRgbaBuffer(21, 21, fillRgb = 0x101010)
        // Hanya 1 piksel tepat di pusat (10, 10) yang berwarna target
        setPixel(buf, rs, 4, 10, 10, 0xFF2200)

        val countStep2 = ColorEngineMath.countMatchesCenterOut(
            buf = buf, limit = buf.limit(), width = 21, height = 21,
            rowStride = rs, pixelStride = 4,
            centerX = 10, centerY = 10,
            radius = 5, step = 2,
            targetRgb = 0xFF2200, tolerance = 0, minMatches = 1
        )
        val countStep3 = ColorEngineMath.countMatchesCenterOut(
            buf = buf, limit = buf.limit(), width = 21, height = 21,
            rowStride = rs, pixelStride = 4,
            centerX = 10, centerY = 10,
            radius = 7, step = 3,
            targetRgb = 0xFF2200, tolerance = 0, minMatches = 1
        )
        assertEquals(1, countStep2)
        assertEquals(1, countStep3)
    }

    @Test
    fun centerOut_exactFullAreaCountWithZeroDuplicates() {
        // Kotak 11x11 (radius 5 di pusat 7,7) pada buffer 15x15 dengan row padding 12 byte
        val (buf, rs) = createRgbaBuffer(15, 15, fillRgb = 0x112233, rowPaddingBytes = 12)
        val total = ColorEngineMath.countMatchesCenterOut(
            buf = buf, limit = buf.limit(), width = 15, height = 15,
            rowStride = rs, pixelStride = 4,
            centerX = 7, centerY = 7,
            radius = 5, step = 1,
            targetRgb = 0x112233, tolerance = 0, minMatches = 500
        )
        assertEquals(121, total)

        // Uji sudut kiri-atas (0, 0) dengan radius 3 -> area valid [0..3]x[0..3] = 16 piksel
        val cornerTotal = ColorEngineMath.countMatchesCenterOut(
            buf = buf, limit = buf.limit(), width = 15, height = 15,
            rowStride = rs, pixelStride = 4,
            centerX = 0, centerY = 0,
            radius = 3, step = 1,
            targetRgb = 0x112233, tolerance = 0, minMatches = 500
        )
        assertEquals(16, cornerTotal)
    }

    @Test
    fun centerOut_euclideanToleranceAndEarlyExit() {
        val (buf, rs) = createRgbaBuffer(11, 11, fillRgb = 0x000000)
        // Target (100, 100, 100), toleransi 10 -> maxDistSq = 100
        // Piksel (106, 108, 100): dr=6, dg=8, db=0 -> 36+64 = 100 <= 100 (COCOK)
        setPixel(buf, rs, 4, 5, 5, (106 shl 16) or (108 shl 8) or 100)
        // Piksel (107, 108, 100): dr=7, dg=8, db=0 -> 49+64 = 113 > 100 (TIDAK COCOK)
        setPixel(buf, rs, 4, 6, 5, (107 shl 16) or (108 shl 8) or 100)

        val matched = ColorEngineMath.countMatchesCenterOut(
            buf = buf, limit = buf.limit(), width = 11, height = 11,
            rowStride = rs, pixelStride = 4,
            centerX = 5, centerY = 5,
            radius = 3, step = 1,
            targetRgb = (100 shl 16) or (100 shl 8) or 100,
            tolerance = 10, minMatches = 10
        )
        assertEquals(1, matched)

        // Early-exit berhenti persis saat minMatches tercapai
        val (fullBuf, fullRs) = createRgbaBuffer(11, 11, fillRgb = 0x445566)
        val early = ColorEngineMath.countMatchesCenterOut(
            buf = fullBuf, limit = fullBuf.limit(), width = 11, height = 11,
            rowStride = fullRs, pixelStride = 4,
            centerX = 5, centerY = 5,
            radius = 4, step = 1,
            targetRgb = 0x445566, tolerance = 0, minMatches = 5
        )
        assertEquals(5, early)
    }

    @Test
    fun centerOut_supportsNon4PixelStride() {
        val (buf, rs) = createRgbaBuffer(10, 10, fillRgb = 0x000000, pixelStride = 3)
        setPixel(buf, rs, 3, 4, 4, 0xAA55CC)
        assertEquals(
            "#AA55CC",
            ColorEngineMath.readRgbHexFromBuffer(buf, buf.limit(), 10, 10, rs, 3, 4, 4)
        )
        val matches = ColorEngineMath.countMatchesCenterOut(
            buf = buf, limit = buf.limit(), width = 10, height = 10,
            rowStride = rs, pixelStride = 3,
            centerX = 4, centerY = 4,
            radius = 2, step = 1,
            targetRgb = 0xAA55CC, tolerance = 0, minMatches = 1
        )
        assertEquals(1, matches)
    }

    // ==================== 4. EVALUASI LENGKAP 3 MODE WARNA ====================

    @Test
    fun evaluateBufferRoi_mode1DualSameBoxAndOr() {
        val (buf, rs) = createRgbaBuffer(20, 20, fillRgb = 0x202020)
        setPixel(buf, rs, 4, 10, 10, 0xFF0000) // Warna 1 di pusat
        setPixel(buf, rs, 4, 12, 10, 0x00FF00) // Warna 2 dalam radius 4

        // Mode 1 AND: keduanya ada -> MATCHED
        val evalAndOk = ColorEngineMath.evaluateBufferRoi(
            buf = buf, limit = buf.limit(), width = 20, height = 20,
            rowStride = rs, pixelStride = 4,
            useColor1 = true, useColor2 = true, colorLogic = ColorEngineMath.LOGIC_AND,
            cx1 = 10, cy1 = 10, rgb1 = 0xFF0000,
            cx2 = 10, cy2 = 10, rgb2 = 0x00FF00,
            radius = 4, step = 1, tolerance = 0, minMatches = 1
        )
        assertTrue(evalAndOk.matched)
        assertEquals(1, evalAndOk.matchedCount)
        assertEquals("#FF0000", evalAndOk.actualHex1)
        assertEquals("#FF0000", evalAndOk.actualHex2)

        // Mode 1 AND dengan warna 2 tidak ada -> NOT_MATCHED
        val evalAndFail = ColorEngineMath.evaluateBufferRoi(
            buf = buf, limit = buf.limit(), width = 20, height = 20,
            rowStride = rs, pixelStride = 4,
            useColor1 = true, useColor2 = true, colorLogic = ColorEngineMath.LOGIC_AND,
            cx1 = 10, cy1 = 10, rgb1 = 0xFF0000,
            cx2 = 10, cy2 = 10, rgb2 = 0x0000FF,
            radius = 4, step = 1, tolerance = 0, minMatches = 1
        )
        assertFalse(evalAndFail.matched)
        assertEquals(0, evalAndFail.matchedCount)

        // Mode 1 OR dengan hanya warna 1 ada -> MATCHED
        val evalOrOk = ColorEngineMath.evaluateBufferRoi(
            buf = buf, limit = buf.limit(), width = 20, height = 20,
            rowStride = rs, pixelStride = 4,
            useColor1 = true, useColor2 = true, colorLogic = ColorEngineMath.LOGIC_OR,
            cx1 = 10, cy1 = 10, rgb1 = 0xFF0000,
            cx2 = 10, cy2 = 10, rgb2 = 0x0000FF,
            radius = 4, step = 1, tolerance = 0, minMatches = 1
        )
        assertTrue(evalOrOk.matched)
        assertEquals(1, evalOrOk.matchedCount)
    }

    @Test
    fun evaluateBufferRoi_mode1DualDifferentBoxesAndMode3PickOne() {
        val (buf, rs) = createRgbaBuffer(30, 30, fillRgb = 0x050505)
        setPixel(buf, rs, 4, 5, 5, 0xAA0000)
        setPixel(buf, rs, 4, 24, 24, 0x00BB00)

        // Mode 1 Dual koordinat berbeda (AND)
        val dualDiff = ColorEngineMath.evaluateBufferRoi(
            buf = buf, limit = buf.limit(), width = 30, height = 30,
            rowStride = rs, pixelStride = 4,
            useColor1 = true, useColor2 = true, colorLogic = ColorEngineMath.LOGIC_AND,
            cx1 = 5, cy1 = 5, rgb1 = 0xAA0000,
            cx2 = 24, cy2 = 24, rgb2 = 0x00BB00,
            radius = 2, step = 1, tolerance = 0, minMatches = 1
        )
        assertTrue(dualDiff.matched)
        assertEquals("#AA0000", dualDiff.actualHex1)
        assertEquals("#00BB00", dualDiff.actualHex2)

        // Mode 3 Pick One: Warna 2 saja (Warna 1 diabaikan meskipun tidak cocok)
        val pickW2Only = ColorEngineMath.evaluateBufferRoi(
            buf = buf, limit = buf.limit(), width = 30, height = 30,
            rowStride = rs, pixelStride = 4,
            useColor1 = false, useColor2 = true, colorLogic = ColorEngineMath.LOGIC_AND,
            cx1 = 5, cy1 = 5, rgb1 = 0x123456,
            cx2 = 24, cy2 = 24, rgb2 = 0x00BB00,
            radius = 2, step = 1, tolerance = 0, minMatches = 1
        )
        assertTrue(pickW2Only.matched)
        assertEquals("", pickW2Only.actualHex1)
        assertEquals("#00BB00", pickW2Only.actualHex2)

        // Mode 2 Single / Mode 3 W1 saja
        val singleW1 = ColorEngineMath.evaluateBufferRoi(
            buf = buf, limit = buf.limit(), width = 30, height = 30,
            rowStride = rs, pixelStride = 4,
            useColor1 = true, useColor2 = false, colorLogic = ColorEngineMath.LOGIC_AND,
            cx1 = 5, cy1 = 5, rgb1 = 0xAA0000,
            cx2 = 24, cy2 = 24, rgb2 = 0x999999,
            radius = 2, step = 1, tolerance = 0, minMatches = 1
        )
        assertTrue(singleW1.matched)
        assertEquals("#AA0000", singleW1.actualHex1)
        assertEquals("", singleW1.actualHex2)
    }

    // ==================== 5. PEMBACA CACHE PICKER BYTEARRAY ====================

    @Test
    fun pickerByteArrayCache_readsAccurateRgbAndClampsCoords() {
        val (buf, rs) = createRgbaBuffer(8, 8, fillRgb = 0x123456, rowPaddingBytes = 4)
        setPixel(buf, rs, 4, 7, 7, 0xFEDCBA)
        val snapshot = ByteArray(buf.limit())
        buf.position(0)
        buf.get(snapshot)

        assertEquals("#123456", ColorEngineMath.readRgbHexFromByteArray(snapshot, 8, 8, rs, 4, 0, 0))
        assertEquals("#FEDCBA", ColorEngineMath.readRgbHexFromByteArray(snapshot, 8, 8, rs, 4, 7, 7))
        // Koordinat melebihi batas otomatis di-clamp ke (7, 7)
        assertEquals("#FEDCBA", ColorEngineMath.readRgbHexFromByteArray(snapshot, 8, 8, rs, 4, 99, 99))
    }
}
