package dev.mishakov.pockethub.wallet

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.Result
import com.google.zxing.ResultMetadataType
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer

internal enum class CardFormat(val kind: BarcodeFormat, val title: String) {
    QR(BarcodeFormat.QR_CODE, "QR-код"),
    EAN13(BarcodeFormat.EAN_13, "EAN-13"),
    EAN8(BarcodeFormat.EAN_8, "EAN-8"),
    UPCA(BarcodeFormat.UPC_A, "UPC-A"),
    CODE128(BarcodeFormat.CODE_128, "Code 128")
}

internal class UnsupportedCode : IllegalArgumentException()

// Store text literally, never as a number, URI or loggable data class.
// A UPC-A symbol and EAN-13 with a leading zero have the very same bars.
internal class WalletCode(val format: CardFormat, val payload: String) {
    init {
        val valid = when (format) {
            CardFormat.QR -> payload.isNotEmpty() && payload.length <= 2048 &&
                payload.encodeToByteArray(throwOnInvalidSequence = true).size <= 2048 &&
                '\uFFFD' !in payload && payload.none { it.isISOControl() && it !in "\r\n\t" } &&
                !isPaymentOrSecret(payload)
            CardFormat.CODE128 -> payload.length in 1..48 && payload.all { it in ' '..'~' }
            CardFormat.EAN8 -> validGtin(payload, 8)
            CardFormat.EAN13 -> validGtin(payload, 13)
            CardFormat.UPCA -> validGtin(payload, 12)
        }
        if (!valid) throw UnsupportedCode()
    }

    override fun toString() = "WalletCode([redacted])"

    fun alternate(): WalletCode? = when {
        format == CardFormat.UPCA -> WalletCode(CardFormat.EAN13, "0" + payload)
        format == CardFormat.EAN13 && payload.startsWith("0") -> WalletCode(CardFormat.UPCA, payload.drop(1))
        else -> null
    }

    /** Minimal modules, including a 4-module QR border or 12 modules on both ends of a bar code. */
    fun modules(): BitMatrix {
        val hints = mutableMapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to 24)
        if (format == CardFormat.QR) {
            hints[EncodeHintType.MARGIN] = 4
            hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
        }
        return MultiFormatWriter().encode(payload, format.kind, 1, 1, hints)
    }
}

private fun validGtin(text: String, digits: Int): Boolean {
    if (text.length != digits || text.any { it !in '0'..'9' }) return false
    return text.reversed().mapIndexed { i, c -> (c - '0') * if (i % 2 == 0) 1 else 3 }.sum() % 10 == 0
}

// This is not an issuer check. Arbitrary rotating tokens are indistinguishable from static text.
private fun isPaymentOrSecret(text: String): Boolean {
    val value = text.trimStart().lowercase()
    return listOf("st0001", "000201", "otpauth:", "otpauth-migration:", "upi:", "bitcoin:", "ethereum:",
        "bank:", "sbp:", "sberpay:", "pay:", "payto:").any { value.startsWith(it) } ||
        listOf("qr.nspk.ru", "sub.nspk.ru", "qr.sberbank.ru", "pay.yandex.ru", "pay.google.com")
            .any { value.contains(it) }
}

// ZXing drops some function symbols from Result.text. Reject those instead of making a different card.
internal fun plainCode128(raw: ByteArray): Boolean {
    if (raw.size < 4 || raw.first().toInt() !in 103..105 || raw.last().toInt() != 106) return false
    var set = raw.first().toInt() - 103 // A=0, B=1, C=2. In set C, 96..99 are two literal digits.
    for (i in 1 until raw.size - 2) { // exclude checksum and stop
        when (raw[i].toInt()) {
            in 0..95, 98 -> Unit
            96, 97 -> if (set != 2) return false
            99 -> set = 2
            100 -> if (set == 1) return false else set = 1
            101 -> if (set == 0) return false else set = 0
            else -> return false
        }
    }
    return true
}

private fun scanned(result: Result): WalletCode {
    val format = CardFormat.entries.firstOrNull { it.kind == result.barcodeFormat } ?: throw UnsupportedCode()
    val metadata = result.resultMetadata
    // Do not silently drop GS1 separators, structured append, or unsupported character encodings.
    if (metadata?.containsKey(ResultMetadataType.STRUCTURED_APPEND_SEQUENCE) == true) throw UnsupportedCode()
    val sym = metadata?.get(ResultMetadataType.SYMBOLOGY_IDENTIFIER) as? String
    if (format == CardFormat.CODE128 && !plainCode128(result.rawBytes ?: throw UnsupportedCode())) throw UnsupportedCode()
    if (format == CardFormat.QR) {
        if (sym != null && sym !in setOf("]Q1", "]Q2")) throw UnsupportedCode()
        val segments = metadata?.get(ResultMetadataType.BYTE_SEGMENTS) as? List<*>
        segments?.forEach {
            val bytes = it as? ByteArray ?: throw UnsupportedCode()
            val literal = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
            if (literal == null || literal !in result.text) throw UnsupportedCode()
        }
    }
    return WalletCode(format, result.text).also { it.modules() }
}

