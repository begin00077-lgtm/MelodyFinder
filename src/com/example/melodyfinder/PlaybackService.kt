package com.example.melodyfinder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 极简播放服务。
 *
 * 与原版的关键差异（原版 v1.3 的 ANR 根因就出在这里）：
 *  - 原版调用 startForegroundService() 却从不调用 startForeground()，
 *    于是 5 秒后必崩（Context.startForegroundService() did not then call Service.startForeground）。
 *  - 这里在 onCreate 里先建通知渠道，在 onStartCommand 里立刻 startForeground()，
 *    满足 Android 8+ 的硬性要求。
 */
class PlaybackService : Service() {

    companion object {
        const val ACTION_START_PLAYBACK = "com.example.melodyfinder.START_PLAYBACK"
        const val CHANNEL_ID = "melody_playback"
        const val NOTIF_ID = 1001
        const val ACTION_TOGGLE = "com.example.melodyfinder.TOGGLE"
        /** 缓存保留天数：超过这么多天没播放就自动删除 */
        const val CACHE_KEEP_DAYS = 7
        const val ACTION_NEXT = "com.example.melodyfinder.NEXT"
        const val ACTION_PREV = "com.example.melodyfinder.PREV"
        const val ACTION_CLOSE = "com.example.melodyfinder.CLOSE"

        @Volatile var instance: PlaybackService? = null
            private set

        fun start(context: Context) {
            val i = Intent(context, PlaybackService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }
    }

    inner class LocalBinder : Binder() {
        fun get(): PlaybackService = this@PlaybackService
    }

    private val binder = LocalBinder()
    private var mp: MediaPlayer? = null

    var onState: ((playing: Boolean, positionMs: Long, durationMs: Long) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onCompleted: (() -> Unit)? = null
    /** 通知栏「下一首 / 上一首 / 关闭」回调，由 MainActivity 接线 */
    var onNext: (() -> Unit)? = null
    var onPrev: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 必须在 5 秒内调用，否则 ANR。
        // 但如果 App 正在前台（appVisible=true），不应把控制器显示出来：
        // 用 startForeground 挂一条低优先级的空状态，随后立刻 stopForeground 移除。
        startForeground(NOTIF_ID, buildNotification("准备播放"))
        if (appVisible) {
            runCatching {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }

        when (intent?.action) {
            ACTION_TOGGLE -> runCatching { toggle() }
            ACTION_NEXT -> runCatching { onNext?.invoke(); }
            ACTION_PREV -> runCatching { onPrev?.invoke(); }
            ACTION_CLOSE -> {
                runCatching { onClose?.invoke() }
                stopForeground(true)
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID, "播放控制", NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "音乐播放状态"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    /** App 是否在前台：在前台时不显示通知控制器 */
    @Volatile
    var appVisible = false

    /** 当前通知栏里是否真的显示了控制器（用于判断要不要刷新） */
    @Volatile
    private var hasShownNotification = false

    /** 用 App 图标作为通知封面 */
    private fun iconBitmap(): android.graphics.Bitmap? = try {
        val d = android.graphics.drawable.Icon.createWithResource(
            this, R.mipmap.ic_launcher
        ).loadDrawable(this)
        if (d == null) null else {
            val bmp = android.graphics.Bitmap.createBitmap(
                d.intrinsicWidth.coerceAtLeast(1), d.intrinsicHeight.coerceAtLeast(1),
                android.graphics.Bitmap.Config.ARGB_8888
            )
            val c = android.graphics.Canvas(bmp)
            d.setBounds(0, 0, c.width, c.height)
            d.draw(c)
            bmp
        }
    } catch (_: Throwable) {
        null
    }

    private fun actionIntent(action: String, code: Int): PendingIntent {
        val i = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 当前没播放时，回落到上次保存的状态，
        // 这样清后台重启后通知栏仍显示上次那首歌，而不是「未在播放」。
        var song = currentSong
        if (song == null) {
            val sp = getSharedPreferences("melodyfinder_state", MODE_PRIVATE)
            val t = sp.getString("title", null)
            val a = sp.getString("artist", "")
            if (!t.isNullOrBlank()) {
                song = SongCatalog.Song(t, a ?: "", sp.getLong("songDur", 0L))
            }
        }
        val isPlayingNow = try { mp?.isPlaying() == true } catch (_: Exception) { false }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        builder.setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(song?.title ?: "未在播放")
            .setContentText(
                song?.let { if (isPlayingNow) it.artist else "${it.artist} · 已暂停" }
                    ?: "打开 MelodyFinder 选一首歌"
            )
            .setContentIntent(open)
            .setOngoing(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)

        iconBitmap()?.let { builder.setLargeIcon(it) }

        // 上一首 / 播放暂停 / 下一首 / 关闭
        builder.addAction(
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_prev),
                "上一首", actionIntent(ACTION_PREV, 1)
            ).build()
        )
        builder.addAction(
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(
                    this, if (isPlayingNow) R.drawable.ic_pause else R.drawable.ic_play
                ),
                if (isPlayingNow) "暂停" else "播放", actionIntent(ACTION_TOGGLE, 2)
            ).build()
        )
        builder.addAction(
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_next),
                "下一首", actionIntent(ACTION_NEXT, 3)
            ).build()
        )
        builder.addAction(
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_delete),
                "关闭", actionIntent(ACTION_CLOSE, 4)
            ).build()
        )

        // 媒体风格样式（通知栏里显示成媒体卡片）
        @Suppress("DEPRECATION")
        builder.setStyle(Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2))

        return builder.build()
    }

    /** 歌曲状态变化时刷新通知 */
    /** 关闭通知并停止播放（通知栏「关闭」按钮） */
    fun stop() {
        runCatching { killAllPlayers() }
        currentSong = null
        runCatching { stopForeground(true) }
        runCatching {
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        }
    }

    fun refreshNotification() {
        // 只在「当前确实有条目在显示」时更新，避免 App 在前台又冒出通知
        if (appVisible && !hasShownNotification) return
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification("正在播放"))
            hasShownNotification = true
        }
    }

    /**
     * App 进入前台：隐藏通知控制器。
     *
     * 注意：Service 是前台服务（调用过 startForeground），
     * 前台服务的通知**不能用 NotificationManager.cancel 取消**，
     * 必须 stopForeground(true) 才会真正移除。
     */
    fun hideControlNotification() {
        appVisible = true
        hasShownNotification = false
        runCatching {
            // true = 同时移除通知
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.cancel(NOTIF_ID)
        }
    }

    /**
     * App 退到后台：显示通知控制器。
     * 重新进入前台服务状态，让通知常驻且不被系统回收。
     */
    fun showControlNotification() {
        appVisible = false
        // 无论有没有在播，都显示控制器：
        // 用户可能刚打开 App 就按 Home 出去了，这时也希望能从通知栏继续操作。
        // 没在播时标题显示「未在播放」，按钮点击会被 toggle()/onNext 自行忽略。
        runCatching {
            val n = buildNotification("已暂停")
            startForeground(NOTIF_ID, n)
            hasShownNotification = true
        }
    }

    private fun notifyState(text: String) {
        // App 在前台且有控制器显示时才更新，否则一律不显示
        if (appVisible && !hasShownNotification) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
            hasShownNotification = true
        } catch (_: Exception) {
        }
    }

    /** 预取到应用私有缓存。每个播放代际用独立目录，避免互相覆盖。 */
    /**
     * 歌曲缓存（按「歌名+歌手」持久保存）。
     *
     * 之前每播一首都会把整个缓存目录清空，等于没有缓存，每次重进都要重新下载。
     * 现在改为：
     *  - 每首歌一个文件，命中就直接播，不再下载
     *  - 每次播放都更新「最后访问时间」
     *  - 超过 CACHE_KEEP_DAYS 天没播放过的自动删除
     */
    private fun prepareCacheFile(stream: MusicSource.Stream, title: String): java.io.File {
        val base = java.io.File(cacheDir, "songcache")
        if (!base.exists()) base.mkdirs()

        val url = stream.url
        val isLocal = url.startsWith("content://") || url.startsWith("file://")
        val ext = if (isLocal) url.substringAfterLast('.', "mp3").take(4) else "m4a"
        val key = cacheKey(title, stream)
        val cached = java.io.File(base, "$key.$ext")

        // 命中缓存：更新访问时间直接返回
        if (cached.exists() && cached.length() > 64 * 1024) {
            cached.setLastModified(System.currentTimeMillis())
            android.util.Log.i("MelodyFind", "cache HIT: $title (${cached.length()}B)")
            return cached
        }

        val tmp = java.io.File(base, "$key.tmp")
        runCatching { tmp.delete() }

        if (isLocal) {
            val src = android.net.Uri.parse(url)
            contentResolver.openInputStream(src).use { ins ->
                if (ins == null) throw java.io.IOException("无法读取本地文件")
                tmp.outputStream().use { os -> ins.copyTo(os) }
            }
            if (tmp.length() < 1024) throw java.io.IOException("本地文件为空")
        } else {
            MusicSource.downloadTo(stream, tmp)
        }

        if (tmp.length() < 64 * 1024) {
            runCatching { tmp.delete() }
            throw java.io.IOException("下载内容过小")
        }
        runCatching { if (cached.exists()) cached.delete() }
        if (!tmp.renameTo(cached)) {
            // rename 失败就复制
            tmp.copyTo(cached, overwrite = true)
            runCatching { tmp.delete() }
        }
        cached.setLastModified(System.currentTimeMillis())
        android.util.Log.i("MelodyFind", "cache MISS -> saved: $title (${cached.length()}B)")

        // 顺手清理过期缓存（不阻塞播放）
        runCatching { cleanOldCache(base) }
        return cached
    }

    /** 缓存文件名：标题 + URL 短哈希，避免同名歌曲互相覆盖 */
    private fun cacheKey(title: String, stream: MusicSource.Stream): String {
        val safe = title.replace(Regex("[^\\p{L}\\p{N}]"), "_").take(30).ifBlank { "track" }
        val h = (stream.url.hashCode() and 0x7fffffff).toString(36)
        return "${safe}_$h"
    }

    /** 删除超过 7 天没播放过的缓存 */
    private fun cleanOldCache(base: java.io.File) {
        val deadline = System.currentTimeMillis() - CACHE_KEEP_DAYS * 24L * 3600 * 1000
        var removed = 0
        var freed = 0L
        base.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp") || f.lastModified() < deadline) {
                freed += f.length()
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            }
        }
        if (removed > 0) {
            android.util.Log.i(
                "MelodyFind",
                "cache cleaned: $removed files, ${freed / 1024 / 1024}MB freed"
            )
        }
    }

    /** 当前歌曲（供 UI 展示/播放页使用） */
    @Volatile
    var currentSong: SongCatalog.Song? = null
    /** 已发起播放请求、但可能还没真正 start 的歌 */
    @Volatile var expectedSong: SongCatalog.Song? = null
    /** 当前播放位置（毫秒） */    fun currentPosition(): Long = position()

    // 正在播放/即将播放的实例。全局只允许一个出声。
    private var current: Any? = null
    // 所有被创建过的 MediaPlayer（含尚未接管的），集中登记，切歌时全部销毁
    private val livePlayers = java.util.Collections.synchronizedList(ArrayList<MediaPlayer>())
    private val lock = Any()

    /** 销毁所有 MediaPlayer，返回本次是否销毁过东西 */
    private fun killAllPlayers() {
        synchronized(lock) {
            for (p in livePlayers) {
                try { p.setOnPreparedListener(null) } catch (_: Exception) {}
                try { p.setOnCompletionListener(null) } catch (_: Exception) {}
                try { p.setOnErrorListener(null) } catch (_: Exception) {}
                try { if (p.isPlaying) p.stop() } catch (_: Exception) {}
                try { p.reset() } catch (_: Exception) {}
                try { p.release() } catch (_: Exception) {}
            }
            livePlayers.clear()
            mp = null
        }
    }

    // 播放请求序号：每点一次 +1，只有序号等于最新值的请求才允许真正播放。
    // 这样即使两次点击的「音源解析」完成顺序颠倒（网络快慢不同），
    // 后完成的旧请求也不会覆盖新请求，避免叠音。
    private val playSeq = java.util.concurrent.atomic.AtomicLong(0)

    fun play(
        stream: MusicSource.Stream,
        song: SongCatalog.Song,
        title: String,
        artist: String,
        startAtMs: Long = 0L,
    ) {
        val mySeq = playSeq.incrementAndGet()

        // 先把上一首（以及任何还在后台准备的）全部销毁，确保同时只有一个能出声
        killAllPlayers()
        currentSong = song

        // 这一代播放的唯一令牌：异步回调用它判断自己是否已被后来的点击取代
        val token = Any()
        current = token

        // 还没开始就在准备这份音源之前，就记录「期望播放的歌」，
        // 供 UI 判断高亮，避免同名歌同时亮起。
        expectedSong = song

        Thread {
            val p = MediaPlayer()
            synchronized(lock) {
                if (current !== token) { runCatching { p.release() }; return@Thread }
                livePlayers.add(p)
            }
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            try {
                p.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
                val cacheFile = prepareCacheFile(stream, title)
                if (mySeq != playSeq.get() || current !== token) {
                    runCatching { p.release() }
                    synchronized(lock) { livePlayers.remove(p) }
                    return@Thread
                }
                mp = p
                p.setDataSource(cacheFile.absolutePath)
                p.setOnPreparedListener { mp0 ->
                    synchronized(lock) {
                        if (mySeq != playSeq.get() || current !== token) {
                            runCatching { mp0.reset(); mp0.release() }
                            livePlayers.remove(mp0)
                            return@setOnPreparedListener
                        }
                        // 二次保险：准备期间若又冒出新实例，只保留自己
                        val others = livePlayers.filter { it !== mp0 }
                        if (others.isNotEmpty()) {
                            for (o in others) {
                                try { if (o.isPlaying) o.stop() } catch (_: Exception) {}
                                try { o.reset() } catch (_: Exception) {}
                                try { o.release() } catch (_: Exception) {}
                                livePlayers.remove(o)
                            }
                            mp = mp0
                        }
                    }
                    // 最后一道闸：此刻若已有更新的请求，绝不出声
                    if (mySeq != playSeq.get()) {
                        runCatching { mp0.reset(); mp0.release() }
                        synchronized(lock) { livePlayers.remove(mp0) }
                        return@setOnPreparedListener
                    }
                    // 续播：在 start 之前 seek，这样不会出现「先播 0 秒再跳回」的闪烁
                    if (startAtMs > 0L) {
                        try {
                            mp0.seekTo(startAtMs.toInt())
                        } catch (_: Exception) {
                        }
                    }
                    try {
                        mp0.start()
                    } catch (_: Exception) {
                        return@setOnPreparedListener
                    }
                    notifyState("正在播放：$title - $artist")
                    onState?.invoke(true, 0L, mp0.duration.toLong())
                }
                p.setOnCompletionListener {
                    if (current !== token) return@setOnCompletionListener
                    notifyState("播放结束")
                    onState?.invoke(false, p.duration.toLong(), p.duration.toLong())
                    onCompleted?.invoke()
                }
                p.setOnErrorListener { _, what, extra ->
                    android.util.Log.e("MelodyFind", "MediaPlayer error $what/$extra")
                    if (current === token) onError?.invoke("播放出错($what/$extra)")
                    true
                }
                p.prepareAsync()
            } catch (e: Exception) {
                try { p.release() } catch (_: Exception) {}
                synchronized(lock) { livePlayers.remove(p) }
                android.util.Log.e("MelodyFind", "play failed", e)
                if (current === token) onError?.invoke((e.message ?: e.javaClass.simpleName))
            }
        }.start()
    }

    fun isPlaying(): Boolean = try { mp?.isPlaying == true } catch (_: Exception) { false }

    // ---- 精确位置 ----
    // MediaPlayer.currentPosition 返回的是「已解码到的位置」，
    // 它比实际从扬声器听到的声音要超前一个音频缓冲的时长（通常 200~400ms）。
    // 歌词如果直接用这个值，就会「跑到下一句」而声音还在上一句。
    // 这里减去一个固定的输出延迟做补偿。
    @Volatile private var posBaseMs = 0L
    @Volatile private var posBaseAt = 0L
    @Volatile private var seekBaseMs = -1L
    @Volatile private var seekBaseAt = 0L

    /**
     * 音频输出延迟补偿（毫秒）。
     * MediaPlayer.currentPosition 反映的是「已解码位置」，
     * 实际出声要晚 100~250ms。取中间值 150ms 比较稳。
     * 过大会让歌词整体偏晚。
     */
    @Volatile var outputLatencyMs = 150L

    fun position(): Long {
        val p = mp ?: return 0L
        return try {
            val raw = p.currentPosition.toLong()
            val now = android.os.SystemClock.elapsedRealtime()
            val playing = p.isPlaying

            if (!playing) {
                posBaseMs = raw
                posBaseAt = now
                seekBaseMs = -1L
                return (raw - outputLatencyMs).coerceAtLeast(0L)
            }

            var basePos = posBaseMs
            var baseAt = posBaseAt
            if (seekBaseMs >= 0L) {
                basePos = seekBaseMs
                baseAt = seekBaseAt
                if (now - seekBaseAt > 1500) seekBaseMs = -1L
            }

            val est = basePos + (now - baseAt)
            val clamped = est.coerceIn(raw, raw + 300)

            if (now - baseAt > 1000) {
                posBaseMs = raw
                posBaseAt = now
            }
            // 减去音频输出延迟，让时间轴与「听到的声音」对齐
            (clamped - outputLatencyMs).coerceAtLeast(0L)
        } catch (_: Exception) {
            0L
        }
    }

    /** 调试用：MP 的原始位置 */
    fun rawPosition(): Long = try { mp?.currentPosition?.toLong() ?: 0L } catch (_: Exception) { 0L }

    fun duration(): Long = try { mp?.duration?.toLong() ?: 0L } catch (_: Exception) { 0L }

    /** 由 MainActivity 注入：没有 MediaPlayer 时用于重新加载并播放 */
    var onRestartPlayback: (() -> Unit)? = null

    fun toggle(): Boolean {
        val p = mp
        if (p == null) {
            // 没有 MediaPlayer（进程重建/尚未准备好）：
            //   1) Activity 还活着 → 直接回调它，走和 App 内播放按钮一样的逻辑
            //   2) Activity 没了 → 拉起 App 并请求播放
            val cb = onRestartPlayback
            if (cb != null) {
                cb.invoke()
                return true
            }
            runCatching {
                val i = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_PLAY_FROM_NOTIFICATION, true)
                }
                startActivity(i)
            }
            return true
        }
        val result = try {
            if (p.isPlaying) {
                p.pause()
                onState?.invoke(false, position(), duration())
                false
            } else {
                p.start()
                onState?.invoke(true, position(), duration())
                true
            }
        } catch (_: Exception) {
            false
        }
        // 关键：状态变了必须立刻更新通知栏图标，
        // 否则点了暂停还显示暂停图标，看起来像按钮反了。
        refreshNotification()
        return result
    }

    /** 完全停止并释放（切歌前/退出时用）。 */
    fun stopAll() {
        current = null
        killAllPlayers()
        val p = mp
        mp = null
        if (p != null) {
            try { p.setOnCompletionListener(null) } catch (_: Exception) {}
            try { p.reset(); p.release() } catch (_: Exception) {}
        }
    }

    fun seekTo(ms: Long) {
        try {
            mp?.seekTo(ms.toInt())
            // 立即把基准设成目标值，避免 seek 后仍用旧位置外推
            seekBaseMs = ms
            seekBaseAt = android.os.SystemClock.elapsedRealtime()
            posBaseMs = ms
            posBaseAt = seekBaseAt
        } catch (_: Exception) {}
    }

    private fun stopInternal() {
        stopAll()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        killAllPlayers()
        stopInternal()
        instance = null
        super.onDestroy()
    }
}
