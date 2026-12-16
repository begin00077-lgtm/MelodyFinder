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
    private var dragging = false

    @Volatile private var destroyed = false

    private val ticker = object : Runnable {
        override fun run() {
            if (destroyed) return
            safeTick()
            if (!destroyed) main.postDelayed(this, 300)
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
                if (loadedFor != song.title) {
                    loadedFor = song.title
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
            highlightLine(pos)
        } catch (_: Exception) {
        }
    }

    private fun loadLyrics(song: SongCatalog.Song) {
        lines = ArrayList()
        activeIdx = -1
        rowViews.clear()
        lrcBox.removeAllViews()
        lrcEmpty.visibility = android.view.View.VISIBLE
        lrcEmpty.text = "歌词加载中…"
        if (io.isShutdown) return

        val dur = service?.duration() ?: song.durationMs
        runCatching {
            io.execute {
                if (destroyed) return@execute
                var res: LyricsRepo.Result? = null
                runCatching { res = LyricsRepo.find(song.title, song.artist, dur) }
                val r = res
                main.post {
                    if (destroyed || loadedFor != song.title) return@post
                    if (r == null || r.lines.isEmpty()) {
                        lrcEmpty.visibility = android.view.View.VISIBLE
                        lrcEmpty.text = "暂未找到匹配歌词"
                        return@post
                    }
                    buildLyricRows(r.lines)
                }
            }
        }
    }

    /** 把每句歌词做成一行，整块可上下滑动查看。 */
    private fun buildLyricRows(list: List<Pair<Long, String>>) {
        lines = list
        rowViews.clear()
        lrcBox.removeAllViews()
        lrcEmpty.visibility = android.view.View.GONE
        val pad = (16 * resources.displayMetrics.density).toInt()
        for ((_, text) in list) {
            val tv = TextView(this)
            tv.text = text
            tv.textSize = 15f
            tv.setTextColor(0xFF6B717C.toInt())
            tv.gravity = Gravity.CENTER
            tv.setPadding(pad, pad, pad, pad)
            lrcBox.addView(tv)
            rowViews.add(tv)
        }
        // 从头开始
        lrcScroll.post { lrcScroll.scrollTo(0, 0) }
    }

    private fun highlightLine(pos: Long) {
        if (lines.isEmpty() || rowViews.isEmpty()) return
        var idx = -1
        for (i in lines.indices) {
            if (lines[i].first <= pos) idx = i else break
        }
        if (idx == activeIdx) return
        val old = activeIdx
        activeIdx = idx

        if (old in rowViews.indices) {
            rowViews[old].setTextColor(0xFF6B717C.toInt())
            rowViews[old].textSize = 15f
            rowViews[old].setTypeface(null, android.graphics.Typeface.NORMAL)
        }
        if (idx in rowViews.indices) {
            val tv = rowViews[idx]
            tv.setTextColor(0xFFC8F03C.toInt())
            tv.textSize = 18f
            tv.setTypeface(null, android.graphics.Typeface.BOLD)
            // 让当前行居中
            lrcScroll.post {
                val y = tv.top + tv.height / 2 - lrcScroll.height / 2
                lrcScroll.smoothScrollTo(0, y.coerceAtLeast(0))
            }
        }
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
