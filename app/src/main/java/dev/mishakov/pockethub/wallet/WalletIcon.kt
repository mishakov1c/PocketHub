package dev.mishakov.pockethub.wallet

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

internal sealed interface WalletIconChange {
    data object Keep : WalletIconChange
    data object Remove : WalletIconChange
    class Replace(val image: WalletThumbnail) : WalletIconChange
}

internal fun readWalletIcon(resolver: ContentResolver, uri: Uri): WalletThumbnail {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    return requireNotNull(resolver.openInputStream(uri)).use { WalletThumbnail.fromImage(it) }
}

private const val EDGE = 128
private const val SAMPLE_EDGE = 384
private const val PNG_LIMIT = 80 * 1024

private fun InputStream.limitedBytes(max: Int): ByteArray {
    val result = ByteArrayOutputStream()
    val block = ByteArray(16 * 1024)
    while (true) {
        val n = read(block)
        if (n == -1) return result.toByteArray()
        require(n > 0 && result.size() + n <= max)
        result.write(block, 0, n)
    }
}

private fun bounds(bytes: ByteArray) = BitmapFactory.Options().apply {
    inJustDecodeBounds = true
    inScaled = false
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
    inJustDecodeBounds = false
    inPreferredConfig = Bitmap.Config.ARGB_8888
}

/** Decode the private cache defensively, independent of any previous validation. */
internal fun decodeWalletThumbnail(input: InputStream): Bitmap {
    val bytes = input.limitedBytes(PNG_LIMIT)
    val opts = bounds(bytes)
    require(opts.outMimeType == "image/png" && opts.outWidth == EDGE && opts.outHeight == EDGE)
    return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
}

/** The only icon accepted by the store is a freshly rendered, metadata-free PNG. */
internal class WalletThumbnail private constructor(private val png: ByteArray) {
    fun bytes() = png.copyOf()
    fun preview() = png.inputStream().use { decodeWalletThumbnail(it) }
    override fun toString() = "WalletThumbnail([redacted])"

    companion object {
        const val MAX_INPUT = 8 * 1024 * 1024

        fun fromImage(input: InputStream): WalletThumbnail {
            val raw = input.limitedBytes(MAX_INPUT)
            val opts = bounds(raw)
            // The picker filter is not validation. Some decoders can return nonzero
            // placeholder dimensions even when they could not identify an image.
            require(opts.outMimeType?.startsWith("image/") == true)
            require(opts.outWidth in 1..8192 && opts.outHeight in 1..8192 &&
                opts.outWidth.toLong() * opts.outHeight <= 32_000_000)
            val largest = maxOf(opts.outWidth, opts.outHeight)
            opts.inSampleSize = 1
            while (largest > SAMPLE_EDGE * opts.inSampleSize) opts.inSampleSize *= 2
            val orientation = if (opts.outMimeType == "image/jpeg") {
                try {
                    raw.inputStream().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
                } catch (_: IOException) { 1 }
            } else 1
            val source = requireNotNull(BitmapFactory.decodeByteArray(raw, 0, raw.size, opts))
            try {
                require(source.width in 1..SAMPLE_EDGE && source.height in 1..SAMPLE_EDGE)
                val target = Bitmap.createBitmap(EDGE, EDGE, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(target)
                    canvas.translate(EDGE / 2f, EDGE / 2f)
                    when (orientation) {
                        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> canvas.scale(-1f, 1f)
                        ExifInterface.ORIENTATION_ROTATE_180 -> canvas.rotate(180f)
                        ExifInterface.ORIENTATION_FLIP_VERTICAL -> canvas.scale(1f, -1f)
                        ExifInterface.ORIENTATION_TRANSPOSE -> { canvas.rotate(90f); canvas.scale(1f, -1f) }
                        ExifInterface.ORIENTATION_ROTATE_90 -> canvas.rotate(90f)
                        ExifInterface.ORIENTATION_TRANSVERSE -> { canvas.rotate(90f); canvas.scale(-1f, 1f) }
                        ExifInterface.ORIENTATION_ROTATE_270 -> canvas.rotate(270f)
                    }
                    val scale = EDGE.toFloat() / maxOf(source.width, source.height)
                    val x = source.width * scale / 2f
                    val y = source.height * scale / 2f
                    canvas.drawBitmap(source, null, RectF(-x, -y, x, y), Paint(Paint.FILTER_BITMAP_FLAG))
                    val output = ByteArrayOutputStream()
                    check(target.compress(Bitmap.CompressFormat.PNG, 100, output))
                    require(output.size() in 1..PNG_LIMIT)
                    return WalletThumbnail(output.toByteArray())
                } finally { target.recycle() }
            } finally { source.recycle() }
        }
    }
}
