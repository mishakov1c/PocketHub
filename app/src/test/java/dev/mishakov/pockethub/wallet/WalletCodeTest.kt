package dev.mishakov.pockethub.wallet

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class WalletCodeTest {
    private fun rendered(code: WalletCode, w: Int, h: Int): ByteArray {
        val luma = ByteArray(w * h) { 0xff.toByte() }
        val inked = forEachInk(code.modules(), w, h) { x, y, width, height ->
            assertTrue(x > 0 && y > 0 && x + width < w && y + height < h)
            for (row in y until y + height) luma.fill(0, row * w + x, row * w + x + width)
        }
        assertTrue(inked)
        return luma
    }

    @Test fun exactRoundTripOfAllFiveFormatsOnCompactAndLandscapeDisplays() {
        val codes = listOf(
            WalletCode(CardFormat.QR, "  Клуб № 001 / 望 🐾\r\n"),
            WalletCode(CardFormat.QR, "0000123456789"),
            WalletCode(CardFormat.QR, "https://example.invalid/a%2Fb?i=01&n=+"),
            WalletCode(CardFormat.EAN13, "5901234123457"),
            WalletCode(CardFormat.EAN8, "96385074"),
            WalletCode(CardFormat.UPCA, "036000291452"),
            WalletCode(CardFormat.CODE128, "SHOP-00001")
        )
        for (code in codes) for ((w, h) in listOf(320 to 478, 620 to 178, 720 to 1120)) {
            val scanned = requireNotNull(decodeCode(rendered(code, w, h), w, h))
            assertEquals(code.format, scanned.format)
            assertTrue(code.payload == scanned.payload)
        }
    }

    @Test fun barsKeepMinimumMarginsAndRotateWhenTheyWouldBeTooSmall() {
        val code = WalletCode(CardFormat.CODE128, "A".repeat(34))
        val bits = code.modules()
        assertTrue(bits.width > 320)
        for (x in 0 until 12) assertTrue(!bits[x, 0] && !bits[bits.width - 1 - x, 0])
        val decoded = decodeCode(rendered(code, 320, 520), 320, 520)
        assertTrue(decoded?.payload == code.payload)
        assertFalse(forEachInk(bits, 100, 100) { _, _, _, _ -> error("clipped") })
        val qr = WalletCode(CardFormat.QR, "QR").modules()
        for (i in 0 until qr.width) for (j in 0 until 4) {
            assertFalse(qr[i, j] || qr[j, i] || qr[i, qr.height - 1 - j] || qr[qr.width - 1 - j, i])
        }
    }

    @Test fun leadingZeroEanAndUpcAreExplicitlyInterchangeableWithoutChangingTheBars() {
        val ean = WalletCode(CardFormat.EAN13, "0036000291452")
        val scanned = requireNotNull(decodeCode(rendered(ean, 480, 610), 480, 610))
        val other = requireNotNull(scanned.alternate())
        assertTrue(listOf(scanned, other).any { it.format == CardFormat.EAN13 && it.payload == ean.payload })
        assertTrue(listOf(scanned, other).any { it.format == CardFormat.UPCA && it.payload == "036000291452" })
        assertTrue(ean.modules() == other.modules())
    }

    @Test fun rejectsBadChecksumTruncatedOrUnsupportedDataWithoutLoggingPayload() {
        val bad = listOf(
            CardFormat.EAN13 to "5901234123456", CardFormat.EAN8 to "9638507",
            CardFormat.UPCA to "036000291450", CardFormat.CODE128 to "ABC\u001D123",
            CardFormat.QR to "https://qr.nspk.ru/example", CardFormat.QR to "otpauth://totp/test",
            CardFormat.QR to "ST00012|Name=example", CardFormat.QR to "000201fixture",
            CardFormat.QR to "A".repeat(2049), CardFormat.QR to "\uFFFD"
        )
        for ((format, payload) in bad) {
            val error = runCatching { WalletCode(format, payload) }.exceptionOrNull()
            assertTrue(error is UnsupportedCode && error.message == null)
        }
        assertFalse(WalletCode(CardFormat.QR, "secret-code").toString().contains("secret-code"))
        assertNull(decodeCode(ByteArray(200 * 200), 200, 200))
    }

    @Test fun manualEntryRejectsWrongLengthsAndChecksumsWithoutNormalizingInput() {
        val good = mapOf(CardFormat.EAN13 to "0036000291452", CardFormat.EAN8 to "96385074",
            CardFormat.UPCA to "036000291452", CardFormat.CODE128 to "  000AB-1 ",
            CardFormat.QR to "  0001 Кириллица ")
        good.forEach { (format, input) ->
            val typed = requireNotNull(manualWalletCode(format, input))
            assertEquals(input, typed.payload)
            assertEquals(format, typed.format)
            assertEquals(WalletCode(format, input).modules(), typed.modules())
        }
        for ((kind, malformed) in listOf(CardFormat.EAN8 to "96385075", CardFormat.EAN13 to "003600029145",
            CardFormat.UPCA to " 036000291452", CardFormat.UPCA to "０36000291452",
            CardFormat.CODE128 to "Я", CardFormat.QR to "otpauth://synthetic")) {
            assertNull(manualWalletCode(kind, malformed))
        }
    }

    @Test fun code128DoesNotConfuseFunctionSymbolsWithDigitsOrChecksum() {
        assertTrue(plainCode128(byteArrayOf(105, 96, 97, 98, 99, 102, 106)))
        assertFalse(plainCode128(byteArrayOf(104, 96, 12, 72, 106)))
        assertFalse(plainCode128(byteArrayOf(104, 102, 10, 11, 106)))
        assertFalse(plainCode128(byteArrayOf(105, 96, 100, 97, 12, 106)))
    }

    @Test fun cameraLumaHandlesPaddingStrideAndNonzeroBufferPosition() {
        val data = ByteBuffer.wrap(byteArrayOf(0, 1, 0, 2, 0, 0, 3, 0, 4))
        data.position(1)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), lumaPlane(data, 2, 2, 5, 2))
        assertEquals(1, data.position())
        val original = WalletCode(CardFormat.QR, "000123")
        val bytes = rendered(original, 480, 320)
        val y = lumaPlane(ByteBuffer.wrap(bytes), 480, 320, 480, 1)
        assertTrue(decodeCode(y, 480, 320, thorough = false)?.payload == original.payload)
    }
}
