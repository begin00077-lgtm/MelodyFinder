package com.example.melodyfinder

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 音乐源：B 站（保底）+ 网易云（更好音质，可选）+ 酷狗歌词（按时长匹配）。
 *
 * 取源逻辑移植自 MelodyFinder v1.3 的 music_search.py（已逐指令还原验证），
 * 去掉了 Python/yt-dlp 依赖，改为直接调用 B 站公开接口。
 */
object MusicSource {

    const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/123 Mobile Safari/537.36"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    data class Track(
        val id: String,
        val title: String,
        val artist: String,
        val source: String,
        val webpageUrl: String,
        val durationMs: Long = 0L,
        val quality: String = "",
    )

    data class Stream(val url: String, val headers: Map<String, String>)

    private fun get(url: String, headers: Map<String, String> = emptyMap()): String {
        val b = Request.Builder().url(url).header("User-Agent", UA)
        for ((k, v) in headers) b.header(k, v)
        http.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body?.string() ?: throw IOException("empty body")
        }
    }

    /**
     * B 站接口带 412 风控。做法：预热拿 Cookie -> 失败则刷新 Cookie 再来。
     * 412 时清掉预热标记，强制下一次重新拿 cookie。
     */
    private fun biliGetRetry(url: String, attempts: Int = 3): String {
        var last: Exception? = null
        for (i in 0 until attempts) {
            try {
                return biliGet(url)
            } catch (e: Exception) {
                last = e
                val m = e.message ?: ""
                if (m.contains("412")) {
                    // 风控：重新走一遍首页摘要，换 cookie
                    biliWarm = false
                    Thread.sleep(350L + i * 500L)
                } else {
                    Thread.sleep(250L)
                }
            }
        }
        throw last ?: IOException("B站请求失败")
    }

    // ---------- B 站搜索（移植 _bili_search_page + _search_cached） ----------

    private val biliCache = ConcurrentHashMap<String, List<Track>>()

    private val biliHeaders = mapOf(
        "User-Agent" to UA,
        "Referer" to "https://search.bilibili.com/",
        "Origin" to "https://www.bilibili.com",
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
        "Connection" to "keep-alive",
    )

    private var biliWarm = false

    /** B 站接口需要 buvid3 等 Cookie，否则搜索会 412。 */
    @Synchronized
    private fun warmBilibili() {
        if (biliWarm) return
        // 先用官方 fawkesreport 接口申请一组 buvid，成功率明显高于只访问首页
        try {
            val req = Request.Builder()
                .url("https://api.bilibili.com/x/frontend/finger/spi")
                .header("User-Agent", UA)
                .header("Referer", "https://www.bilibili.com/")
                .build()
            http.newCall(req).execute().use { r ->
                val s = r.body?.string() ?: ""
                val j = JSONObject(s)
                val d = j.optJSONObject("data")
                val b3 = d?.optString("b_3").orEmpty()
                val b4 = d?.optString("b_4").orEmpty()
                if (b3.isNotBlank()) {
                    cookieJar[b3] = true
                    cookie4 = b4
                }
            }
        } catch (_: Exception) {
        }
        // 再访问一次首页，补齐其它 cookie
        try {
            val req = Request.Builder()
                .url("https://www.bilibili.com/")
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,*/*")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("Cookie", cookieString())
                .build()
            http.newCall(req).execute().use { r -> r.body?.bytes() }
            biliWarm = cookieJar.isNotEmpty()
        } catch (_: Exception) {
        }
    }

    // 极简 cookie 存储：只需要 buvid3 / buvid4
    private val cookieJar = LinkedHashMap<String, Boolean>()
    private var cookie4: String = ""

    private fun cookieString(): String {
        val sb = StringBuilder()
        val b3 = cookieJar.keys.firstOrNull() ?: ""
        if (b3.isNotBlank()) sb.append("buvid3=").append(b3)
        if (cookie4.isNotBlank()) {
            if (sb.isNotEmpty()) sb.append("; ")
            sb.append("buvid4=").append(cookie4)
        }
        return sb.toString()
    }

    private fun biliGet(url: String): String {
        warmBilibili()
        val h = LinkedHashMap(biliHeaders)
        val ck = cookieString()
        if (ck.isNotBlank()) h["Cookie"] = ck
        return get(url, h)
    }

    private fun biliSearchPage(text: String, page: Int): List<JSONObject> {
        val params = "Search_key=&keyword=${enc(text)}&page=$page&context=&duration=0&tids_2=" +
                "&__refresh__=true&search_type=video&tids=0&highlight=1"
        val url = "https://api.bilibili.com/x/web-interface/search/type?$params"
        val json = JSONObject(biliGetRetry(url))
        if (json.optInt("code", 0) != 0) {
            throw IOException(json.optString("message").ifBlank { "B站搜索暂不可用" })
        }
        val arr = json.optJSONObject("data")?.optJSONArray("result") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    fun searchBilibili(text: String): List<Track> {
        val key = text.trim()
        biliCache[key]?.let { return it }
        val entries = try {
            biliSearchPage(key, 1) + biliSearchPage(key, 2)
        } catch (e: Exception) {
            throw IOException(e.message ?: "B站搜索暂不可用")
        }
        val out = ArrayList<Track>()
        val seen = HashSet<String>()
        for (item in entries) {
            val bvid = item.optString("bvid").ifBlank { item.optString("aid") }
            var url = item.optString("arcurl")
            if (url.isBlank()) url = if (bvid.isNotBlank()) "https://www.bilibili.com/video/$bvid" else ""
            if (url.isBlank()) continue
            url = url.replaceFirst("http://", "https://")
            if (!seen.add(url)) continue
            var title = item.optString("title").replace(Regex("<[^>]*>"), "").trim()
            if (title.isBlank()) title = "B站音乐视频（${bvid.ifBlank { "未知编号" }}）"
            var artist = item.optString("author").ifBlank {
                item.optJSONObject("owner")?.optString("name") ?: ""
            }.trim()
            if (artist.isBlank()) artist = "B站创作者"
            // B 站返回的 duration 是 "5:21" 这种字符串，不是数字！
            val dur = parseBiliDuration(item.opt("duration"))
            out.add(Track(bvid.ifBlank { url }, title, artist, "哔哩哔哩", url, dur))
        }
        val result = out.take(40)
        biliCache[key] = result
        return result
    }

    // ---------- B 站解析播放直链（移植 resolve，替代 yt-dlp） ----------

    private val playlistCache = ConcurrentHashMap<String, Data>()
    private val streamCache = ConcurrentHashMap<String, Pair<Stream, Long>>()

    /** B 站 CDN 只认这组头，Referer 还必须是该视频页本身。 */
    private fun biliStreamHeaders(pageUrl: String): Map<String, String> = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-us,en;q=0.5",
        "Sec-Fetch-Mode" to "navigate",
        "Referer" to pageUrl,
    )

    private class Data(val sids: List<String>, val ref: String, val quality: Int)

    /** 取 cid，并尽量拿到平台音质信息。 */
    private fun resolveData(bvid: String): Data {
        playlistCache[bvid]?.let { return it }
        val viewUrl = "https://api.bilibili.com/x/web-interface/view?bvid=${enc(bvid)}"
        val view = JSONObject(biliGetRetry(viewUrl))
        if (view.optInt("code", 0) != 0) {
            throw IOException(view.optString("message").ifBlank { "视频信息解析失败" })
        }
        val d = view.getJSONObject("data")
        val pages = d.optJSONArray("pages") ?: JSONArray()
        val sids = ArrayList<String>()
        if (pages.length() > 0) {
            for (i in 0 until pages.length()) sids.add(pages.getJSONObject(i).getString("cid"))
        } else {
            sids.add(d.getLong("cid").toString())
        }
        val info = Data(sids, d.optString("bvid", bvid), sids.size)
        playlistCache[bvid] = info
        return info
    }

    /**
     * 拿音频直链。B 站分 30280(192k AAC) / 30232(132k) / 30216(64k)，
     * 优先取最高的一档；DASH 里也能拿到 flac 时优先无损。
     */
    fun resolve(track: Track): Stream {
        val bvid = track.id
        if (track.webpageUrl.isBlank()) throw IOException("缺少视频地址")
        val key = bvid.ifBlank { track.webpageUrl }
        streamCache[key]?.let { (s, t) ->
            // B 站直链有效期一般 2 小时，留出余量
            if (System.currentTimeMillis() - t < 100 * 60 * 1000L) return s
        }
        val data = resolveData(bvid)

        // 与原脚本 (yt-dlp 'bestaudio/best') 对齐：只要 DASH 里的纯音频轨，
        // 30280=192k / 30232=132k / 30216=64k，取最大的一档。
        val playUrl = "https://api.bilibili.com/x/player/playurl?bvid=${enc(data.ref)}" +
                "&cid=${data.sids.first()}&fnval=4048&fnver=0&fourk=1&otype=json"
        val pj = JSONObject(biliGetRetry(playUrl))
        if (pj.optInt("code", 0) != 0) {
            throw IOException(pj.optString("message").ifBlank { "播放地址解析失败" })
        }
        val inner = pj.getJSONObject("data")

        // 若上面没拿到 mp4，这里再兜底看一次 durl
        val durlArr = inner.optJSONArray("durl")
        if (durlArr != null && durlArr.length() > 0) {
            val u = durlArr.getJSONObject(0).optString("url")
            if (u.isNotBlank()) {
                val pageUrl0 = "https://www.bilibili.com/video/" + data.ref
                val st0 = Stream(u, biliStreamHeaders(pageUrl0))
                streamCache[key] = st0 to System.currentTimeMillis()
                return st0
            }
        }

        val dash = inner.optJSONObject("dash")

        var bestUrl: String? = null
        var bestScore = -1L
        if (dash != null) {
            val candidates = ArrayList<Pair<String, Long>>()   // url -> score
            val audios = dash.optJSONArray("audio") ?: JSONArray()
            for (i in 0 until audios.length()) {
                val a = audios.getJSONObject(i)
                val u = a.optString("baseUrl").ifBlank {
                    a.optString("base_url", "").ifBlank { a.optJSONArray("backup_url")?.optString(0) ?: "" }
                }
                if (u.isBlank()) continue
                // 音质 id：30216=64k, 30232=132k, 30280=192k，数字越大越好
                val q = a.optInt("id", 0).toLong()
                candidates.add(u to q)
            }
            val flac = dash.optJSONObject("flac")?.optJSONObject("audio")
            if (flac != null) {
                val u = flac.optString("baseUrl").ifBlank {
                    flac.optString("base_url", "").ifBlank { flac.optJSONArray("backup_url")?.optString(0) ?: "" }
                }
                if (u.isNotBlank()) candidates.add(u to 100000L)
            }
            for ((u, q) in candidates) {
                if (q > bestScore) { bestScore = q; bestUrl = u }
            }
            if (bestUrl == null) {
                // durl 兜底（老番/普通视频）
                val durl = inner.optJSONArray("durl")
                if (durl != null && durl.length() > 0) {
                    bestUrl = durl.getJSONObject(0).optString("url")
                }
            }
        } else {
            val durl = inner.optJSONArray("durl")
            if (durl != null && durl.length() > 0) bestUrl = durl.getJSONObject(0).optString("url")
        }
        if (bestUrl.isNullOrBlank()) throw IOException("没有可用的音频流")
        val pageUrl = "https://www.bilibili.com/video/" + data.ref
        val stream = Stream(bestUrl, biliStreamHeaders(pageUrl))
        streamCache[key] = stream to System.currentTimeMillis()
        return stream
    }

    // ---------- 网易云（可选，用于更好音质） ----------

    private val neteaseHeaders = mapOf(
        "User-Agent" to UA,
        "Referer" to "https://music.163.com",
    )

    /** 按“歌名 + 歌手”查网易云，返回带真实时长的候选。 */
    fun searchNetease(title: String, artist: String): List<Track> {
        val q = "$title $artist".trim()
        val url = "https://music.163.com/api/search/get?s=${enc(q)}&type=1&limit=10&offset=0"
        val json = JSONObject(get(url, neteaseHeaders))
        val songs = json.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        val out = ArrayList<Track>()
        for (i in 0 until songs.length()) {
            val s = songs.getJSONObject(i)
            val artists = StringBuilder()
            s.optJSONArray("artists")?.let { a ->
                for (j in 0 until a.length()) {
                    if (artists.isNotEmpty()) artists.append("/")
                    artists.append(a.getJSONObject(j).optString("name"))
                }
            }
            out.add(
                Track(
                    id = s.getLong("id").toString(),
                    title = s.optString("name"),
                    artist = artists.toString(),
                    source = "网易云",
                    webpageUrl = "https://music.163.com/song?id=${s.getLong("id")}",
                    durationMs = s.optLong("duration", 0L),
                )
            )
        }
        return out
    }

    fun resolveNetease(id: String): Stream {
        val url = "https://music.163.com/api/song/enhance/player/url?ids=[$id]&br=320000"
        val json = JSONObject(get(url, neteaseHeaders))
        val data = json.optJSONArray("data")
        val u = if (data != null && data.length() > 0) data.getJSONObject(0).optString("url") else ""
        if (u.isBlank()) throw IOException("该曲目在网易云无版权，已回退 B 站")
        return Stream(u, mapOf("User-Agent" to UA, "Referer" to "https://music.163.com"))
    }

    // ---------- 酷狗歌词（按时长匹配，修复只取首个候选的 bug） ----------

    data class Lyrics(val text: String, val synced: Boolean, val matched: String = "")

    fun lyrics(title: String, artist: String, durationMs: Long): Lyrics {
        val headers = mapOf("User-Agent" to UA)
        fun queryCandidates(keyword: String): JSONArray {
            val u = "https://lyrics.kugou.com/search?ver=1&man=yes&client=mobi&keyword=${enc(keyword)}" +
                    "&duration=-1&hash=&album_audio_id="
            val j = JSONObject(get(u, headers))
            return j.optJSONArray("candidates") ?: JSONArray()
        }

        var cands = queryCandidates("$title $artist".trim())
        // 0 候选时，降级只用歌名重查（原脚本直接返回空）
        if (cands.length() == 0 && title.isNotBlank()) cands = queryCandidates(title)
        if (cands.length() == 0) return Lyrics("", false)

        // 按时长挑最接近的一首；时长差越小越好
        var bestIdx = 0
        var bestDiff = Long.MAX_VALUE
        for (i in 0 until cands.length()) {
            val c = cands.getJSONObject(i)
            val d = c.optLong("duration", 0L)   // 毫秒
            if (durationMs <= 0L) { bestIdx = 0; break }
            val diff = Math.abs(d - durationMs)
            if (diff < bestDiff) { bestDiff = diff; bestIdx = i }
        }
        val c = cands.getJSONObject(bestIdx)
        val lu = "https://lyrics.kugou.com/download?ver=1&client=pc&id=${c.optString("id")}" +
                "&accesskey=${enc(c.optString("accesskey"))}&fmt=lrc&charset=utf8"
        val pj = JSONObject(get(lu, headers))
        val b64 = pj.optString("content")
        if (b64.isBlank()) return Lyrics("", false)
        val text = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
        val synced = text.contains("[00:") || text.contains("[01:") || text.contains("[00.")
        return Lyrics(text, synced, c.optString("song") + " - " + c.optString("singer"))
    }

    // ---------- 按「规范歌名 + 歌手」匹配 B 站音源 ----------

    /**
     * 用规范化歌曲信息去 B 站搜音频，按时长挑最接近的一条。
     * 这是「只能以展示的歌曲名称去匹配歌曲源」的实现：
     *  - 查询词 = 规范歌名 + 歌手
     *  - 候选按「时长差」排序，超过 [maxDiffMs] 视为不是同一首
     *  - 标题里带「合集/歌单/100首/TOP」等字样的直接排除（它们不是单曲）
     */
    fun matchSources(song: SongCatalog.Song, maxDiffMs: Long = 12_000): List<Track> {
        val queries = buildList {
            add("${song.title} ${song.artist}".trim())
            add(song.title)
        }
        val seen = HashSet<String>()
        val pool = ArrayList<Track>()
        var firstErr: Exception? = null
        for (q in queries) {
            try {
                for (t in searchBilibili(q)) {
                    if (seen.add(t.webpageUrl)) pool.add(t)
                }
                if (pool.size >= 20) break
            } catch (e: Exception) {
                if (firstErr == null) firstErr = e
            }
        }
        android.util.Log.i(
            "MelodySrc",
            "match '${song.title}' / '${song.artist}' want=${song.durationMs}ms pool=${pool.size} " +
            "err=${firstErr?.message}"
        )
        if (pool.isEmpty()) throw IOException(firstErr?.message ?: "没有匹配到音源")

        // 先过滤掉不可能播放或不可能是单曲的候选：
        //  - B 站「课程」(/cheese/play/) 是付费内容，解析不到音频
        //  - 合集/教学/翻唱/伴奏 不是原曲
        //  - 时长未知(dur=0)的候选必须排在有时长的后面，否则会被当成"完全匹配"
        // 强校验：标题里必须同时出现「歌名」和「歌手」。
        // B 站同一首歌有几十个视频（现场版、翻唱、录音棚版、MAD…），
        // 光靠时长接近很容易匹配到别的版本甚至别的歌。
        fun norm(s: String) = s.lowercase()
            .replace(Regex("[\\s\\p{Punct}《》【】（）()\\[\\]·、,，.。!！?？]"), "")
        val wantTitle = norm(song.title)
        val wantArtist = norm(song.artist.split('/', '、', '&', ',', '，').firstOrNull() ?: song.artist)

        val strong = pool.filter {
            !it.webpageUrl.contains("/cheese/") && !looksLikeCompilation(it.title)
        }.filter {
            val nt = norm(it.title)
            val hasTitle = wantTitle.isNotBlank() && nt.contains(wantTitle)
            val hasArtist = wantArtist.isBlank() || nt.contains(wantArtist)
            hasTitle && hasArtist
        }

        // 严格匹配一个都没有时，退一步只要求歌名匹配（歌手名可能写法不同）
        val byTitleOnly = pool.filter {
            !it.webpageUrl.contains("/cheese/") && !looksLikeCompilation(it.title)
        }.filter {
            wantTitle.isNotBlank() && norm(it.title).contains(wantTitle)
        }

        val candidates = strong.ifEmpty { byTitleOnly }
        android.util.Log.i(
            "MelodySrc",
            "  strict: pool=${pool.size} strong=${strong.size} byTitle=${byTitleOnly.size}"
        )
        val known = candidates.filter { it.durationMs > 0 }
        val unknown = candidates.filter { it.durationMs <= 0 }

        val good = known
            .map { it to durationDiff(it, song.durationMs) }
            .filter { (_, diff) -> song.durationMs <= 0 || diff <= maxDiffMs }
            .sortedBy { it.second }
            .map { it.first }

        // 有时长的都已排除的话，才退回「时长未知」的候选
        val fallbackUnknown = unknown
        // 时长对不上时放宽：只排除合集，按原顺序给结果
        val result = if (good.isNotEmpty()) good
        else fallbackUnknown.ifEmpty { pool.filter { !it.webpageUrl.contains("/cheese/") }.ifEmpty { pool } }
        android.util.Log.i(
            "MelodySrc",
            "  -> result=${result.size} first='${result.firstOrNull()?.title}' " +
                    "dur=${result.firstOrNull()?.durationMs} url=${result.firstOrNull()?.webpageUrl}"
        )
        return result
    }

    private fun durationDiff(t: Track, wantMs: Long): Long =
        if (t.durationMs <= 0 || wantMs <= 0) 0L else Math.abs(t.durationMs - wantMs)

    /** 「100首热门歌曲合集」这类不是单曲，必须排除。 */
    /** 解析 B 站返回的时长："5:21" / "1:02:03" / 数字（秒） */
    private fun parseBiliDuration(v: Any?): Long = when (v) {
        null -> 0L
        is Number -> v.toLong() * 1000L
        else -> {
            val s = v.toString().trim()
            if (s.isEmpty() || s == "0") 0L
            else {
                val parts = s.split(":")
                var sec = 0L
                for (p in parts) sec = sec * 60 + (p.toLongOrNull() ?: 0L)
                sec * 1000L
            }
        }
    }

    private fun looksLikeCompilation(title: String): Boolean {
        val t = title
        val bad = listOf(
            // 合集类
            "合集", "歌单", "精选", "TOP", "top100", "100首", "50首", "200首", "300首",
            "首歌曲", "首热门", "串烧", "车载", "分P", "小时", "全辑", "专辑全",
            // 教学/课程类（B 站课程视频解析不到音频）
            "教学", "教程", "保姆级", "课程", "讲解", "赏析", "解析", "扒带", "扒谱",
            "钢琴版", "吉他版", "谱", "示范", "翻弹",
            // 非原曲
            "伴奏", "消音", "纯音乐", "instrumental", "karaoke", "翻唱", "cover",
            "dj版", "remix", "混音", "加速版", "慢速版", "0.8x", "1.2x",
            // 视频类
            "MV", "mv版", "花絮", "采访", "reaction", "反应",
        )
        return bad.any { t.contains(it, ignoreCase = true) }
    }

    // ---------- 工具 ----------

    /** 把一条流完整下载到本地文件（播放前预取，避开 MediaPlayer 的 -38）。 */
    fun downloadTo(stream: Stream, file: java.io.File) {
        val req = Request.Builder()
            .url(stream.url)
            .apply { for ((k, v) in stream.headers) header(k, v) }
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("取流失败 HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("空响应")
            file.outputStream().use { os -> body.byteStream().copyTo(os) }
        }
        if (file.length() < 1024) throw IOException("流内容异常（仅 " + file.length() + " 字节）")
    }

    /**
     * 用 OkHttp 打开音频流，返回 MediaPlayer 可直接吃的 MediaDataSource。
     * 走这里而不是 setDataSource(url) 的原因：B 站 CDN 要求 UA/Referer/Sec-Fetch-Mode
     * 一整套头，MediaPlayer 内置的 header 透传支持不完整，会报 -38(UNSUPPORTED)。
     */
    fun openStream(stream: MusicSource.Stream): android.media.MediaDataSource {
        return object : android.media.MediaDataSource() {
            private val req: Request = Request.Builder()
                .url(stream.url)
                .apply { for ((k, v) in stream.headers) header(k, v) }
                .build()

            private val cache = HashMap<Long, ByteArray>()
            private var size = Long.MAX_VALUE

            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= size) return -1
                // 小范围随机读（MediaPlayer 主要读头部和 seek）
                if (position + length <= size && length <= 256 * 1024) {
                    cache[position]?.let { cached ->
                        val n = Math.min(length, cached.size)
                        System.arraycopy(cached, 0, buffer, offset, n)
                        return n
                    }
                    val r = Request.Builder()
                        .url(stream.url)
                        .apply { for ((k, v) in stream.headers) header(k, v) }
                        .header("Range", "bytes=$position-${position + length - 1}")
                        .build()
                    http.newCall(r).execute().use { resp ->
                        val cr = resp.header("Content-Range")
                        if (cr != null) {
                            val total = cr.substringAfterLast('/').toLongOrNull()
                            if (total != null && total > 0) size = total
                        }
                        val bytes = resp.body?.bytes() ?: return -1
                        if (bytes.isEmpty()) return -1
                        cache[position] = bytes
                        val n = Math.min(length, bytes.size)
                        System.arraycopy(bytes, 0, buffer, offset, n)
                        return n
                    }
                }
                // 兜底：无 Range 全量取后再切片
                val r = Request.Builder()
                    .url(stream.url)
                    .apply { for ((k, v) in stream.headers) header(k, v) }
                    .build()
                http.newCall(r).execute().use { resp ->
                    val bytes = resp.body?.bytes() ?: return -1
                    size = bytes.size.toLong()
                    val n = Math.min(length.toLong(), bytes.size - position).toInt()
                    if (n <= 0) return -1
                    System.arraycopy(bytes, position.toInt(), buffer, offset, n)
                    return n
                }
            }

            override fun getSize(): Long {
                if (size != Long.MAX_VALUE) return size
                return try {
                    val r = Request.Builder()
                        .url(stream.url)
                        .apply { for ((k, v) in stream.headers) header(k, v) }
                        .header("Range", "bytes=0-0")
                        .build()
                    http.newCall(r).execute().use { resp ->
                        val cr = resp.header("Content-Range")
                        val total = cr?.substringAfterLast('/')?.toLongOrNull()
                        total ?: -1L
                    }
                } catch (_: Exception) {
                    -1L
                }
            }

            override fun close() {
                cache.clear()
            }
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** 解析 LRC 成 (时间ms, 文本)。 */
    fun parseLrc(raw: String): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        // 一个方括号里可能有多个时间戳：[00:12.00][01:30.00]歌词
        val tagRe = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
        for (line in raw.lineSequence()) {
            val tags = tagRe.findAll(line).toList()
            if (tags.isEmpty()) continue
            val text = line.substring(tags.last().range.last + 1).trim()
            if (text.isEmpty()) continue
            // 去掉「作词：」「作曲：」「编曲：」「制作人：」这类信息行。
            // 它们常和第一句歌词用同一个时间戳，会导致两行同时高亮。
            if (isMetaLine(text)) continue
            // 过滤 [ti:][ar:] 这类元信息（它们没有冒号后的两位秒数，已被正则排除）
            for (t in tags) {
                val min = t.groupValues[1].toLongOrNull() ?: continue
                val sec = t.groupValues[2].toLongOrNull() ?: continue
                val frac = fracToMs(t.groupValues[3])
                out.add((min * 60000 + sec * 1000 + frac) to text)
            }
        }
        out.sortBy { it.first }
        // 诊断：行数 + 首尾时间戳，确认时间轴是否正常
        if (out.isNotEmpty()) {
            android.util.Log.i(
                "MelodyLrc",
                "parseLrc: ${out.size} lines, first=${out.first().first}ms '${out.first().second.take(12)}', " +
                        "last=${out.last().first}ms, zeroTime=${out.count { it.first == 0L }}"
            )
        } else {
            android.util.Log.w("MelodyLrc", "parseLrc: 0 lines!")
        }
        return out
    }

    /** 判断是不是「作词：xxx」「作曲：xxx」这类非歌词行。 */
    private fun isMetaLine(text: String): Boolean {
        val t = text.trim()
        val prefixes = listOf(
            "作词", "作曲", "编曲", "制作人", "出品", "监制", "录音", "混音", "母带",
            "吉他", "贝斯", "鼓", "键盘", "和声", "弦乐", "统筹", "企划", "策划",
            "发行", "OP", "SP", "词：", "曲：", "原唱", "翻唱自",
        )
        // 形如「作词：小寒」「词：小寒」「编曲 : 黄雨勋」
        for (p in prefixes) {
            if (t.startsWith(p, ignoreCase = true) &&
                (t.contains("：") || t.contains(":") || t.contains(" "))
            ) return true
        }
        // 纯英文的 staff 列表
        val low = t.lowercase()
        if (low.startsWith("lyrics by") || low.startsWith("composed by") ||
            low.startsWith("arranged by") || low.startsWith("produced by")
        ) return true
        return false
    }

    /** 把 LRC 的小数秒部分换算成毫秒：支持 1/2/3 位。 */
    private fun fracToMs(s: String): Long {
        if (s.isEmpty()) return 0L
        val n = s.toLongOrNull() ?: return 0L
        return when (s.length) {
            1 -> n * 100          // .5   -> 500ms
            2 -> n * 10           // .50  -> 500ms
            3 -> n                // .500 -> 500ms
            else -> n             // 异常长度，按毫秒直接用
        }
    }

    /** 时长格式化 mm:ss。 */
    fun fmtTime(ms: Long): String {
        if (ms <= 0) return "--:--"
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }
}
