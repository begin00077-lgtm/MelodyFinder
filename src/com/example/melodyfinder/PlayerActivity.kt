package com.example.melodyfinder

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * 全屏播放页：歌曲信息 + 可滑动的滚动歌词（按进度高亮）。
 */
class PlayerActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private lateinit var pTitle: TextView
    private lateinit var pArtist: TextView
    private lateinit var pSource: TextView
    private lateinit var pSeek: SeekBar
    private lateinit var pPos: TextView
    private lateinit var pDur: TextView
    private lateinit var pPlay: android.widget.ImageView
    private lateinit var pDownload: android.widget.ImageView
    private lateinit var lrcScroll: ScrollView
    private lateinit var lrcBox: LinearLayout
    private lateinit var lrcEmpty: TextView

    private var lines: List<Pair<Long, String>> = ArrayList()
    private val rowViews = ArrayList<TextView>()
    private var loadedFor = ""
    private var activeIdx = -1
    /** 歌词时间偏移（毫秒）。正值=歌词延后，负值=歌词提前。
     *  酷狗歌词对应录音室原版，B 站音源常是现场/不同编曲，前奏长度不同会错位。 */
    private var lyricOffsetMs = 0L
    /** 这份歌词对应原曲的时长，用于自动校准偏移 */
    private var lrcDurationMs = 0L
    /** 自动校准算出来的偏移（用户手动微调会叠加在这个基础上） */
    private var autoOffsetMs = 0L
    private var autoOffsetDone = false
    private var dragging = false

    @Volatile private var destroyed = false

    private val ticker = object : Runnable {
        override fun run() {
            if (destroyed) return
            safeTick()
            // 播放时用 100ms 刷新，歌词换行才能及时；
            // 暂停时降到 500ms，省电。
            val interval = if (service?.isPlaying() == true) 100L else 500L
            if (!destroyed) main.postDelayed(this, interval)
        }
    }

    private val service: PlaybackService?
        get() = MainActivity.sharedService ?: PlaybackService.instance

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        pTitle = findViewById(R.id.pTitle)
        pArtist = findViewById(R.id.pArtist)
        pSource = findViewById(R.id.pSource)
        pSeek = findViewById(R.id.pSeek)
        bindLyricOffset()
        pPos = findViewById(R.id.pPos)
        pDur = findViewById(R.id.pDur)
        pPlay = findViewById(R.id.pPlay)
        lrcScroll = findViewById(R.id.lrcScroll)
        lrcBox = findViewById(R.id.lrcBox)
        lrcEmpty = findViewById(R.id.lrcEmpty)

        findViewById<View>(R.id.btnClosePlayer).setOnClickListener { finish() }
        pPlay.setOnClickListener { service?.toggle() }
        findViewById<View>(R.id.pPrev).setOnClickListener { MainActivity.sharedPrev?.invoke() }
        findViewById<View>(R.id.pNext).setOnClickListener { MainActivity.sharedNext?.invoke() }
        findViewById<View>(R.id.pDownload).setOnClickListener {
            MainActivity.sharedDownloadCurrent?.invoke()
            finish()
        }

        pSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) pPos.text = MusicSource.fmtTime(progress.toLong())
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { dragging = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                dragging = false
                service?.seekTo((sb?.progress ?: 0).toLong())
            }
        })

        main.post(ticker)
    }

    private fun safeTick() {
        try {
            val s = service ?: return
            val song = s.currentSong
            if (song != null) {
                pTitle.text = song.title
                pArtist.text = song.artist + if (song.album.isNotBlank()) " · ${song.album}" else ""
                pSource.text = SectionNames.nameOf(song.chart)
                val songKey = song.title + "|" + song.artist
                if (loadedFor != songKey) {
                    loadedFor = songKey
                    loadLyrics(song)
                }
            }
            val pos = s.position()
            val dur = s.duration()
            if (dur > 0) {
                pSeek.max = dur.toInt()
                if (!dragging) pSeek.progress = pos.toInt()
                pDur.text = MusicSource.fmtTime(dur)
            }
            if (!dragging) pPos.text = MusicSource.fmtTime(pos)
            pPlay.setImageResource(if (s.isPlaying()) R.drawable.ic_pause else R.drawable.ic_play)

            // 时长一拿到就做一次自动校准（歌词加载时 MP 可能还没 prepared）
            if (!autoOffsetDone && dur > 0 && lrcDurationMs > 0) {
                autoOffsetDone = true
                computeAutoOffset()
            }

            // 诊断：对比外推位置与 MP 原始位置
            if (System.currentTimeMillis() % 3000 < 120) {
                android.util.Log.i(
                    "MelodyLrc",
                    "pos: extrapolated=$pos raw=${s.rawPosition()} " +
                            "offset=$lyricOffsetMs auto=$autoOffsetMs " +
                            "activeLine=${activeIdx}"
                )
            }
            highlightLine(pos - lyricOffsetMs - autoOffsetMs)
        } catch (_: Exception) {
        }
    }

    private fun loadLyrics(song: SongCatalog.Song) {
        autoOffsetDone = false
        autoOffsetMs = 0L
        lrcDurationMs = 0L
        // 恢复这首歌上次手动调好的偏移
        lyricOffsetMs = getSharedPreferences("melodyfinder_lrc", MODE_PRIVATE)
            .getLong("off_" + song.title + "|" + song.artist, 0L)
        lines = ArrayList()
        activeIdx = -1
        rowViews.clear()
        lrcBox.removeAllViews()
        lrcEmpty.visibility = android.view.View.VISIBLE
        lrcEmpty.text = "歌词加载中…"
        if (io.isShutdown) return

        // 时长是歌词匹配的关键：拿不到时长就无法按版本过滤，
        // 会选中 UGC 上传的残缺歌词（可能只有 7~9 行）。
        // MediaPlayer 刚创建时 duration=0，这里轮询等它准备好。
        runCatching {
            io.execute {
                if (destroyed) return@execute

                fun pickDuration(): Long {
                    val fromService = service?.duration() ?: 0L
                    if (fromService > 0) return fromService
                    if (song.durationMs > 0) return song.durationMs
                    // 再等最多 5 秒，让 MediaPlayer prepared
                    repeat(25) {
                        if (destroyed) return 0L
                        Thread.sleep(200)
                        val d = service?.duration() ?: 0L
                        if (d > 0) return d
                    }
                    return 0L
                }

                val dur = pickDuration()
                android.util.Log.i("MelodyLrc", "loadLyrics: ${song.title} dur=$dur")

                var res: LyricsRepo.Result? = null
                runCatching { res = LyricsRepo.find(song.title, song.artist, dur) }
                val r = res
                main.post {
                    if (destroyed || loadedFor != (song.title + "|" + song.artist)) return@post
                    if (r == null || r.lines.isEmpty()) {
                        lrcEmpty.visibility = android.view.View.VISIBLE
                        lrcEmpty.text = "暂未找到匹配歌词"
                        return@post
                    }
                    lrcDurationMs = r.durationMs
                    computeAutoOffset()
                    buildLyricRows(r.lines)
                }
            }
        }
    }

    /** 把每句歌词做成一行，整块可上下滑动查看。 */
    private fun buildLyricRows(list: List<Pair<Long, String>>) {
        lines = list
        activeIdx = -1
        rowViews.clear()
        lrcBox.removeAllViews()

        if (list.isEmpty()) {
            lrcEmpty.visibility = android.view.View.VISIBLE
            lrcEmpty.text = "暂未找到匹配歌词"
            return
        }
        lrcEmpty.visibility = android.view.View.GONE

        val dpi = resources.displayMetrics.density
        val pad = (16 * dpi).toInt()
        for ((_, text) in list) {
            val tv = TextView(this)
            tv.text = text
            tv.textSize = 15f
            tv.setTextColor(0xFF6B717C.toInt())
            tv.gravity = Gravity.CENTER
            tv.setPadding(pad, pad, pad, pad)
            // 每行都重建，确保 requestLayout 会重新走一遍完整测量
            lrcBox.addView(tv)
            rowViews.add(tv)
        }

        // 关键：切歌后必须彻底重置滚动，并且等「重建 + 重新测量」完成再定位。
        // 之前只 scrollTo(0,0)，ScrollView 仍记着上一首的滚动量，
        // 加上 lrcBox 高度还是旧值，就会表现为歌词只显示一部分。
        lrcBox.requestLayout()
        lrcScroll.scrollTo(0, 0)
        lrcScroll.post { lrcScroll.scrollTo(0, 0) }
        lrcScroll.postOnAnimation {
            lrcScroll.scrollTo(0, 0)
            // 立刻按当前播放位置定位一次，避免要等下一个 tick 才对齐
            highlightLine(service?.position() ?: 0L)
        }
    }

    private fun highlightLine(pos: Long) {
        if (lines.isEmpty() || rowViews.isEmpty()) return
        var idx = -1
        for (i in lines.indices) {
            if (lines[i].first <= pos) idx = i else break
        }
        if (idx == activeIdx) return
        activeIdx = idx

        // 关键：每次都把所有行重置成普通样式，再只点亮当前行。
        // 之前只恢复 activeIdx 那一行，一旦 rowViews 因行高变化重排、
        // 或 activeIdx 与真实高亮行对不上，就会留下上一行仍是绿色 ——
        // 表现为「两行同时高亮」。
        for (i in rowViews.indices) {
            if (i == idx) continue
            val v = rowViews[i]
            if (v.currentTextColor == 0xFFC8F03C.toInt()) {
                v.setTextColor(0xFF6B717C.toInt())
                v.textSize = 15f
                v.setTypeface(null, android.graphics.Typeface.NORMAL)
            }
        }

        val tv = rowViews.getOrNull(idx) ?: return
        tv.setTextColor(0xFFC8F03C.toInt())
        tv.textSize = 18f
        tv.setTypeface(null, android.graphics.Typeface.BOLD)

        // 让当前行居中。刚改过字号，postOnAnimation 等布局完成后再量。
        lrcScroll.postOnAnimation {
            val h = lrcScroll.height
            if (h <= 0) return@postOnAnimation
            val y = tv.top + tv.height / 2 - h / 2
            val maxY = (lrcBox.height - h).coerceAtLeast(0)
            lrcScroll.scrollTo(0, y.coerceIn(0, maxY))
        }
    }

    /**
     * 自动校准歌词偏移。
     *
     * 原理：歌词是针对「原曲时长」制作的，实际播放的音源（B 站现场版 / 不同编曲）
     * 往往更长或更短。用两者时长的差值估计整体偏移：
     *
     *   - 音源比原曲长 → 多出来的时间在前面（前奏/多一段），歌词应整体延后
     *   - 音源比原曲短 → 歌词应整体提前
     *
     * 差值较小时（<1.5s）不做补偿，避免本来同步的版本被推歪。
     */
    private fun computeAutoOffset() {
        val audio = service?.duration() ?: 0L
        val lrc = lrcDurationMs
        android.util.Log.i(
            "MelodyLrc",
            "computeAutoOffset: audio=$audio lrc=$lrc lines=${lines.size}"
        )
        if (audio <= 0 || lrc <= 0 || lines.isEmpty()) {
            autoOffsetMs = 0L
            return
        }

        // 歌词最后一行的时间：用它判断歌词覆盖到歌曲的第几秒
        val lastLineMs = lines.last().first
        val diff = audio - lrc

        autoOffsetMs = if (Math.abs(diff) < 1500) {
            0L
        } else {
            // 全部差值作为偏移：歌词时间轴整体等比平移
            diff
        }

        android.util.Log.i(
            "MelodyLrc",
            "  lastLine=${lastLineMs}ms diff=$diff -> autoOffset=$autoOffsetMs"
        )
        forceRehighlight()
    }

    /**
     * 偏移改变后强制重算高亮。
     * 注意不能直接把 activeIdx 置 -1 —— 那样 highlightLine 里的「恢复旧行」
     * 逻辑会失效，旧行永久停在绿色，连点几次就累积出多行同时高亮。
     * 这里用一个不可能是真实索引的值，让 highlightLine 继续执行。
     */
    private fun forceRehighlight() {
        val cur = activeIdx
        activeIdx = -2
        highlightLine(service?.position() ?: 0L)
        if (activeIdx == -2) activeIdx = cur
    }

    /** 歌词偏移微调：长按 +/- 按钮各调 500ms，单击 100ms */
    private fun bindLyricOffset() {
        val btnPrev = findViewById<View>(R.id.lyricOffsetMinus)
        val btnNext = findViewById<View>(R.id.lyricOffsetPlus)
        val label = findViewById<TextView>(R.id.lyricOffsetLabel)

        fun save() {
            val song = service?.currentSong ?: return
            getSharedPreferences("melodyfinder_lrc", MODE_PRIVATE).edit()
                .putLong("off_" + song.title + "|" + song.artist, lyricOffsetMs)
                .apply()
        }

        fun refresh() {
            val manual = when {
                lyricOffsetMs == 0L -> ""
                lyricOffsetMs > 0 -> "延后 ${String.format("%.1f", lyricOffsetMs / 1000.0)}s"
                else -> "提前 ${String.format("%.1f", -lyricOffsetMs / 1000.0)}s"
            }
            val auto = if (autoOffsetMs != 0L)
                "自动${if (autoOffsetMs > 0) "延后" else "提前"}${String.format("%.1f", Math.abs(autoOffsetMs) / 1000.0)}s"
            else ""
            label.text = listOf(manual, auto).filter { it.isNotBlank() }
                .joinToString(" + ").ifBlank { "歌词同步" }
        }
        refresh()

        // - = 歌词延后（歌词比声音慢时用）
        btnPrev.setOnClickListener {
            lyricOffsetMs += 100
            refresh()
            save()
            forceRehighlight()
        }
        btnPrev.setOnLongClickListener {
            lyricOffsetMs += 500
            refresh()
            save()
            forceRehighlight()
            true
        }
        // + = 歌词提前（歌词比声音快时用）
        btnNext.setOnClickListener {
            lyricOffsetMs -= 100
            refresh()
            save()
            forceRehighlight()
        }
        btnNext.setOnLongClickListener {
            lyricOffsetMs -= 500
            refresh()
            save()
            forceRehighlight()
            true
        }
    }

    override fun onResume() {
        super.onResume()
        // 只有播放器（歌词）页面保持屏幕常亮，其他页面沿用系统息屏时间
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onPause() {
        super.onPause()
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacks(ticker)
        io.shutdownNow()
        super.onDestroy()
    }
}

/** 榜单 id -> 中文名 */
object SectionNames {
    fun nameOf(chartId: String): String =
        SongCatalog.SECTIONS.firstOrNull { it.id == chartId }?.name ?: ""
}
