package com.example.melodyfinder

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 主界面：
 *   底部导航 = 在线歌曲 | 本地音乐 | 设置
 *   在线歌曲：首页（搜索 + 榜单/分类）-> 二级页（歌曲列表，支持多选批量下载）
 *   本地音乐：手机音频列表，播放/单删/批量删/添加
 *   设置：下载目录与音源
 */
class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)

    // 页面
    private lateinit var pageOnlineHome: View
    private lateinit var pageOnlineList: View
    private lateinit var pageLocal: View
    private lateinit var pageSettings: View
    private lateinit var tvPageTitle: TextView
    private lateinit var tvPageSub: TextView
    private lateinit var btnBack: TextView
    private lateinit var btnSelectMode: TextView

    // 在线列表
    private lateinit var listSongs: ListView
    private lateinit var tvListHint: TextView
    private lateinit var progressList: ProgressBar
    private lateinit var barSelection: View
    private lateinit var tvSelCount: TextView
    private val songs = ArrayList<SongCatalog.Song>()
    private lateinit var songAdapter: SongAdapter
    private var currentSection: SongCatalog.Section? = null
    private var onlineMode = OnlineMode.SECTION
    private val selectedOnline = HashSet<String>()

    enum class OnlineMode { SECTION, SEARCH }
    enum class SubState { HOME, LIST }

    /** 在线页当前子状态（切到别的 Tab 再切回来要还原） */
    private var onlineSubState = SubState.HOME
    private var onlineListTitle = "发现好歌"
    private var onlineListSub = ""

    // 本地音乐
    private lateinit var listLocal: ListView
    private lateinit var tvLocalHint: TextView
    private lateinit var barLocalSelection: View
    private lateinit var tvLocalSelCount: TextView
    private lateinit var btnLocalAdd: android.widget.ImageView
    private val localSongs = ArrayList<LocalLibrary.Track>()
    private lateinit var localAdapter: LocalAdapter
    private val selectedLocal = HashSet<String>()
    private var localSelectMode = false

    // 常驻播放条
    private lateinit var miniTitle: TextView
    private lateinit var miniArtist: TextView
    private lateinit var miniPlay: android.widget.ImageView
    private lateinit var miniProgress: SeekBar
    private lateinit var edtSearch: EditText
    private lateinit var btnClearQuery: View
    private lateinit var historyBox: LinearLayout
    private lateinit var btnClearHistory: View
    /** 搜索历史（最新的在前，最多 10 条） */
    private val searchHistory = ArrayList<String>()
    private lateinit var miniProgressDot: View
    private var pendingDotProgress = 0
    private var dotRetryScheduled = false
    private var pendingRestorePos = 0L
    private var pendingSeekPos = 0L
    /** 恢复/续播期间锁住进度条，避免先从 0 跳一下再回到原位 */
    private var progressLocked = false
    private var pendingRestoreTitle: String? = null
    private var pendingRestoreArtist: String? = null
    @Volatile private var barDragging = false

    // 导航
    private lateinit var navOnline: View
    private lateinit var navLocal: View
    private lateinit var navSettings: View
    private lateinit var navOnlineIcon: TextView
    private lateinit var navOnlineText: TextView
    private lateinit var navLocalIcon: TextView
    private lateinit var navLocalText: TextView
    private lateinit var navSettingsIcon: TextView
    private lateinit var navSettingsText: TextView

    private var currentTab = 0

    // 设置
    private lateinit var tvFolder: TextView
    private var downloadTreeUri: Uri? = null

    // 服务与状态
    private var service: PlaybackService? = null
    private var bound = false
    private var currentSong: SongCatalog.Song? = null
    private var currentLocal: LocalLibrary.Track? = null
    private var playing = false

    private val downloadProgress = ConcurrentHashMap<String, Int>()

    companion object {
        const val EXTRA_PLAY_FROM_NOTIFICATION = "play_from_notification"
        private const val REQ_FOLDER = 3001
        private const val REQ_ADD_LOCAL = 3002
        private const val PREFS = "melodyfinder"
        private const val KEY_FOLDER = "download_tree"
        private const val KEY_HQ = "netease_hq"
        @Volatile var sharedService: PlaybackService? = null
        @Volatile var sharedNext: (() -> Unit)? = null
        @Volatile var sharedPrev: (() -> Unit)? = null
        @Volatile var sharedDownloadCurrent: (() -> Unit)? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        AppCtxHolder.ctx = applicationContext

        pageOnlineHome = findViewById(R.id.pageOnlineHome)
        pageOnlineList = findViewById(R.id.pageOnlineList)
        pageLocal = findViewById(R.id.pageLocal)
        pageSettings = findViewById(R.id.pageSettings)
        tvPageTitle = findViewById(R.id.tvPageTitle)
        tvPageSub = findViewById(R.id.tvPageSub)
        btnBack = findViewById(R.id.btnBack)
        btnSelectMode = findViewById(R.id.btnSelectMode)

        listSongs = findViewById(R.id.listSongs)
        tvListHint = findViewById(R.id.tvListHint)
        progressList = findViewById(R.id.progressList)
        barSelection = findViewById(R.id.barSelection)
        tvSelCount = findViewById(R.id.tvSelCount)

        listLocal = findViewById(R.id.listLocal)
        tvLocalHint = findViewById(R.id.tvLocalHint)
        barLocalSelection = findViewById(R.id.barLocalSelection)
        tvLocalSelCount = findViewById(R.id.tvLocalSelCount)
        btnLocalAdd = findViewById(R.id.btnLocalAdd)

        miniTitle = findViewById(R.id.miniTitle)
        miniArtist = findViewById(R.id.miniArtist)
        miniPlay = findViewById(R.id.miniPlay)
        edtSearch = findViewById(R.id.edtSearch)
        historyBox = findViewById(R.id.boxSearchHistory)
        btnClearHistory = findViewById(R.id.btnClearHistory)
        loadSearchHistory()
        btnClearQuery = findViewById(R.id.btnClearQuery)
        btnClearQuery.setOnClickListener {
            edtSearch.setText("")
            btnClearQuery.visibility = View.GONE
            hideSearchHistory()
            edtSearch.requestFocus()
        }
        edtSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                btnClearQuery.visibility =
                    if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                // 输入时实时过滤历史（命中提到第一行并高亮）
                if (searchHistory.isNotEmpty()) {
                    showSearchHistory(s?.toString().orEmpty())
                }
            }
        })
        // 点击搜索框以外的任何地方，收起历史
        findViewById<View>(android.R.id.content).setOnTouchListener { _, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                val loc = IntArray(2)
                edtSearch.getLocationOnScreen(loc)
                val x = e.rawX
                val y = e.rawY
                val inSearch = x >= loc[0] && x <= loc[0] + edtSearch.width &&
                        y >= loc[1] && y <= loc[1] + edtSearch.height
                if (!inSearch) hideSearchHistory()
            }
            false
        }
        edtSearch.setOnClickListener { if (searchHistory.isNotEmpty()) showSearchHistory(edtSearch.text.toString()) }
        edtSearch.setOnFocusChangeListener { _, has ->
            if (has) {
                if (searchHistory.isNotEmpty()) showSearchHistory()
            } else {
                // 延迟隐藏，避免点击历史项时因为先失焦而把列表收起来
                main.postDelayed({ hideSearchHistory() }, 250)
            }
        }
        btnClearHistory.setOnClickListener {
            searchHistory.clear()
            saveSearchHistory()
            hideSearchHistory()
        }
        miniProgress = findViewById(R.id.miniProgress)
        miniProgressDot = findViewById(R.id.miniProgressDot)
        tvFolder = findViewById(R.id.tvFolder)

        navOnline = findViewById(R.id.navOnline)
        navLocal = findViewById(R.id.navLocal)
        navSettings = findViewById(R.id.navSettings)
        navOnlineIcon = findViewById(R.id.navOnlineIcon)
        navOnlineText = findViewById(R.id.navOnlineText)
        navLocalIcon = findViewById(R.id.navLocalIcon)
        navLocalText = findViewById(R.id.navLocalText)
        navSettingsIcon = findViewById(R.id.navSettingsIcon)
        navSettingsText = findViewById(R.id.navSettingsText)

        songAdapter = SongAdapter()
        listSongs.adapter = songAdapter
        localAdapter = LocalAdapter()
        listLocal.adapter = localAdapter

        buildSections()
        bindNav()
        bindSearch()
        bindOnlineSelection()
        bindLocal()
        bindMiniBar()
        bindSettings()
        restoreFolder()

        btnBack.setOnClickListener { goBack() }
        btnSelectMode.setOnClickListener { toggleOnlineSelectMode() }

        DownloadManager.init(applicationContext)
        DownloadManager.onChange = {
            main.post {
                songAdapter.notifyDataSetChanged()
            }
        }

        ensureAudioPermission()

        PlaybackService.start(this)
        bindService(Intent(this, PlaybackService::class.java), conn, BIND_AUTO_CREATE)

        selectTab(0)
        startBarTicker()
        // 全局按键动画
        main.post { runCatching { attachPressAnimation(window.decorView) } }
        restorePersistedState()
        // 启动时：补扫下载目录，并把已有文件登记为「已下载」（在线列表按钮才能置灰）
        downloadTreeUri?.let { tree ->
            DownloadManager.rescanFolder(this, tree)
            io.execute {
                val list = LocalLibrary.scan(this, tree)
                for (item in list) {
                    DownloadManager.markDownloaded(applicationContext, item.title, item.artist, item.durationMs)
                }
                main.post { songAdapter.notifyDataSetChanged() }
            }
        }
    }

    /**
     * 圆点是独立 View，浮在 SeekBar 上层（miniBar 是 FrameLayout 且 clipChildren=false）。
     * 按进度把它水平移到线条对应位置，垂直对齐顶部那条 3dp 线。
     */
    private fun syncProgressDot(progress0to1000: Int) {
        if (!this::miniProgressDot.isInitialized) return
        // 记住最新进度，布局还没测量完时等 onLayout 再补
        pendingDotProgress = progress0to1000
        val w = miniProgress.width
        if (w <= 0) {
            // 控件还没测量，等布局完成后再定位，否则圆点会停在默认位置
            miniProgress.post { syncProgressDot(pendingDotProgress) }
            return
        }
        val dpi = resources.displayMetrics.density
        val dotW = miniProgressDot.width.takeIf { it > 0 } ?: (12 * dpi).toInt()
        val padL = miniProgress.paddingLeft
        val padR = miniProgress.paddingRight
        val p = progress0to1000.coerceIn(0, 1000) / 1000f
        val travel = (w - padL - padR - dotW).coerceAtLeast(0)
        // 水平用 translationX（不能改 x：layout 会把它钳回 0）
        miniProgressDot.translationX = padL + travel * p

        // 垂直：圆心必须落在 SeekBar 顶部那条 3dp 线条上。
        // 圆点被 layout 放在 miniBar 顶部(y=0)，圆心在 dotW/2 处，
        // 目标圆心在 lineH/2，所以向上平移 dotW/2 - lineH/2。
        // 注意：必须用 translationY，赋给 y 的负值会被 FrameLayout 钳回 0。
        val lineH = (3f * dpi)
        miniProgressDot.translationY = -(dotW / 2f - lineH / 2f)
    }

