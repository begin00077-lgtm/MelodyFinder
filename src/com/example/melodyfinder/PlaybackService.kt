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
        // 必须在 5 秒内调用，否则 ANR
        startForeground(NOTIF_ID, buildNotification("准备播放"))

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
        val song = currentSong
        val isPlayingNow = try { mp?.isPlaying() == true } catch (_: Exception) { false }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        builder.setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(song?.title ?: "MelodyFinder")
            .setContentText(song?.let { it.artist } ?: text)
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
        if (appVisible) return
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification("正在播放"))
        }
    }

    /** App 进入前台：隐藏通知控制器 */
    fun hideControlNotification() {
        appVisible = true
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.cancel(NOTIF_ID)
        }
    }

    /** App 退到后台：显示通知控制器 */
    fun showControlNotification() {
        appVisible = false
        if (currentSong == null && mp == null) return
        refreshNotification()
    }

    private fun notifyState(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    /** 预取到应用私有缓存。每个播放代际用独立目录，避免互相覆盖。 */
    private fun prepareCacheFile(stream: MusicSource.Stream, title: String): java.io.File {
        val base = java.io.File(cacheDir, "stream")
        if (!base.exists()) base.mkdirs()
        base.listFiles()?.forEach { old -> runCatching { old.deleteRecursively() } }
        val dir = java.io.File(base, System.nanoTime().toString())
        dir.mkdirs()
        val safeName = title.replace(Regex("[^\\p{L}\\p{N}]"), "_").take(40).ifBlank { "track" }
        val url = stream.url
        // 本地音乐：content:// 或 file:// 不能用 OkHttp，走 ContentResolver / 文件复制
        if (url.startsWith("content://") || url.startsWith("file://")) {
            val ext = url.substringAfterLast('.', "mp3").take(4)
            val f = java.io.File(dir, "$safeName.$ext")
            val src = android.net.Uri.parse(url)
            contentResolver.openInputStream(src).use { ins ->
                if (ins == null) throw java.io.IOException("无法读取本地文件")
                f.outputStream().use { os -> ins.copyTo(os) }
            }
            android.util.Log.i("MelodyFind", "local ${f.length()} bytes -> ${f.name}")
            if (f.length() < 1024) throw java.io.IOException("本地文件为空")
            return f
        }
        val f = java.io.File(dir, "$safeName.m4a")
        MusicSource.downloadTo(stream, f)
        android.util.Log.i("MelodyFind", "cached ${f.length()} bytes -> ${f.absolutePath}")
        return f
    }

    /** 当前歌曲（供 UI 展示/播放页使用） */
    @Volatile
    var currentSong: SongCatalog.Song? = null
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

    fun play(stream: MusicSource.Stream, song: SongCatalog.Song, title: String, artist: String) {
        // 先把上一首（以及任何还在后台准备的）全部销毁，确保同时只有一个能出声
        killAllPlayers()
        currentSong = song

        // 这一代播放的唯一令牌：异步回调用它判断自己是否已被后来的点击取代
        val token = Any()
        current = token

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
                if (current !== token) {
                    runCatching { p.release() }
                    synchronized(lock) { livePlayers.remove(p) }
                    return@Thread
                }
                mp = p
                p.setDataSource(cacheFile.absolutePath)
                p.setOnPreparedListener { mp0 ->
                    synchronized(lock) {
                        if (current !== token) {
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

    fun position(): Long = try { mp?.currentPosition?.toLong() ?: 0L } catch (_: Exception) { 0L }

    fun duration(): Long = try { mp?.duration?.toLong() ?: 0L } catch (_: Exception) { 0L }

    fun toggle(): Boolean {
        val p = mp ?: return false
        return try {
            if (p.isPlaying) { p.pause(); onState?.invoke(false, position(), duration()); false }
            else { p.start(); onState?.invoke(true, position(), duration()); true }
        } catch (_: Exception) {
            false
        }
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
        try { mp?.seekTo(ms.toInt()) } catch (_: Exception) {}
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
