package be.whiteshade.atelierra

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Enregistre les photos dans la galerie, avec un cartouche technique incrusté. */
object PhotoSaver {

    /** Ajoute en bas à gauche un cartouche « produit · cotes · échelle 1:1 ». */
    fun withCaption(src: Bitmap, line: String, opaque: Boolean = false): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        if (opaque) c.drawColor(Color.WHITE)
        c.drawBitmap(src, 0f, 0f, null)
        val u = src.width / 1080f
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 34f * u; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B8C0C8"); textSize = 26f * u; typeface = Typeface.SANS_SERIF
        }
        val l2 = "Échelle 1:1 · Atelier RA"
        val pad = 26f * u
        val w = maxOf(title.measureText(line), sub.measureText(l2)) + pad * 2 + 14f * u
        val h = 34f * u + 26f * u + pad * 2 + 10f * u
        val left = 36f * u
        val bottom = src.height - 48f * u
        val box = RectF(left, bottom - h, left + w, bottom)
        c.drawRoundRect(box, 18f * u, 18f * u, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(205, 22, 24, 27) })
        c.drawRect(box.left, box.top + 16f * u, box.left + 6f * u, box.bottom - 16f * u,
            Paint().apply { color = Color.parseColor("#17C26B") })
        c.drawText(line, box.left + pad + 14f * u, box.top + pad + 30f * u, title)
        c.drawText(l2, box.left + pad + 14f * u, box.bottom - pad - 4f * u, sub)
        return out
    }

    fun save(context: Context, bmp: Bitmap, prefix: String): Uri? {
        val name = "${prefix}_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date()) + ".jpg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AtelierRA")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
                resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 94, it) }
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "AtelierRA")
                    .apply { mkdirs() }
                val f = File(dir, name)
                f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 94, it) }
                MediaScannerConnection.scanFile(context, arrayOf(f.absolutePath), arrayOf("image/jpeg"), null)
                Uri.fromFile(f)
            }
        } catch (e: Exception) {
            null
        }
    }
}