// ================= 导航 =================

    private fun bindNav() {
        navOnline.setOnClickListener { selectTab(0) }
        navLocal.setOnClickListener { selectTab(1) }
        navSettings.setOnClickListener { selectTab(2) }
    }

    private fun selectTab(tab: Int) {
        currentTab = tab
        pageOnlineHome.visibility = View.GONE
        pageOnlineList.visibility = View.GONE
        pageLocal.visibility = View.GONE
        pageSettings.visibility = View.GONE
        btnBack.visibility = View.GONE
        btnSelectMode.visibility = View.GONE

        val on = 0xFFC8F03C.toInt()
        val off = 0xFF6B717C.toInt()
        navOnlineIcon.setTextColor(if (tab == 0) on else off)
        navOnlineText.setTextColor(if (tab == 0) on else off)
        navOnline.setBackgroundColor(if (tab == 0) 0xFF1B1F24.toInt() else 0x00000000)
        navLocalIcon.setTextColor(if (tab == 1) on else off)
        navLocalText.setTextColor(if (tab == 1) on else off)
        navLocal.setBackgroundColor(if (tab == 1) 0xFF1B1F24.toInt() else 0x00000000)
        navSettingsIcon.setTextColor(if (tab == 2) on else off)
        navSettingsText.setTextColor(if (tab == 2) on else off)
        navSettings.setBackgroundColor(if (tab == 2) 0xFF1B1F24.toInt() else 0x00000000)

        when (tab) {
            0 -> {
                setHeaderVisible(true)
                // 恢复上次离开时的在线页状态：主页 或 某个榜单列表
                if (onlineSubState == SubState.LIST) {
                    pageOnlineList.visibility = View.VISIBLE
                    btnBack.visibility = View.VISIBLE
                    btnSelectMode.visibility = View.VISIBLE
                    tvPageTitle.text = onlineListTitle
                    tvPageSub.text = onlineListSub
                    if (songs.isEmpty()) restoreOnlineList()
                } else {
                    pageOnlineHome.visibility = View.VISIBLE
                    tvPageTitle.text = "发现好歌"
                    tvPageSub.text = ""
                }
            }
            1 -> {
                pageLocal.visibility = View.VISIBLE
                setHeaderVisible(false)
                loadLocal()
            }
            2 -> {
                pageSettings.visibility = View.VISIBLE
                setHeaderVisible(false)
            }
        }
    }