internal fun decodeCode(y: ByteArray, width: Int, height: Int, thorough: Boolean = true): WalletCode? {
    require(width > 0 && height > 0 && width.toLong() * height == y.size.toLong())
    val hints = mutableMapOf<DecodeHintType, Any>(
        DecodeHintType.POSSIBLE_FORMATS to CardFormat.entries.map { it.kind },
        DecodeHintType.CHARACTER_SET to "UTF-8",
        DecodeHintType.ASSUME_GS1 to true
    )
    if (thorough) hints[DecodeHintType.TRY_HARDER] = true
    val reader = MultiFormatReader().apply { setHints(hints) }
    fun attempt(bytes: ByteArray, w: Int, h: Int): WalletCode? {
        val source = PlanarYUVLuminanceSource(bytes, w, h, 0, 0, w, h, false)
        val result = try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
        } catch (_: ReaderException) {
            return null
        } finally {
            reader.reset()
        }
        return scanned(result)
    }
    attempt(y, width, height)?.let { return it }
    // Camera sensor, EXIF orientation or a vertically printed bar code. ZXing handles reversal.
    val rotated = ByteArray(y.size)
    for (row in 0 until height) for (col in 0 until width) {
        rotated[col * height + height - 1 - row] = y[row * width + col]
    }
    return attempt(rotated, height, width)
}

/** The Y plane can have padding and its ByteBuffer need not start at offset zero. */
internal fun lumaPlane(buffer: ByteBuffer, width: Int, height: Int, stride: Int, step: Int): ByteArray {
    val data = buffer.duplicate()
    val start = data.position()
    val bytes = ByteArray(width * height)
    for (r in 0 until height) {
        val base = start + r * stride
        if (step == 1) {
            // Android's Buffer.position(Int) does not return ByteBuffer on all API levels.
            data.position(base)
            data.get(bytes, r * width, width)
        } else {
            for (col in 0 until width) bytes[r * width + col] = data.get(base + col * step)
        }
    }
    return bytes
}

/** Pixel-aligned rectangles with whole modules. Never interpolate an image of the symbol. */
internal fun forEachInk(
    matrix: BitMatrix, width: Int, height: Int,
    ink: (x: Int, y: Int, w: Int, h: Int) -> Unit
): Boolean {
    val linear = matrix.height == 1
    val rotate = linear && width / matrix.width < 2 && height / matrix.width > width / matrix.width
    val along = if (rotate) height else width
    val across = if (rotate) width else height
    val step = minOf(along / matrix.width, across / matrix.height)
    if (step < 1) return false
    val rowHeight = if (linear) minOf(across * 2 / 3, matrix.width * step / 2).coerceAtLeast(1) else step
    val left = (along - step * matrix.width) / 2
    val top = (across - rowHeight * matrix.height) / 2
    for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
        if (!matrix[x, y]) continue
        if (rotate) ink(top, left + x * step, rowHeight, step)
        else ink(left + x * step, top + y * rowHeight, step, rowHeight)
    }
    return true
}

/** Manual input is literal: no trim, digit substitution, padding or checksum repair. */
internal fun manualWalletCode(format: CardFormat, literal: String): WalletCode? =
    runCatching { WalletCode(format, literal).also { it.modules() } }.getOrNull()

internal fun manualFormatHint(format: CardFormat, russian: Boolean): String {
    val size = when (format) {
        CardFormat.EAN8 -> 8
        CardFormat.EAN13 -> 13
        CardFormat.UPCA -> 12
        else -> 0
    }
    return when {
        size != 0 -> if (russian) "$size цифр, включая контрольную. Начальные нули сохраняются."
            else "$size digits including the check digit. Leading zeros are preserved."
        format == CardFormat.QR -> if (russian) "Постоянный текст до 2048 байт, не платёжный и не одноразовый."
            else "Static text up to 2,048 bytes. No payment or one-time codes."
        else -> if (russian) "От 1 до 48 печатных ASCII-символов." else "1–48 printable ASCII characters."
    }
}
