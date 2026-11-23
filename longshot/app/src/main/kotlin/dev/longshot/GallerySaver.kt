package dev.longshot

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore

/** Saves a bitmap to Pictures/LongShot. Returns the content URI, or null on failure. */
object GallerySaver {
    fun save(context: Context, bmp: Bitmap): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "longshot_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LongShot")
        }
        val uri: Uri = try {
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
        } catch (e: Exception) {
            return null
        }
        val out = try {
            context.contentResolver.openOutputStream(uri) ?: return null
        } catch (e: Exception) {
            return null
        }
        try {
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                context.contentResolver.delete(uri, null, null)
                return null
            }
            return uri
        } catch (e: Exception) {
            context.contentResolver.delete(uri, null, null)
            return null
        } finally {
            try { out.close() } catch (_: Exception) {}
        }
    }
}
