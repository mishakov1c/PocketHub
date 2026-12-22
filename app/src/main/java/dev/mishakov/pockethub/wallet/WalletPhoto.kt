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
    val width = bitmap.width
    val height = bitmap.height
    val y = try {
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
        gray
    } finally {
        bitmap.recycle()
    }
    return decodeCode(y, width, height)
}