private fun setHeaderVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        tvPageTitle.visibility = v
        tvPageSub.visibility = v
    }

    /** 离开再回来时，把在线列表重新载入（数据在内存里就秒开） */
    private fun restoreOnlineList() {
        val sec = currentSection ?: return
        loadSection(sec, force = false)
    }

    private fun goBack() {
        if (currentTab == 0) {
            pageOnlineList.visibility = View.GONE
            pageOnlineHome.visibility = View.VISIBLE
            btnBack.visibility = View.GONE
            btnSelectMode.visibility = View.GONE
            tvPageTitle.text = "发现好歌"
            tvPageSub.text = ""
            onlineSubState = SubState.HOME
            exitOnlineSelectMode()
            // 返回首页时清空搜索框
            edtSearch.setText("")
            btnClearQuery.visibility = View.GONE
            hideSearchHistory()
        }
    }

    // ================= 在线歌曲：首页 =================

    // ================= 按键动画 =================

    /**
     * 给所有可点击控件加按压缩放反馈。
     * 递归遍历 View 树，对 clickable 的 View 加 OnTouchListener：
     * 按下缩小到 0.94，抬起/取消恢复，并保留原有 OnClickListener。
     */
    /** 记录每个控件按下时的屏幕坐标（用于区分「点击」和「滑动」） */
    private val pressOrigin = java.util.WeakHashMap<View, FloatArray>()

    private fun attachPressAnimation(root: View) {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                attachPressAnimation(root.getChildAt(i))
            }
        }
        if (!root.isClickable) return
        if (root.tag == "press_anim") return
        // 已有自定义 OnTouchListener 的控件跳过，避免覆盖
        if (hasTouchListener(root)) return
        root.tag = "press_anim"

        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop

        root.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    // 只记录位置，先不缩放：
                    // 列表滑动时手指也是先 DOWN，若立刻缩放每项都会抖一下。
                    pressOrigin[v] = floatArrayOf(e.rawX, e.rawY)
                }

                android.view.MotionEvent.ACTION_MOVE -> {
                    val o = pressOrigin[v] ?: return@setOnTouchListener false
                    if (Math.abs(e.rawX - o[0]) > slop || Math.abs(e.rawY - o[1]) > slop) {
                        // 判定为滑动：撤销反馈，保证归位
                        pressOrigin.remove(v)
                        v.animate().scaleX(1f).scaleY(1f).setDuration(60).start()
                    }
                }

                android.view.MotionEvent.ACTION_UP -> {
                    val o = pressOrigin.remove(v)
                    if (o != null) {
                        val moved = Math.abs(e.rawX - o[0]) > slop || Math.abs(e.rawY - o[1]) > slop
                        if (!moved) {
                            // 真正的点击 → 给一次短促的按下反馈
                            v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(60)
                                .withEndAction {
                                    v.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                                }.start()
                        }
                    }
                }

                android.view.MotionEvent.ACTION_CANCEL -> {
                    pressOrigin.remove(v)
                    v.animate().scaleX(1f).scaleY(1f).setDuration(60).start()
                }
            }
            // 返回 false：不拦截，滚动和点击都照常
            false
        }
    }



    /** 反射读取 View 是否已设置 OnTouchListener（公开 API 查不到） */
    private fun hasTouchListener(v: View): Boolean = try {
        val f = View::class.java.getDeclaredField("mListenerInfo")
        f.isAccessible = true
        val info = f.get(v) ?: return false
        val g = info.javaClass.getDeclaredField("mOnTouchListener")
        g.isAccessible = true
        g.get(info) != null
    } catch (_: Throwable) {
        false
    }

    // ================= 搜索历史 =================

    private fun historyPrefs() =
        getSharedPreferences("melodyfinder_history", MODE_PRIVATE)

    private fun loadSearchHistory() {
        searchHistory.clear()
        val raw = historyPrefs().getString("list", "") ?: ""
        if (raw.isNotBlank()) {
            searchHistory.addAll(raw.split("\u0001").filter { it.isNotBlank() })
        }
    }

    private fun saveSearchHistory() {
        historyPrefs().edit()
            .putString("list", searchHistory.joinToString("\u0001"))
            .apply()
    }

    /** 记录一次搜索（去重、置顶、最多 10 条） */
    private fun addToHistory(q: String) {
        val t = q.trim()
        if (t.isBlank()) return
        searchHistory.removeAll { it.equals(t, ignoreCase = true) }
        searchHistory.add(0, t)
        while (searchHistory.size > 10) searchHistory.removeAt(searchHistory.size - 1)
        saveSearchHistory()
    }

    /** 显示历史下拉框 */
    /**
     * 显示搜索历史下拉。
     *
     * @param query 当前输入。非空时：
     *   - 只保留「包含该关键词」的历史
     *   - 命中的排到最前面
     *   - 命中的那段文字高亮成主题色
     */
    private fun showSearchHistory(query: String = "") {
        historyBox.removeAllViews()
        if (searchHistory.isEmpty()) {
            hideSearchHistory()
            return
        }

        val q = query.trim()
        // 过滤 + 排序：命中的提到前面
        val matched = ArrayList<String>()
        val others = ArrayList<String>()
        for (h in searchHistory) {
            if (q.isBlank() || h.contains(q, ignoreCase = true)) matched.add(h)
            else others.add(h)
        }
        if (q.isNotBlank() && matched.isEmpty()) {
            hideSearchHistory()
            return
        }
        val shown = if (q.isBlank()) searchHistory.toList() else matched

        val dpi = resources.displayMetrics.density
        val padH = (14 * dpi).toInt()
        val padV = (10 * dpi).toInt()
        val accent = 0xFFC8F03C.toInt()

        for (item in shown) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            row.isClickable = true

            // 放大镜 + 文字
            val icon = TextView(this)
            icon.text = "🔍"
            icon.textSize = 12f
            icon.setPadding(padH, 0, (6 * dpi).toInt(), 0)
            row.addView(icon)

            val tv = TextView(this)
            tv.textSize = 14f
            tv.maxLines = 1
            tv.ellipsize = android.text.TextUtils.TruncateAt.END
            tv.setPadding(0, padV, padH, padV)
            // 高亮：命中部分用主题色，其余普通色
            if (q.isNotBlank()) {
                val sp = android.text.SpannableString(item)
                var idx = item.indexOf(q, ignoreCase = true)
                while (idx >= 0) {
                    sp.setSpan(
                        android.text.style.ForegroundColorSpan(accent),
                        idx, idx + q.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    idx = item.indexOf(q, idx + q.length, ignoreCase = true)
                }
                tv.text = sp
                tv.setTextColor(0xFFE9E9EE.toInt())
            } else {
                tv.text = item
                tv.setTextColor(0xFFE9E9EE.toInt())
            }
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            // 单条删除叉
            val del = android.widget.ImageView(this)
            del.setImageResource(R.drawable.ic_delete)
            del.setColorFilter(0xFF6B717C.toInt())
            del.scaleType = android.widget.ImageView.ScaleType.CENTER
            del.setPadding((10 * dpi).toInt(), (10 * dpi).toInt(), (10 * dpi).toInt(), (10 * dpi).toInt())
            del.isClickable = true
            val dlp = LinearLayout.LayoutParams((40 * dpi).toInt(), (40 * dpi).toInt())
            dlp.rightMargin = (6 * dpi).toInt()
            row.addView(del, dlp)

            // 点整行：只填入，不搜索
            row.setOnClickListener {
                edtSearch.setText(item)
                edtSearch.setSelection(item.length)
                btnClearQuery.visibility = View.VISIBLE
                hideSearchHistory()
                // 光标留在输入框，等用户点「搜索」
                edtSearch.requestFocus()
            }

            // 点叉：删这一条
            del.setOnClickListener {
                searchHistory.remove(item)
                saveSearchHistory()
                if (searchHistory.isEmpty()) hideSearchHistory()
                else showSearchHistory(edtSearch.text.toString())
            }

            historyBox.addView(row)
        }
        historyBox.visibility = View.VISIBLE
        btnClearHistory.visibility = if (q.isBlank()) View.VISIBLE else View.GONE
    }



    private fun hideSearchHistory() {
        historyBox.visibility = View.GONE
        btnClearHistory.visibility = View.GONE
    }

    private fun buildSections() {
        val box = findViewById<LinearLayout>(R.id.boxSections)
        box.removeAllViews()
        val groups = listOf(
            "榜单" to SongCatalog.SECTIONS.take(4),
            "分类" to SongCatalog.SECTIONS.drop(4),
        )
        for ((gname, items) in groups) {
            val g = TextView(this)
            g.text = gname
            g.setTextColor(0xFFFFFFFF.toInt())
            g.textSize = 18f
            g.setTypeface(null, android.graphics.Typeface.BOLD)
            val glp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            glp.setMargins(dp(2), dp(12), 0, dp(6))
            g.layoutParams = glp
            box.addView(g)

            var row: LinearLayout? = null
            for ((i, sec) in items.withIndex()) {
                if (i % 2 == 0) {
                    row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    }
                    box.addView(row)
                }
                row?.addView(makeCard(sec))
            }
        }
        findViewById<TextView>(R.id.tvHomeHint).text =
            "榜单歌名与歌手取自权威榜单，每天自动更新。"
    }

    private fun makeCard(sec: SongCatalog.Section): TextView {
        val t = TextView(this)
        t.text = sec.name
        t.setTextColor(0xFFE9E9EE.toInt())
        t.textSize = 15f
        t.gravity = android.view.Gravity.CENTER
        t.background = getDrawable(R.drawable.bg_chip)
        val lp = LinearLayout.LayoutParams(0, dp(68), 1f)
        lp.setMargins(dp(4), dp(4), dp(4), dp(4))
        t.layoutParams = lp
        t.setOnClickListener { openSection(sec) }
        return t
    }

    private fun bindSearch() {
        val edt = findViewById<EditText>(R.id.edtSearch)
        edt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                doSearch(); true
            } else false
        }
        findViewById<View>(R.id.btnSearch).setOnClickListener { doSearch() }
    }

    private fun doSearch() {
        val edt = findViewById<EditText>(R.id.edtSearch)
        val q = edt.text.toString().trim()
        if (q.isBlank()) { toast("请输入歌名或歌手"); return }
        // 记录搜索历史 + 收起下拉
        addToHistory(q)
        hideSearchHistory()
        // 切到列表页
        pageOnlineHome.visibility = View.GONE
        pageOnlineList.visibility = View.VISIBLE
        btnBack.visibility = View.VISIBLE
        btnSelectMode.visibility = View.VISIBLE
        tvPageTitle.text = "搜索结果"
        tvPageSub.text = q
        onlineMode = OnlineMode.SEARCH
        currentSection = null
        onlineSubState = SubState.LIST
        onlineListTitle = "搜索结果"
        onlineListSub = q
        exitOnlineSelectMode()

        progressList.visibility = View.VISIBLE
        tvListHint.text = "正在搜索并匹配音源…"
        songs.clear(); songAdapter.notifyDataSetChanged()

        io.execute {
            var err = ""
            var list: List<SongCatalog.Song> = emptyList()
            try {
                list = SongCatalog.searchOnline(q)
            } catch (e: Exception) {
                err = e.message ?: "搜索失败"
            }
            main.post {
                progressList.visibility = View.GONE
                if (list.isEmpty()) {
                    tvListHint.text = if (err.isNotBlank()) "搜索失败：$err" else "没有找到结果"
                } else {
                    songs.clear(); songs.addAll(list)
                    songAdapter.notifyDataSetChanged()
                    tvListHint.text = "共 ${list.size} 首 · 点播放 · 点 ↓ 下载 MP3"
                    onlineListSub = ""
                }
            }
        }
    }

    // ================= 在线歌曲：列表 =================

    private fun openSection(sec: SongCatalog.Section) {
        currentSection = sec
        onlineMode = OnlineMode.SECTION
        pageOnlineHome.visibility = View.GONE
        pageOnlineList.visibility = View.VISIBLE
        btnBack.visibility = View.VISIBLE
        btnSelectMode.visibility = View.VISIBLE
        tvPageTitle.text = sec.name
        tvPageSub.text = ""
        onlineSubState = SubState.LIST
        onlineListTitle = sec.name
        onlineListSub = ""
        exitOnlineSelectMode()
        loadSection(sec, force = false)
    }

    private fun loadSection(sec: SongCatalog.Section, force: Boolean) {
        progressList.visibility = View.VISIBLE
        tvListHint.text = "正在加载「${sec.name}」…"
        io.execute {
            var err = ""
            var list: List<SongCatalog.Song> = emptyList()
            try {
                list = SongCatalog.load(sec.id, force)
            } catch (e: Exception) {
                err = e.message ?: "加载失败"
            }
            main.post {
                progressList.visibility = View.GONE
                if (currentSection?.id != sec.id || onlineMode != OnlineMode.SECTION) return@post
                if (list.isEmpty()) {
                    tvListHint.text = if (err.isNotBlank()) "加载失败：$err" else "没有内容"
                } else {
                    songs.clear(); songs.addAll(list)
                    songAdapter.notifyDataSetChanged()
                    tvListHint.text = "共 ${list.size} 首 · 点播放 · 点 ↓ 下载 MP3"
                    tvPageSub.text = ""
                    onlineListSub = ""
                }
            }
        }
    }

    private fun bindOnlineSelection() {
        btnSelectMode.setOnClickListener { toggleOnlineSelectMode() }
        findViewById<View>(R.id.btnSelAll).setOnClickListener {
            if (selectedOnline.size == songs.size) selectedOnline.clear()
            else songs.forEach { selectedOnline.add(it.key()) }
            refreshOnlineSel()
            songAdapter.notifyDataSetChanged()
        }
        findViewById<View>(R.id.btnSelDownload).setOnClickListener {
            if (selectedOnline.isEmpty()) { toast("请先选择歌曲"); return@setOnClickListener }
            val picks = songs.filter { selectedOnline.contains(it.key()) }
            batchDownload(picks)
        }
    }

    private var onlineSelectMode = false

    private fun toggleOnlineSelectMode() {
        if (onlineSelectMode) exitOnlineSelectMode()
        else {
            onlineSelectMode = true
            barSelection.visibility = View.VISIBLE
            btnSelectMode.text = "取消"
            refreshOnlineSel()
            songAdapter.notifyDataSetChanged()
        }
    }

    private fun exitOnlineSelectMode() {
        onlineSelectMode = false
        barSelection.visibility = View.GONE
        btnSelectMode.text = "多选"
        selectedOnline.clear()
        refreshOnlineSel()
        songAdapter.notifyDataSetChanged()
    }

    private fun refreshOnlineSel() {
        tvSelCount.text = "已选 ${selectedOnline.size} 首"
    }

    private fun batchDownload(picks: List<SongCatalog.Song>) {
        if (downloadTreeUri == null) {
            toast("请先在设置里选择下载文件夹")
            selectTab(2)
            return
        }
        toast("开始批量下载 ${picks.size} 首")
        picks.forEachIndexed { idx, s ->
            main.postDelayed({ onDownloadClicked(s) }, idx * 900L)
        }
    }

    private fun SongCatalog.Song.key(): String = "$title|$artist"

    private inner class SongAdapter : BaseAdapter() {
        override fun getCount(): Int = songs.size
        override fun getItem(position: Int): Any = songs[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_song, parent, false)
            val s = songs[position]
            v.findViewById<TextView>(R.id.tvIndex).text = (position + 1).toString()
            v.findViewById<TextView>(R.id.tvTitle).text = s.title
            v.findViewById<TextView>(R.id.tvArtist).text =
                if (s.album.isNotBlank()) "${s.artist} · ${s.album}" else s.artist

            // 必须同时比对歌名和歌手：榜单里有大量同名不同歌手的歌
            // （例如多条 "Deja Vu"），只比歌名会让它们同时显示成"正在播放"。
            val isCurrent = currentSong?.let {
                it.title == s.title && it.artist == s.artist
            } == true
            v.findViewById<TextView>(R.id.tvTitle).setTextColor(
                if (isCurrent) 0xFFC8F03C.toInt() else 0xFFF1F1F5.toInt()
            )

            val check = v.findViewById<CheckBox>(R.id.chkSelect)
            val icon = v.findViewById<android.widget.ImageView>(R.id.tvPlayIcon)
            if (onlineSelectMode) {
                check.visibility = View.VISIBLE
                check.isChecked = selectedOnline.contains(s.key())
                icon.visibility = View.GONE
                check.setOnClickListener {
                    if (check.isChecked) selectedOnline.add(s.key()) else selectedOnline.remove(s.key())
                    refreshOnlineSel()
                }
            } else {
                check.visibility = View.GONE
                icon.visibility = View.VISIBLE
                icon.setImageResource(if (isCurrent && playing) R.drawable.ic_pause else R.drawable.ic_play)
                icon.setColorFilter(if (isCurrent) 0xFFC8F03C.toInt() else 0xFFE9E9EE.toInt())
                icon.setOnClickListener { onSongPlayClicked(s) }
                icon.setOnTouchListener { v, e ->
                    // 防止 ListView 把触摸事件吃掉
                    if (e.action == android.view.MotionEvent.ACTION_DOWN) {
                        v.isPressed = true
                    } else if (e.action == android.view.MotionEvent.ACTION_UP) {
                        v.isPressed = false
                        v.performClick()
                    } else if (e.action == android.view.MotionEvent.ACTION_CANCEL) {
                        v.isPressed = false
                    }
                    true
                }
            }

            val btnDl = v.findViewById<View>(R.id.btnDownload)
            val label = v.findViewById<android.widget.ImageView>(R.id.tvDlLabel)
            val k = s.key()
            val pct = DownloadManager.pctOf(k)
            when {
                DownloadManager.isDownloaded(k) -> {
                    // 已下载：灰底 + 勾，不可点
                    btnDl.background = getDrawable(R.drawable.bg_done)
                    label.setImageResource(R.drawable.ic_check)
                    label.setColorFilter(0xFF6B717C.toInt())
                    btnDl.isEnabled = false
                }
                pct >= 0 -> {
                    val bg = FillProgress.make(this@MainActivity)
                    FillProgress.setProgress(bg, pct)
                    btnDl.background = bg
                    label.setImageResource(R.drawable.ic_download)
                    label.setColorFilter(0xFF141619.toInt())
                    btnDl.isEnabled = true
                }
                else -> {
                    btnDl.background = getDrawable(R.drawable.bg_chip)
                    label.setImageResource(R.drawable.ic_download)
                    label.clearColorFilter()
                    btnDl.isEnabled = true
                }
            }
            btnDl.setOnClickListener {
                when {
                    DownloadManager.isDownloaded(k) -> toast("这首歌已下载")
                    DownloadManager.isDownloading(k) -> toast("正在下载中")
                    else -> onDownloadClicked(s)
                }
            }
            return v
        }
    }

    private fun playingTitle(): String =
        currentSong?.title ?: currentLocal?.title ?: ""

    // ================= 播放 =================

    private val conn = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName?, b: android.os.IBinder?) {
            service = (b as PlaybackService.LocalBinder).get()
            bound = true
            sharedService = service
            service?.onState = { isPlaying, _, _ ->
                main.post {
                    playing = isPlaying
                    miniPlay.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                    songAdapter.notifyDataSetChanged()
                    localAdapter.notifyDataSetChanged()
                }
            }
            service?.onError = { msg ->
                main.post {
                    playing = false
                    miniPlay.setImageResource(R.drawable.ic_play)
                    miniArtist.text = "播放失败：$msg"
                }
            }
            service?.onCompleted = { main.post { playNextInList() } }
            sharedNext = { main.post { playNextInList() } }
            sharedPrev = { main.post { playPrevInList() } }
            sharedDownloadCurrent = { currentSong?.let { s -> main.post { onDownloadClicked(s) } } }
            // 通知栏播放键：MediaPlayer 不存在时由 Activity 重新加载并续播
            service?.onRestartPlayback = {
                main.post {
                    val s = currentSong
                    if (s != null) {
                        android.util.Log.i("MelodyFind", "notification play -> restart, resume=$pendingSeekPos")
                        progressLocked = true
                        playSong(s)
                    }
                }
            }
            service?.onNext = { main.post { playNextInList() } }
            service?.onPrev = { main.post { playPrevInList() } }
            service?.onClose = {
                main.post {
                    currentSong = null
                    playing = false
                    miniTitle.text = "未在播放"
                    miniArtist.text = "点一首歌开始"
                    service?.stop()
                }
            }

            // ===== 重进 App：把 Service 里正在播放的歌恢复回来 =====
            // Service 是常驻的，退出 Activity 后音乐仍在播放；
            // 新 Activity 绑定后必须主动同步歌曲/状态/进度，否则界面显示"未在播放"。
            restoreFromService()
        }

        override fun onServiceDisconnected(name: android.content.ComponentName?) {
            service = null; bound = false; sharedService = null
        }
    }

    /**
     * 从正在运行的服务恢复播放界面状态。
     * 退出 App 后 Service 仍存活，重进时要把歌名/歌手/播放状态/进度都还原。
     */
    private fun restoreFromService() {
        val s = service ?: return
        val song = s.currentSong ?: return
        currentSong = song
        playing = s.isPlaying()
        miniPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        miniTitle.text = song.title
        val who = song.artist.ifBlank { "" }
        val pos = s.position()
        val dur = s.duration()
        miniArtist.text = buildString {
            if (who.isNotBlank()) append(who).append(" · ")
            if (dur > 0) {
                append(MusicSource.fmtTime(pos)).append(" / ").append(MusicSource.fmtTime(dur))
            } else {
                append("加载中…")
            }
        }
        if (dur > 0) {
            val pg = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
            miniProgress.progress = pg
            // 布局可能还没测量完，等一帧再定位圆点
            miniProgress.post { syncProgressDot(pg) }
        }
        songAdapter.notifyDataSetChanged()
        // 若在线列表还没加载，至少保证当前歌在列表里能高亮
        if (currentTab == 1) loadLocal()
    }

    /**
     * 申请读取音频权限。没有它，MediaStore 和直接读 /storage/emulated/0 都会失败，
     * 本地音乐列表就是空的。
     */
    private fun ensureAudioPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val NEED = android.Manifest.permission.READ_MEDIA_AUDIO
            if (checkSelfPermission(NEED) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(NEED, android.Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        } else {
            val NEED = android.Manifest.permission.READ_EXTERNAL_STORAGE
            if (checkSelfPermission(NEED) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(NEED), 1001)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            // 授权后重新扫描
            if (currentTab == 1) loadLocal()
        }
    }

    /** 保存播放状态，供清后台重启后恢复 */
    /**
     * 保存播放状态，供清后台重启后完整恢复。
     *
     * 必须保存的东西：
     *  - 当前歌曲
     *  - 播放进度
     *  - 所在榜单 id（不然恢复后不知道"下一首"是谁）
     *  - 当前播放列表快照（恢复时立刻就能续播，不用等网络拉榜单）
     */
    private fun persistPlaybackState() {
        val sp = getSharedPreferences("melodyfinder_state", MODE_PRIVATE)
        val s = currentSong
        if (s == null) {
            sp.edit().clear().apply()
            return
        }
        val e = sp.edit()
        e.putString("title", s.title)
        e.putString("artist", s.artist)
        e.putLong("songDur", s.durationMs)
        e.putLong("pos", service?.position() ?: 0L)
        e.putLong("dur", service?.duration() ?: 0L)
        e.putBoolean("playing", service?.isPlaying() == true)

        // 榜单上下文
        val sec = currentSection
        e.putString("section", sec?.id ?: "")
        e.putInt("mode", onlineMode.ordinal)
        // 当前歌在歌曲列表里的位置
        val idx = songs.indexOfFirst { it.title == s.title && it.artist == s.artist }
        e.putInt("index", idx)

        // 歌曲列表快照（最多存 200 首，防止 SP 过大）
        runCatching {
            val arr = org.json.JSONArray()
            for (song in songs.take(200)) {
                val o = org.json.JSONObject()
                o.put("t", song.title)
                o.put("a", song.artist)
                o.put("d", song.durationMs)
                o.put("al", song.album)
                arr.put(o)
            }
            e.putString("list", arr.toString())
        }
        e.apply()
    }



    /** 清后台重启后：把上次的歌曲放回播放条（不自动播放） */
    /**
     * 清后台重启后恢复完整的播放上下文：
     * 歌曲 / 进度 / 所在榜单 / 播放列表，保证恢复后点播放能续播、播完能自动下一首。
     */
    private fun restorePersistedState() {
        if (currentSong != null) return          // 已经从 Service 恢复过了
        val sp = getSharedPreferences("melodyfinder_state", MODE_PRIVATE)
        val title = sp.getString("title", null) ?: return
        val artist = sp.getString("artist", "") ?: ""
        val songDur = sp.getLong("songDur", 0L)
        val savedPos = sp.getLong("pos", 0L)
        val savedDur = sp.getLong("dur", 0L)
        val wasPlaying = sp.getBoolean("playing", false)
        val sectionId = sp.getString("section", "") ?: ""
        val savedIndex = sp.getInt("index", -1)

        // ---- 1) 恢复歌曲列表 + 榜单上下文 ----
        runCatching {
            val listJson = sp.getString("list", null)
            if (!listJson.isNullOrBlank()) {
                val arr = org.json.JSONArray(listJson)
                val restored = ArrayList<SongCatalog.Song>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    restored.add(
                        SongCatalog.Song(
                            title = o.optString("t"),
                            artist = o.optString("a"),
                            durationMs = o.optLong("d", 0L),
                            album = o.optString("al", ""),
                            chart = if (sectionId.isNotBlank()) sectionId else "search",
                        )
                    )
                }
                if (restored.isNotEmpty()) {
                    songs.clear()
                    songs.addAll(restored)
                    songAdapter.notifyDataSetChanged()
                }
            }
            // 榜单上下文：让「下一首/上一首」能正常工作
            if (sectionId.isNotBlank()) {
                val sec = SongCatalog.SECTIONS.firstOrNull { it.id == sectionId }
                if (sec != null) {
                    currentSection = sec
                    onlineMode = OnlineMode.SECTION
                }
            }
        }

        // ---- 2) 恢复播放条 ----
        miniTitle.text = title
        val who = artist.ifBlank { "" }
        miniArtist.text = if (who.isNotBlank()) who else "点击继续播放"
        pendingRestorePos = savedPos
        pendingRestoreTitle = title
        pendingRestoreArtist = artist

        currentSong = SongCatalog.Song(title, artist, songDur)
        playing = wasPlaying
        miniPlay.setImageResource(if (wasPlaying) R.drawable.ic_pause else R.drawable.ic_play)

        // ---- 3) 恢复进度与圆点 ----
        val totalDur = if (savedDur > 0) savedDur else songDur
        if (totalDur > 0 && savedPos > 0) {
            val pg = (savedPos * 1000 / totalDur).toInt().coerceIn(0, 1000)
            miniProgress.progress = pg
            miniProgress.post { syncProgressDot(pg) }
            pendingSeekPos = savedPos
            miniArtist.text = buildString {
                if (who.isNotBlank()) append(who).append(" · ")
                append(MusicSource.fmtTime(savedPos)).append(" / ")
                append(MusicSource.fmtTime(totalDur))
            }
        } else {
            miniProgress.post { syncProgressDot(0) }
        }

        songAdapter.notifyDataSetChanged()
        android.util.Log.i(
            "MelodyFind",
            "restore: title=$title idx=$savedIndex pos=$savedPos section=$sectionId list=${songs.size}"
        )

        // 不自动播放：用户要求「重进后保持上次退出时的暂停状态」，
        // 点播放再从上次的位置继续。
        android.util.Log.i("MelodyFind", "restore done (paused), pendingSeek=$pendingSeekPos")
    }





    /**
     * 播放/暂停切换。App 内播放按钮和通知栏播放按钮共用这一份逻辑，
     * 保证两个入口行为完全一致。
     */
    private fun doPlayToggle() {
        val song = currentSong
        val local = currentLocal
        val s = service
        when {
            // 服务里已经有这首正在播/暂停：直接切换
            s != null && s.currentSong != null && song != null &&
                    s.currentSong?.title == song.title -> s.toggle()

            // 有歌但没有播放器（清后台重启后）：拉起服务并续播
            song != null -> {
                PlaybackService.start(this)
                playSong(song)
            }

            local != null -> {
                PlaybackService.start(this)
                playLocal(local)
            }

            else -> toast("请先选一首歌")
        }
    }

    private fun onSongPlayClicked(s: SongCatalog.Song) {
        if (currentSong?.key() == s.key()) { service?.toggle(); return }
        playSong(s)
    }

    private fun playSong(song: SongCatalog.Song) {
        currentSong = song
        currentLocal = null
        miniTitle.text = song.title
        miniArtist.text = "${song.artist} · 正在匹配音源…"
        miniPlay.setImageResource(R.drawable.ic_pause)
        songAdapter.notifyDataSetChanged()

        io.execute {
            var stream: MusicSource.Stream? = null
            var note = ""
if (stream == null) {
                // 依次尝试前几个候选：B 站有些视频（课程、被删、地区限制）解析不出音频，
                // 只试第一个的话这类歌就永远播不了。
                var lastErr: Exception? = null
                try {
                    val candidates = MusicSource.matchSources(song)
                    for (cand in candidates.take(5)) {
                        try {
                            stream = MusicSource.resolve(cand)
                            note = "B站 · ${cand.title.take(20)}"
                            android.util.Log.i("MelodySrc", "resolve ok: ${cand.title}")
                            break
                        } catch (e: Exception) {
                            lastErr = e
                            android.util.Log.w(
                                "MelodySrc",
                                "resolve fail: ${cand.title} -> ${e.message}"
                            )
                        }
                    }
                    if (stream == null) throw lastErr ?: Exception("所有音源都无法解析")
                } catch (e: Exception) {
                    main.post {
                        miniArtist.text = "${song.artist} · 没找到音源"
                        miniPlay.setImageResource(R.drawable.ic_play)
                    }
                    return@execute
                }
            }
            val st = stream!!
            main.post {
                miniArtist.text = "${song.artist} · $note"
                // 续播位置：交给 Service 在 onPrepared 里处理，
                // 避免"先播 0 秒再跳到原位置"的进度闪烁
                val resume = pendingSeekPos
                pendingSeekPos = 0L
                service?.play(st, song, song.title, song.artist, resume)

                if (resume > 0) {
                    progressLocked = true
                    // 等 MediaPlayer 准备好再 seek
                    // 等 MediaPlayer prepared 后再 seek，分两次重试提高成功率
                    main.postDelayed({
                        runCatching { service?.seekTo(resume) }
                    }, 900)
                    main.postDelayed({
                        val cur = service?.position() ?: 0L
                        // 如果没 seek 成功（位置还接近 0），再试一次
                        if (cur < 2000 && resume > 3000) {
                            runCatching { service?.seekTo(resume) }
                        }
                        // 解锁进度条，此后正常跟随播放位置
                        progressLocked = false
                        val d = service?.duration() ?: 0L
                        if (d > 0) {
                            val pg = (resume * 1000 / d).toInt().coerceIn(0, 1000)
                            miniProgress.progress = pg
                            syncProgressDot(pg)
                        }
                    }, 2600)
                }
            }
        }
    }

    private fun playLocal(t: LocalLibrary.Track) {
        currentLocal = t
        currentSong = null
        miniTitle.text = t.title
        miniArtist.text = "${t.artist} · 本地播放"
        miniPlay.setImageResource(R.drawable.ic_pause)
        localAdapter.notifyDataSetChanged()
        try {
            val st = MusicSource.Stream(t.uri.toString(), emptyMap())
            val pseudo = SongCatalog.Song(t.title, t.artist, t.durationMs, t.album, "local")
            service?.play(st, pseudo, t.title, t.artist)
        } catch (e: Exception) {
            miniArtist.text = "播放失败：${e.message}"
        }
    }

    private fun playNextInList() {
        if (currentTab == 1 && currentLocal != null) {
            val idx = localSongs.indexOfFirst { it.id == currentLocal?.id }
            if (idx >= 0 && idx + 1 < localSongs.size) playLocal(localSongs[idx + 1])
            return
        }
        val cur = currentSong ?: return
        val idx = songs.indexOfFirst { it.key() == cur.key() }
        if (idx >= 0 && idx + 1 < songs.size) playSong(songs[idx + 1])
    }

    private fun playPrevInList() {
        if (currentTab == 1 && currentLocal != null) {
            val idx = localSongs.indexOfFirst { it.id == currentLocal?.id }
            if (idx > 0) playLocal(localSongs[idx - 1])
            return
        }
        val cur = currentSong ?: return
        val idx = songs.indexOfFirst { it.key() == cur.key() }
        if (idx > 0) playSong(songs[idx - 1])
    }

    private fun bindMiniBar() {
        miniPlay.setOnClickListener { doPlayToggle() }
        findViewById<View>(R.id.miniNext).setOnClickListener { playNextInList() }
        findViewById<View>(R.id.miniPrev).setOnClickListener { playPrevInList() }
        listOf<Int>(R.id.miniTitle, R.id.miniArtist).forEach { id ->
            findViewById<View>(id).setOnClickListener { openPlayer() }
        }
        miniProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                syncProgressDot(progress)
                if (!fromUser) return
                val dur = service?.duration() ?: 0L
                if (dur > 0) {
                    val pos = dur * progress / 1000
                    miniArtist.text = "${playingArtist()} · ${MusicSource.fmtTime(pos)} / ${MusicSource.fmtTime(dur)}"
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { barDragging = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                barDragging = false
                val dur = service?.duration() ?: 0L
                if (dur > 0 && sb != null) service?.seekTo(dur * sb.progress / 1000)
            }
        })
    }

    private fun playingArtist(): String = currentSong?.artist ?: currentLocal?.artist ?: ""

    private fun openPlayer() {
        if (service?.currentSong == null && currentSong == null && currentLocal == null) return
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    private var barTickerStopped = false

    private fun startBarTicker() {
        main.postDelayed(object : Runnable {
            override fun run() {
                if (barTickerStopped) return
                try {
                    val s = service
                    if (s != null) {
                        val pos = s.position()
                        val dur = s.duration()
                        if (dur > 0 && !progressLocked) {
                            if (!barDragging) {
                    val pg = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
                    miniProgress.progress = pg
                    syncProgressDot(pg)
                }
                            val who = playingArtist()
                            miniArtist.text = if (who.isBlank())
                                "${MusicSource.fmtTime(pos)} / ${MusicSource.fmtTime(dur)}"
                            else
                                "$who · ${MusicSource.fmtTime(pos)} / ${MusicSource.fmtTime(dur)}"
                        }
                        val np = s.isPlaying()
                        if (np != playing) {
                            playing = np
                            miniPlay.setImageResource(if (np) R.drawable.ic_pause else R.drawable.ic_play)
                            songAdapter.notifyDataSetChanged()
                            localAdapter.notifyDataSetChanged()
                        }
                    }
                } catch (_: Exception) {
                }
                if (!barTickerStopped) main.postDelayed(this, 500)
            }
        }, 500)
    }

    // ================= 下载 =================

    private fun onDownloadClicked(song: SongCatalog.Song) {
        val tree = downloadTreeUri
        if (tree == null) { toast("请先选择下载文件夹"); selectTab(2); return }
        val k = song.key()
        if (DownloadManager.isDownloaded(k)) { toast("这首歌已下载"); return }
        if (DownloadManager.isDownloading(k)) return
        DownloadManager.start(this, tree, song) { ok, msg ->
            main.post {
                toast(if (ok) "已保存：$msg" else "下载失败：$msg")
                if (ok) loadLocalIfVisible()
            }
        }
    }

    private fun loadLocalIfVisible() {
        if (currentTab == 1) loadLocal()
    }

    // ================= 本地音乐 =================

    private fun bindLocal() {
        btnLocalAdd.setOnClickListener { addLocalMusic() }
        findViewById<View>(R.id.btnLocalSelect).setOnClickListener { toggleLocalSelect() }
        findViewById<View>(R.id.btnLocalSelAll).setOnClickListener {
            if (selectedLocal.size == localSongs.size) selectedLocal.clear()
            else localSongs.forEach { selectedLocal.add(it.id) }
            refreshLocalSel()
            localAdapter.notifyDataSetChanged()
        }
        findViewById<View>(R.id.btnLocalDelete).setOnClickListener { deleteSelectedLocal() }
    }

    private fun loadLocal() {
        tvLocalHint.text = "正在扫描本地音乐…"
        io.execute {
            val list = LocalLibrary.scan(this, downloadTreeUri, extraDirs())
            // 本地已有的文件 = 已下载：登记后在线列表的下载按钮才能置灰
            for (item in list) {
                DownloadManager.markDownloaded(applicationContext, item.title, item.artist, item.durationMs)
            }
            main.post {
                localSongs.clear(); localSongs.addAll(list)
                localAdapter.notifyDataSetChanged()
                songAdapter.notifyDataSetChanged()
                tvLocalHint.text = if (list.isEmpty()) "没有找到本地音乐" else "共 ${list.size} 首 · 点击播放"
            }
        }
    }

    private fun toggleLocalSelect() {
        localSelectMode = !localSelectMode
        barLocalSelection.visibility = if (localSelectMode) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.btnLocalSelect).text = if (localSelectMode) "取消" else "多选"
        if (!localSelectMode) selectedLocal.clear()
        refreshLocalSel()
        localAdapter.notifyDataSetChanged()
    }

    private fun refreshLocalSel() {
        tvLocalSelCount.text = "已选 ${selectedLocal.size} 首"
    }

    private fun deleteSelectedLocal() {
        if (selectedLocal.isEmpty()) { toast("请先选择"); return }
        AlertDialog.Builder(this)
            .setTitle("删除")
            .setMessage("确定删除选中的 ${selectedLocal.size} 首歌曲？此操作不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                val targets = localSongs.filter { selectedLocal.contains(it.id) }
                io.execute {
                    var ok = 0
                    for (t in targets) if (LocalLibrary.delete(this, t)) ok++
                    main.post {
                        toast("已删除 $ok 首")
                        toggleLocalSelect()
                        loadLocal()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 手动添加音乐目录（选目录而不是选文件），选中的目录会持久保存 */
    private fun addLocalMusic() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            startActivityForResult(i, REQ_ADD_LOCAL)
        } catch (_: Exception) {
            toast("无法打开目录选择器")
        }
    }

    /** 已添加的额外音乐目录（路径字符串） */
    private fun extraDirs(): List<String> =
        getSharedPreferences("melodyfinder_local", MODE_PRIVATE)
            .getStringSet("extra_dirs", emptySet())?.toList().orEmpty()

    private fun saveExtraDirs(list: List<String>) {
        getSharedPreferences("melodyfinder_local", MODE_PRIVATE)
            .edit().putStringSet("extra_dirs", HashSet(list)).apply()
    }



    private inner class LocalAdapter : BaseAdapter() {
        override fun getCount(): Int = localSongs.size
        override fun getItem(position: Int): Any = localSongs[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_song, parent, false)
            val t = localSongs[position]
            v.findViewById<TextView>(R.id.tvIndex).text = (position + 1).toString()
            v.findViewById<TextView>(R.id.tvTitle).text = t.title

            // 时长取不到就干脆不显示这一项，避免出现 "--:--"
            val dur = if (t.durationMs > 0) t.durationMs
            else DownloadManager.durationOf(t.title, t.artist)
            val parts = ArrayList<String>()
            parts.add(t.artist)
            if (dur > 0) parts.add(MusicSource.fmtTime(dur))
            parts.add(LocalLibrary.fmtSize(t.size))
            v.findViewById<TextView>(R.id.tvArtist).text = parts.joinToString(" · ")

            val isCur = currentLocal?.id == t.id
            v.findViewById<TextView>(R.id.tvTitle).setTextColor(
                if (isCur) 0xFFC8F03C.toInt() else 0xFFF1F1F5.toInt()
            )

            val check = v.findViewById<CheckBox>(R.id.chkSelect)
            val icon = v.findViewById<android.widget.ImageView>(R.id.tvPlayIcon)
            if (localSelectMode) {
                check.visibility = View.VISIBLE
                check.isChecked = selectedLocal.contains(t.id)
                icon.visibility = View.GONE
                check.setOnClickListener {
                    if (check.isChecked) selectedLocal.add(t.id) else selectedLocal.remove(t.id)
                    refreshLocalSel()
                }
            } else {
                check.visibility = View.GONE
                icon.visibility = View.VISIBLE
                icon.setImageResource(if (isCur && playing) R.drawable.ic_pause else R.drawable.ic_play)
                icon.setColorFilter(if (isCur) 0xFFC8F03C.toInt() else 0xFFE9E9EE.toInt())
                icon.setOnClickListener { if (isCur) service?.toggle() else playLocal(t) }
            }

            // 本地音乐不需要下载按钮，只保留删除
            val delBtn = v.findViewById<View>(R.id.btnDownload)
            val delIcon = v.findViewById<android.widget.ImageView>(R.id.tvDlLabel)
            delBtn.background = getDrawable(R.drawable.bg_chip)
            delIcon.setImageResource(R.drawable.ic_delete)
            delIcon.setColorFilter(0xFF8B919C.toInt())
            delBtn.isEnabled = true
            delBtn.setOnClickListener {
                // 勾选框：是否同时删除源文件
                val box = android.widget.CheckBox(this@MainActivity).apply {
                    text = "同时删除源文件"
                    setTextColor(0xFFE9E9EE.toInt())
                    setButtonTintList(
                        android.content.res.ColorStateList.valueOf(0xFFC8F03C.toInt())
                    )
                    val pad = (20 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad / 2, pad, pad / 2)
                }
                val wrap = android.widget.FrameLayout(this@MainActivity).apply {
                    addView(box)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("删除「${t.title}」？")
                    .setView(wrap)
                    .setPositiveButton("删除") { _, _ ->
                        val deleteSource = box.isChecked
                        io.execute {
                            var ok = true
                            if (deleteSource) {
                                ok = LocalLibrary.delete(this@MainActivity, t)
                            }
                            // 无论删不删源文件，都从「已下载」记录里移除
                            DownloadManager.forgetSong(t.title, t.artist)
                            main.post {
                                toast(if (ok) "已处理" else "删除失败")
                                loadLocal()
                            }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            return v
        }
    }

    // ================= 设置 =================

    private fun bindSettings() {
        findViewById<View>(R.id.btnPickFolder).setOnClickListener { pickFolder() }
    }

    private fun restoreFolder() {
        val s = getSharedPreferences(PREFS, 0).getString(KEY_FOLDER, null)
        if (s != null) {
            downloadTreeUri = Uri.parse(s)
            tvFolder.text = "下载目录：${treeToPath(downloadTreeUri!!)}"
        } else {
            tvFolder.text = "尚未选择下载文件夹。"
        }
    }

    private fun treeToPath(u: Uri): String = try {
        val id = DocumentsContract.getTreeDocumentId(u)
        val parts = id.split(":")
        if (parts.size > 1 && parts[1].isNotBlank()) parts[1] else "/"
    } catch (_: Exception) {
        u.toString()
    }

    private fun pickFolder() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        i.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        try { startActivityForResult(i, REQ_FOLDER) } catch (_: Exception) { toast("无法打开选择器") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FOLDER && resultCode == RESULT_OK) {
            val u = data?.data ?: return
            runCatching {
                contentResolver.takePersistableUriPermission(
                    u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            downloadTreeUri = u
            getSharedPreferences(PREFS, 0).edit().putString(KEY_FOLDER, u.toString()).apply()
            tvFolder.text = "下载目录：${treeToPath(u)}"
            toast("下载位置已设置")
        }
        if (requestCode == REQ_ADD_LOCAL && resultCode == RESULT_OK) {
            // 选择的是目录：把路径加进可扫描列表并持久化
            val u = data?.data
            if (u != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        u, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                val path = treeToPath(u)
                if (path == null) {
                    toast("只支持手机内部存储的目录")
                } else {
                    val cur = extraDirs().toMutableList()
                    if (cur.contains(path)) {
                        toast("该目录已添加")
                    } else {
                        cur.add(path)
                        saveExtraDirs(cur)
                        toast("已添加：$path")
                    }
                }
            }
            loadLocal()
            toast("已刷新本地音乐")
        }
    }

    // ================= 返回键 =================

    override fun onBackPressed() {
        // 1) 多选模式：先取消多选，不退出列表
        if (onlineSelectMode) {
            exitOnlineSelectMode()
            return
        }
        if (localSelectMode) {
            toggleLocalSelect()
            return
        }
        // 2) 在线列表页：返回榜单/分类主页
        if (currentTab == 0 && pageOnlineList.visibility == View.VISIBLE) {
            goBack()
            return
        }
        // 3) 非首页 Tab：先回到「在线歌曲」首页
        if (currentTab != 0) {
            selectTab(0)
            return
        }
        // 4) 已经在首页：连续按两次才退出
        val now = System.currentTimeMillis()
        if (now - lastBackPress < 2000) {
            finish()
        } else {
            lastBackPress = now
            toast("再按一次退出")
        }
    }

    private var lastBackPress = 0L

    // ================= 杂项 =================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_PLAY_FROM_NOTIFICATION, false) == true) {
            // 与 App 内播放按钮完全相同的动作
            doPlayToggle()
        }
    }

    override fun onResume() {
        super.onResume()
        // App 在前台时保持屏幕常亮
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // App 回到前台：隐藏通知栏控制器。
        // 绑定是异步的，这里 service 可能还是 null，
        // 所以同时通知「全局单例」和「本地引用」，并在稍后再试一次。
        PlaybackService.instance?.hideControlNotification()
        service?.hideControlNotification()
        main.postDelayed({
            PlaybackService.instance?.hideControlNotification()
            service?.hideControlNotification()
        }, 300)
        restoreFromService()
    }

    /** App 是否真的可见（onStart~onStop 之间） */
    private var activityVisible = false

    override fun onStart() {
        super.onStart()
        activityVisible = true
    }

    override fun onPause() {
        super.onPause()
        // 退到后台时恢复系统息屏行为
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStop() {
        super.onStop()
        activityVisible = false
        persistPlaybackState()
        // App 退到后台（按 Home / 切换应用 / 锁屏）：显示通知栏控制器。
        // 用单例兜底，并在下一帧再补一次 —— 按 Home 时 onStop 可能早于
        // Service 回调完成，立即调用会落空。
        val svc = service ?: PlaybackService.instance
        svc?.showControlNotification()
        main.postDelayed({
            if (!activityVisible) {
                (service ?: PlaybackService.instance)?.showControlNotification()
            }
        }, 200)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // 回到 App（包括从桌面切回）：隐藏控制器
            (service ?: PlaybackService.instance)?.hideControlNotification()
        }
    }

    override fun onDestroy() {
        barTickerStopped = true
        main.removeCallbacksAndMessages(null)
        try { if (bound) unbindService(conn) } catch (_: Exception) {}
        bound = false
        super.onDestroy()
    }
}

/** 简单持有 application context */
object AppCtxHolder {
    @Volatile var ctx: android.content.Context? = null
}
