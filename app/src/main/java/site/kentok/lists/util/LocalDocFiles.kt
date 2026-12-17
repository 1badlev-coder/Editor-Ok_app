package site.kentok.lists.util

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File

/**
 * Файлы документов «Только локальное хранение»: папка Editor-OK, файл имя_документа.edOk.
 * Android 10+ — Documents/Editor-OK через MediaStore (разрешения не нужны, папка видна в «Файлах»);
 * Android 8–9 — папка Editor-OK в каталоге приложения на накопителе.
 */
object LocalDocFiles {
    private const val DIR = "Editor-OK"

    private fun safe(name: String): String {
        val n = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim()
        return if (n.isEmpty()) "document.edOk" else n
    }

    private fun legacyDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, DIR).apply { mkdirs() }

    private fun find(ctx: Context, name: String): Uri? {
        val col = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        ctx.contentResolver.query(
            col,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf(name, "Documents/$DIR%"),
            null
        )?.use { c ->
            if (c.moveToFirst()) return android.content.ContentUris.withAppendedId(col, c.getLong(0))
        }
        return null
    }

    fun write(ctx: Context, rawName: String, content: String): Boolean {
        val name = safe(rawName)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val uri = find(ctx, name) ?: ctx.contentResolver.insert(
                    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/$DIR")
                    }
                ) ?: return false
                ctx.contentResolver.openOutputStream(uri, "wt")?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                true
            } else {
                File(legacyDir(ctx), name).writeText(content, Charsets.UTF_8)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun delete(ctx: Context, rawName: String): Boolean {
        val name = safe(rawName)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val uri = find(ctx, name) ?: return true
                ctx.contentResolver.delete(uri, null, null) > 0
            } else {
                File(legacyDir(ctx), name).delete()
            }
        } catch (_: Exception) {
            false
        }
    }
}
