package com.example.melodyfinder

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 下载中心：统一管理下载进度与「已下载」状态，供列表页和播放页共用。
 *
 * 关键点（踩过的坑）：
 *  SAF 的 createDocument 写完文件不会触发媒体扫描，MediaStore 里查不到，
 *  导致「下载了但本地音乐没有」。所以落盘后必须主动 MediaScannerConnection.scanFile。
 */
object DownloadManager {

    private const val PREFS = "melodyfinder_dl"
    private const val KEY_DONE = "downloaded_keys"

    /** key = "title|artist" -> 0..100 */
    private val progress = ConcurrentHashMap<String, Int>()
    private val downloaded = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    /** 记录每首已下载歌曲的真实时长，供本地列表展示 */
    private val durations = ConcurrentHashMap<String, Long>()
    private val io = Executors.newFixedThreadPool(2)

    /** 任何状态变化都通知 UI 刷新 */
    @Volatile var onChange: (() -> Unit)? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun init(ctx: Context) {
        if (downloaded.isNotEmpty()) return
        prefs(ctx).getStringSet(KEY_DONE, emptySet())?.let { downloaded.addAll(it) }
        // 恢复上次记录的时长
        prefs(ctx).all.forEach { (k, v) ->
            if (k.startsWith("dur:") && v is Long) durations[k.removePrefix("dur:")] = v
        }
    }

    /** 已记录的真实时长（毫秒），没有则 0 */
    fun durationOf(title: String, artist: String): Long = durations[key(title, artist)] ?: 0L

    private fun rememberDuration(ctx: Context, k: String, ms: Long) {
        if (ms <= 0) return
        durations[k] = ms
        prefs(ctx).edit().putLong("dur:$k", ms).apply()
    }

    fun key(title: String, artist: String) = "$title|$artist"

    fun pctOf(k: String): Int = progress[k] ?: -1

    fun isDownloading(k: String): Boolean = progress.containsKey(k)

    fun isDownloaded(k: String): Boolean = downloaded.contains(k)

    /** 把已存在的文件登记为「已下载」（用于补录历史文件） */
    fun markDownloaded(ctx: Context, title: String, artist: String, durationMs: Long = 0L) {
        val k = key(title, artist)
        if (downloaded.add(k)) persist(ctx)
        if (durationMs > 0 && !durations.containsKey(k)) rememberDuration(ctx, k, durationMs)
    }

    /** 从「已下载」记录里移除（在线列表的下载按钮会恢复可点） */
    fun forgetSong(title: String, artist: String) {
        val k = key(title, artist)
        downloaded.remove(k)
        durations.remove(k)
    }

    private fun persist(ctx: Context) {
        prefs(ctx).edit().putStringSet(KEY_DONE, HashSet(downloaded)).apply()
    }

    private fun notifyChange() {
        onChange?.invoke()
    }

    /** 从 treeUri 推算文件在磁盘上的绝对路径（主存储最常见，失败返回 null）。 */
    private fun absPath(treeUri: Uri, name: String): String? = try {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)   // 形如 primary:MelodyFinder
        val parts = docId.split(":", limit = 2)
        if (parts.size == 2) {
            val volume = when (parts[0]) {
                "primary" -> "/storage/emulated/0"
                else -> "/storage/${parts[0]}"
            }
            val sub = parts[1].trim('/')
            if (sub.isEmpty()) "$volume/$name" else "$volume/$sub/$name"
        } else null
    } catch (_: Exception) {
        null
    }

    /**
     * 开始下载一首歌：取音源 -> 落缓存 -> 转 MP3 -> 写入 SAF -> 触发媒体扫描。
     * 全程更新 progress，供两个页面显示相同的填充进度。
     */
    fun start(
        ctx: Context,
        treeUri: Uri,
        song: SongCatalog.Song,
        onDone: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val k = key(song.title, song.artist)
        if (downloaded.contains(k) || progress.containsKey(k)) return
        progress[k] = 0
        notifyChange()

        io.execute {
            var src: File? = null
            var mp3: File? = null
            try {
                val best = MusicSource.matchSources(song).first()
                val stream = MusicSource.resolve(best)

                val tmp = File(ctx.cacheDir, "dl").apply { mkdirs() }
                src = File(tmp, "src_${System.nanoTime()}.m4a")
                Downloader.fetchToFile(stream, src) { got, total ->
                    val pct = if (total > 0) (got * 100 / total).toInt() else 0
                    progress[k] = (pct / 2).coerceIn(0, 45)
                    notifyChange()
                }
                if (!progress.containsKey(k)) throw IllegalStateException("已取消")

                mp3 = File(tmp, "out_${System.nanoTime()}.mp3")
                Mp3Encoder.transcode(src, mp3) { p ->
                    progress[k] = 50 + (p.percent * 45 / 100)
                    notifyChange()
                }

                val name = Downloader.safeFileName("${song.title} - ${song.artist}") + ".mp3"
                val savedName = Downloader.saveFile(ctx, treeUri, mp3, name)

                // 关键：让 MediaStore 立刻认识这个新文件
                absPath(treeUri, savedName)?.let { p ->
                    runCatching {
                        MediaScannerConnection.scanFile(ctx, arrayOf(p), arrayOf("audio/mpeg"), null)
                    }
                }

                progress[k] = 100
                downloaded.add(k)
                // 记录真实时长（纯 Java 解析帧头，避免 MediaMetadataRetriever 读 SAF 失败）
                val ms = AudioDuration.of(mp3)
                rememberDuration(ctx, k, ms)
                persist(ctx)
                notifyChange()
                onDone(true, savedName)

                io.execute {
                    Thread.sleep(1200)
                    progress.remove(k)
                    notifyChange()
                }
            } catch (e: Exception) {
                android.util.Log.e("MelodyDl", "download failed: ${song.title}", e)
                progress.remove(k)
                notifyChange()
                onDone(false, e.message ?: "下载失败")
            } finally {
                runCatching { src?.delete() }
                runCatching { mp3?.delete() }
            }
        }
    }

    /** 把已下载但未被 MediaStore 索引的文件补扫一遍。 */
    fun rescanFolder(ctx: Context, treeUri: Uri) {
        io.execute {
            runCatching {
                val dirUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri, DocumentsContract.getTreeDocumentId(treeUri)
                )
                val names = DocumentHelper.listFileNames(ctx, dirUri)
                val paths = names.mapNotNull { absPath(treeUri, it) }.filter { File(it).exists() }
                if (paths.isNotEmpty()) {
                    MediaScannerConnection.scanFile(ctx, paths.toTypedArray(), null, null)
                }
            }
        }
    }
}
