package com.xdown.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import java.io.File

object VaultThumbnailLoader {

    private val cache = object : LruCache<String, Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun getCached(id: String): Bitmap? = cache.get(id)

    fun load(context: Context, item: VaultItem): Bitmap? {
        if (item.isAudio) return null
        cache.get(item.id)?.let { return it }

        val retriever = MediaMetadataRetriever()
        return try {
            val ready = when {
                item.filePath.isNotBlank() && File(item.filePath).exists() -> {
                    retriever.setDataSource(item.filePath)
                    true
                }
                item.uriString.isNotBlank() -> {
                    retriever.setDataSource(context, Uri.parse(item.uriString))
                    true
                }
                else -> false
            }
            if (!ready) return null

            val frame = extractFrame(retriever, 1_000_000L) ?: extractFrame(retriever, 0L) ?: return null
            cache.put(item.id, frame)
            frame
        } catch (_: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun extractFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 220, 160)
        } else {
            val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val ratio = (220f / raw.width.coerceAtLeast(1)).coerceAtMost(1f)
            if (ratio < 1f) {
                val scaled = Bitmap.createScaledBitmap(
                    raw,
                    (raw.width * ratio).toInt().coerceAtLeast(1),
                    (raw.height * ratio).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled != raw) raw.recycle()
                scaled
            } else {
                raw
            }
        }
    }
}
