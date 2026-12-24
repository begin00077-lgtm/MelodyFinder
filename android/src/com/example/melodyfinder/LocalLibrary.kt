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

    fun scan(
        context: Context,
        downloadTree: Uri?,
        extraDirs: List<String> = emptyList(),
    ): List<Track> {
        val out = LinkedHashMap<Long, Track>()   // key = 文件大小（同一文件唯一）

        // ---------- 1) 本 App 下载目录（默认只扫这里）（SAF 直接列目录） ----------
        if (downloadTree != null) {
            try {
                val dir = DocumentsContract.buildDocumentUriUsingTree(
                    downloadTree, DocumentsContract.getTreeDocumentId(downloadTree)
                )
                // 卸载重装会清掉持久化 URI 授权，这里显式检查并记录
                val canRead = try {
                    context.contentResolver.openInputStream(dir)?.use { true } ?: false
                } catch (e: Exception) {
                    android.util.Log.w("MelodyLocal", "SAF 无法访问 $dir: ${e.message}")
                    false
                }
                if (!canRead) {
                    android.util.Log.w("MelodyLocal", "SAF 授权已失效，需要重新选择下载文件夹")
                }
                val listed = DocumentHelper.listFiles(context, dir)
                android.util.Log.i("MelodyLocal", "SAF 目录共 ${listed.size} 个文件")
                for ((name, uri) in listed) {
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
                    out[size] = Track(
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

        // ---------- 2) 用户手动添加的目录（可选） ----------
        // 默认只扫本 App 的下载目录，其余目录由用户手动添加。
        val audioExt = setOf("mp3", "m4a", "flac", "wav", "ogg", "aac")
        for (rootPath in extraDirs) {
            val root = File(rootPath)
            if (!root.isDirectory) continue
            root.walkTopDown().maxDepth(3).forEach { f ->
                if (!f.isFile) return@forEach
                val ext = f.extension.lowercase()
                if (ext !in audioExt) return@forEach
                if (f.length() < 512 * 1024) return@forEach
                val base = f.nameWithoutExtension
                val title: String
                val artist: String
                val dash = base.lastIndexOf(" - ")
                if (dash > 0) {
                    title = base.substring(0, dash).trim()
                    artist = base.substring(dash + 3).trim().ifBlank { "未知歌手" }
                } else {
                    title = base.trim()
                    artist = "未知歌手"
                }
                val dur = AudioDuration.of(f)
                out[f.length()] = Track(
                    id = "file:" + f.absolutePath,
                    title = title.ifBlank { base },
                    artist = artist,
                    album = "",
                    durationMs = dur,
                    uri = Uri.fromFile(f),
                    size = f.length(),
                    durationKnown = dur > 0,
                )
            }
        }
        if (extraDirs.isNotEmpty()) {
            android.util.Log.i("MelodyLocal", "额外目录 ${extraDirs.size} 个，共 ${out.size} 首")
        }

        // ---- 最终去重：同一文件可能被 MediaStore / SAF / 文件系统重复扫到 ----
        // 用「文件大小」作为主键最可靠（同一文件 size 完全相同），
        // 保留信息更全的那条（有时长、歌手不是"未知歌手"的优先）。
        val bySize = LinkedHashMap<Long, Track>()
        for (t in out.values) {
            val prev = bySize[t.size]
            if (prev == null) {
                bySize[t.size] = t
            } else {
                val better = when {
                    prev.durationMs <= 0 && t.durationMs > 0 -> t
                    prev.artist == "未知歌手" && t.artist != "未知歌手" -> t
                    prev.title.contains(" - ") && !t.title.contains(" - ") -> t
                    else -> prev
                }
                bySize[t.size] = better
            }
        }

        return bySize.values.sortedWith(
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
