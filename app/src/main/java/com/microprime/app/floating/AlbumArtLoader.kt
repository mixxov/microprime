package com.microprime.app.floating

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import java.io.File

/**
 * Загрузка обложки трека (album art).
 *
 * Обложка показывается в медиа-панели системы (экран блокировки,
 * шторка, Android Auto) и делает приложение «взрослым» в глазах
 * пользователя.
 *
 * Источники пробуются по очереди:
 *  1. встроенная обложка в самом файле (MP3/FLAC/M4A);
 *  2. обложка из MediaStore, если файл ещё доступен по MediaStore-ID.
 *
 * Результат кэшируется: повторный запрос того же трека не читает файл.
 */
object AlbumArtLoader {

    /** Кэш «путь -> обложка» (последние треки). */
    private val cache = LinkedHashMap<String, Bitmap?>(8, 0.75f, true)

    /**
     * Возвращает обложку трека или null, если её нет.
     *
     * @param path путь к аудиофайлу
     */
    @Synchronized
    fun load(context: Context, path: String): Bitmap? {
        cache[path]?.let { return it }
        val art = extractEmbedded(path) ?: loadFromMediaStore(context, path)
        cache[path] = art
        return art
    }

    /** Достаёт встроенную обложку из самого файла. */
    private fun extractEmbedded(path: String): Bitmap? {
        return try {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(path)
                // embeddedPicture — сырые байты (JPEG/PNG), декодируем сами.
                val bytes = retriever.embeddedPicture ?: return null
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } finally {
                retriever.release()
            }
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Ищет обложку в MediaStore по имени файла.
     *
     * MediaStore отдаёт готовый thumb, но он мелкий (512 px) — для
     * экрана блокировки этого достаточно.
     */
    private fun loadFromMediaStore(context: Context, path: String): Bitmap? {
        val fileName = File(path).name
        val collection = try {
            android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        } catch (t: Throwable) {
            return null
        }

        return try {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.ALBUM_ID),
                "${MediaStore.Audio.Media.DISPLAY_NAME} = ?",
                arrayOf(fileName),
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val albumId = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID))
                loadAlbumArt(context, albumId)
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** Загружает обложку альбома по album_id. */
    private fun loadAlbumArt(context: Context, albumId: Long): Bitmap? {
        return try {
            val uri = android.content.ContentUris.withAppendedId(
                android.provider.MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI,
                albumId
            )
            context.contentResolver.openInputStream(uri)?.use { input ->
                android.graphics.BitmapFactory.decodeStream(input)
            }
        } catch (t: Throwable) {
            null
        }
    }
}
