package com.example.melodyfinder

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File

/**
 * 本地音乐。
 *
 * 两个来源合并（去重）：
 *  1. MediaStore 里的音频（手机会自动索引的）
 *  2. 用户选定的下载目录（SAF 写入的文件 MediaStore 未必认得，这里直接列目录兜底）
 */
object LocalLibrary {

    data class Track(
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val uri: Uri,
        val size: Long,
        val durationKnown: Boolean = true,
    )

    fun scan(context: Context, downloadTree: Uri?): List<Track> {
        val out = LinkedHashMap<String, Track>()   // key = displayName/title

        // ---------- 1) MediaStore ----------
        val proj = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
        )
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj, null, null,
                MediaStore.Audio.Media.DATE_MODIFIED + " DESC"
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val iArt = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                while (c.moveToNext()) {
                    val dur = c.getLong(iDur)
                    val size = c.getLong(iSize)
                    if (dur < 30_000 || size < 512 * 1024) continue
                    val id = c.getLong(iId)
                    val title = c.getString(iTitle)?.trim().orEmpty().ifBlank { "未知歌曲" }
                    val artist = c.getString(iArt)?.trim().orEmpty()
                        .let { if (it.isBlank() || it == "<unknown>") "未知歌手" else it }
                    out[title + "|" + size] = Track(
                        id = "ms:$id",
                        title = title,
                        artist = artist,
                        album = c.getString(iAlbum)?.trim().orEmpty(),
                        durationMs = dur,
                        uri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id
                        ),
                        size = size,
                    )
                }
            }
        } catch (_: Exception) {
        }

        // ---------- 2) 下载目录（SAF 直接列目录） ----------
        if (downloadTree != null) {
            try {
                val dir = DocumentsContract.buildDocumentUriUsingTree(
                    downloadTree, DocumentsContract.getTreeDocumentId(downloadTree)
                )
                for ((name, uri) in DocumentHelper.listFiles(context, dir)) {
                    if (!name.lowercase().endsWith(".mp3") &&
                        !name.lowercase().endsWith(".m4a") &&
                        !name.lowercase().endsWith(".flac")
                    ) continue
                    val size = runCatching {
                        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
                    }.getOrNull() ?: 0L
                    // "歌名 - 歌手.mp3" 拆分
                    val base = name.substringBeforeLast('.')
                    val title: String
                    val artist: String
                    val dash = base.lastIndexOf(" - ")
                    if (dash > 0) {
                        title = base.substring(0, dash).trim()
                        artist = base.substring(dash + 3).trim().ifBlank { "未知歌手" }
                    } else {
                        title = base.trim(); artist = "未知歌手"
                    }
                    val dur = AudioDuration.of(context, uri)
                    android.util.Log.i("MelodyDur", "name=$name size=$size dur=$dur")
                    out[title + "|" + size] = Track(
                        id = "saf:" + uri.toString(),
                        title = title.ifBlank { base },
                        artist = artist,
                        album = "",
                        durationMs = dur,
                        uri = uri,
                        size = size,
                        durationKnown = dur > 0,
                    )
                }
            } catch (_: Exception) {
            }
        }

        return out.values.sortedWith(
            compareByDescending<Track> { it.size }.thenBy { it.title }
        )
    }

    fun delete(context: Context, t: Track): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.contentResolver.delete(t.uri, null, null) > 0
        } else {
            context.contentResolver.delete(t.uri, null, null) > 0
        }
    } catch (_: Exception) {
        // 删不掉就试 DocumentsContract（SAF 文档）
        try { DocumentsContract.deleteDocument(context.contentResolver, t.uri) } catch (_: Exception) { false }
    }

    fun fmtSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
