package com.hatvpip.receiver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import java.io.ByteArrayOutputStream

/** Draws an installed app's icon as a square PNG for Home Assistant. */
object AppIcons {
    /** Base64 PNG (no line breaks) of [packageName]'s icon, or null if it has none. */
    fun pngBase64(context: Context, packageName: String, size: Int): String? {
        val drawable = runCatching { context.packageManager.getApplicationIcon(packageName) }
            .getOrNull() ?: return null
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        return try {
            drawable.setBounds(0, 0, size, size)
            drawable.draw(Canvas(bitmap))
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: RuntimeException) {
            null
        } finally {
            bitmap.recycle()
        }
    }
}
