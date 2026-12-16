package dev.mishakov.pockethub.wallet

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** No retained URI grants or temporary files. Bound both compressed bytes and decoded pixel count. */
internal fun readWalletPhoto(resolver: ContentResolver, uri: Uri): WalletCode? {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    return requireNotNull(resolver.openInputStream(uri)).use { readWalletImage(it) }
}

internal fun readWalletImage(input: InputStream): WalletCode? {
    val buf = ByteArray(16 * 1024)
    val image = ByteArrayOutputStream()
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        require(n > 0 && image.size() + n <= 16 * 1024 * 1024)
        image.write(buf, 0, n)
    }
    val raw = image.toByteArray()
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
    val longest = maxOf(options.outWidth, options.outHeight)
    require(options.outWidth > 0 && options.outHeight > 0 && longest <= 32768)
    while (longest > 2048 * options.inSampleSize.coerceAtLeast(1)) {
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    }
    options.inJustDecodeBounds = false
    options.inPreferredConfig = Bitmap.Config.ARGB_8888
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(raw, 0, raw.size, options))
    return try { scanWalletBitmap(bitmap) } finally { bitmap.recycle() }
}

private fun scanWalletBitmap(bitmap: Bitmap): WalletCode? {
    val width = bitmap.width
    val height = bitmap.height
    val gray = ByteArray(width * height)
    val row = IntArray(width)
    for (r in 0 until height) {
        bitmap.getPixels(row, 0, width, 0, r, width, 1)
        for (c in 0 until width) {
            val p = row[c]
            val alpha = p ushr 24
            val value = ((p shr 16 and 255) + 2 * (p shr 8 and 255) + (p and 255)) / 4
            // Black on a transparent background must decode as black on white.
            gray[r * width + c] = (255 - (255 - value) * alpha / 255).toByte()
        }
    }
    return decodeCode(gray, width, height)
}

private const val LOCAL_PHOTO_BYTES = 2 * 1024 * 1024
private const val LOCAL_PHOTO_SIDE = 2048
private const val PICKER_MAX_BYTES = 16 * 1024 * 1024

internal class WalletLocalPhoto private constructor(private val data: ByteArray) {
    fun bytes() = data.copyOf()
    override fun toString() = "WalletLocalPhoto([redacted])"

    companion object {
        fun sanitized(bitmap: Bitmap): WalletLocalPhoto {
            require(bitmap.width in 1..LOCAL_PHOTO_SIDE && bitmap.height in 1..LOCAL_PHOTO_SIDE)
            val encoded = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 82, encoded))
            val bytes = encoded.toByteArray()
            require(bytes.size in 1..LOCAL_PHOTO_BYTES)
            return WalletLocalPhoto(bytes)
        }
    }
}

internal sealed interface WalletPhotoChange {
    data object Keep : WalletPhotoChange
    data object Remove : WalletPhotoChange
    class Replace(val photo: WalletLocalPhoto) : WalletPhotoChange
}

internal class WalletPhotoImport(val code: WalletCode?, val image: WalletLocalPhoto, val unsupported: Boolean) {
    override fun toString() = "WalletPhotoImport([redacted])"
}

private fun readPhotoInput(input: InputStream, max: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val size = input.read(buffer)
        if (size < 0) return output.toByteArray()
        require(size > 0 && output.size() + size <= max)
        output.write(buffer, 0, size)
    }
}

private fun boundedPhotoBitmap(raw: ByteArray): Bitmap {
    if (android.os.Build.VERSION.SDK_INT >= 28) {
        return android.graphics.ImageDecoder.decodeBitmap(
            android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(raw))
        ) { decoder, info, _ ->
            val width = info.size.width
            val height = info.size.height
            require(width in 1..32768 && height in 1..32768 && width.toLong() * height <= 128L * 1024 * 1024)
            val ratio = (maxOf(width, height).toDouble() / LOCAL_PHOTO_SIDE).coerceAtLeast(1.0)
            decoder.setTargetSize((width / ratio).toInt().coerceAtLeast(1), (height / ratio).toInt().coerceAtLeast(1))
            decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
    require(options.outWidth in 1..32768 && options.outHeight in 1..32768 &&
        options.outWidth.toLong() * options.outHeight <= 128L * 1024 * 1024)
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > LOCAL_PHOTO_SIDE)
        options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    options.inPreferredConfig = Bitmap.Config.ARGB_8888
    return requireNotNull(BitmapFactory.decodeByteArray(raw, 0, raw.size, options))
}

internal fun readWalletPhotoWithCopy(resolver: ContentResolver, uri: Uri, scan: Boolean): WalletPhotoImport {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val raw = requireNotNull(resolver.openInputStream(uri)).use { readPhotoInput(it, PICKER_MAX_BYTES) }
    val bitmap = boundedPhotoBitmap(raw)
    try {
        val copy = WalletLocalPhoto.sanitized(bitmap)
        if (!scan) return WalletPhotoImport(null, copy, false)
        // Keep a usable local photo even if the customer opts to type the code.
        var unsupported = false
        val code = try { scanWalletBitmap(bitmap) } catch (_: UnsupportedCode) {
            unsupported = true
            null
        }
        return WalletPhotoImport(code, copy, unsupported)
    } finally { bitmap.recycle() }
}

internal fun readStoredWalletPhoto(input: InputStream): Bitmap {
    val raw = readPhotoInput(input, LOCAL_PHOTO_BYTES)
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
    require(options.outMimeType == "image/jpeg" && options.outWidth in 1..LOCAL_PHOTO_SIDE &&
        options.outHeight in 1..LOCAL_PHOTO_SIDE)
    return requireNotNull(BitmapFactory.decodeByteArray(raw, 0, raw.size))
}
