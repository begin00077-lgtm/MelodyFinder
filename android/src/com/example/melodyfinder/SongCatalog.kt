package com.example.melodyfinder

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 歌曲目录（Discover 页的数据源）。
 *
 * 关键设计：
 *  - 列表里展示的「歌名 / 歌手」来自权威榜单（QQ音乐 / 网易云），是规范的单曲信息，
 *    不是 B 站搜索出来的视频标题。
 *  - 播放/下载时，用「规范歌名 + 歌手」去 B 站搜音源，再按时长挑选最匹配的一条。
 *  - 榜单本身就每天更新，因此列表天然是周期性的。
 */
object SongCatalog {

    const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/123 Mobile Safari/537.36"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    /** 规范化后的一首歌 */
    data class Song(
        val title: String,
        val artist: String,
        val durationMs: Long,
        val album: String = "",
        val chart: String = "",
    )

    /** 发现页的榜单/分类定义 */
    data class Section(val id: String, val name: String, val source: ChartSource)

    enum class ChartSource { QQ, NETEASE }

    val SECTIONS = listOf(
        // 榜单
        Section("qq26", "热歌榜", ChartSource.QQ),
        Section("qq4", "流行指数", ChartSource.QQ),
        Section("qq1", "飙升榜", ChartSource.QQ),
        Section("qq27", "新歌榜", ChartSource.QQ),
        // 分类
        Section("qq3", "欧美榜", ChartSource.QQ),
        Section("qq16", "日语榜", ChartSource.QQ),
        Section("qq17", "韩语榜", ChartSource.QQ),
        Section("ne3778678", "网易云热歌", ChartSource.NETEASE),
        Section("ne19723756", "网易云飙升", ChartSource.NETEASE),
        Section("ne2884035", "网易云原创", ChartSource.NETEASE),
    )

    private fun get(url: String, referer: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body?.string() ?: throw IOException("empty body")
        }
    }

    // ---------------- QQ 音乐榜单 ----------------

    private val qqCache = HashMap<String, Pair<List<Song>, Long>>()

    private fun loadQQ(topId: String, cacheMin: Long = 30): List<Song> {
        val key = "qq$topId"
        qqCache[key]?.let { (list, t) ->
            val ageMin = (System.currentTimeMillis() - t) / 60000
            if (System.currentTimeMillis() - t < cacheMin * 60_000) {
                android.util.Log.i("MelodyChart", "loadQQ $topId CACHE HIT age=${ageMin}min n=${list.size}")
                return list
            } else {
                android.util.Log.i("MelodyChart", "loadQQ $topId cache expired age=${ageMin}min")
            }
        }
        android.util.Log.i("MelodyChart", "loadQQ $topId FETCH from network")
        val url = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_toplist_cp.fcg" +
                "?topid=$topId&format=json&page=1&type=top&song_begin=0&song_num=100"
        val json = JSONObject(get(url, "https://y.qq.com/"))
        if (json.optInt("code", -1) != 0) throw IOException(json.optString("msg", "榜单加载失败"))
        android.util.Log.i(
            "MelodyChart",
            "loadQQ $topId update_time=${json.optString("update_time")} " +
                    "update_info=${json.optString("update_info")}"
        )
        val arr = json.optJSONArray("songlist") ?: throw IOException("榜单为空")
        val out = ArrayList<Song>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val d = item.optJSONObject("data") ?: continue
            val name = d.optString("songname").trim()
            if (name.isBlank()) continue
            val singers = StringBuilder()
            d.optJSONArray("singer")?.let { sa ->
                for (j in 0 until sa.length()) {
                    val n = sa.optJSONObject(j)?.optString("name").orEmpty()
                    if (n.isBlank()) continue
                    if (singers.isNotEmpty()) singers.append("/")
                    singers.append(n)
                }
            }
            val interval = d.optInt("interval", 0).toLong() * 1000L
            out.add(
                Song(
                    title = cleanTitle(name),
                    artist = singers.toString().ifBlank { "未知歌手" },
                    durationMs = interval,
                    album = d.optJSONObject("album")?.optString("name").orEmpty(),
                    chart = key,
                )
            )
        }
        if (out.isEmpty()) throw IOException("榜单无有效单曲")
        qqCache[key] = out to System.currentTimeMillis()
        return out
    }

    // ---------------- 网易云榜单 ----------------

    private val neCache = HashMap<String, Pair<List<Song>, Long>>()

    private fun loadNetease(playlistId: String, cacheMin: Long = 30): List<Song> {
        val key = "ne$playlistId"
        neCache[key]?.let { (list, t) ->
            if (System.currentTimeMillis() - t < cacheMin * 60_000) return list
        }
        val url = "https://music.163.com/api/playlist/detail?id=$playlistId"
        val json = JSONObject(get(url, "https://music.163.com"))
        if (json.optInt("code", -1) != 200) throw IOException("榜单加载失败")
        val tracks = json.optJSONObject("result")?.optJSONArray("tracks") ?: throw IOException("榜单为空")
        val out = ArrayList<Song>()
        for (i in 0 until tracks.length()) {
            val s = tracks.optJSONObject(i) ?: continue
            val name = s.optString("name").trim()
            if (name.isBlank()) continue
            val ar = StringBuilder()
            s.optJSONArray("artists")?.let { a ->
                for (j in 0 until a.length()) {
                    val n = a.optJSONObject(j)?.optString("name").orEmpty()
                    if (n.isBlank()) continue
                    if (ar.isNotEmpty()) ar.append("/")
                    ar.append(n)
                }
            }
            out.add(
                Song(
                    title = cleanTitle(name),
                    artist = ar.toString().ifBlank { "未知歌手" },
                    durationMs = s.optLong("duration", 0L),
                    album = s.optJSONObject("album")?.optString("name").orEmpty(),
                    chart = key,
                )
            )
        }
        if (out.isEmpty()) throw IOException("榜单无有效单曲")
        neCache[key] = out to System.currentTimeMillis()
        return out
    }

    /** 打开某个榜单/分类，返回规范化歌曲列表。 */
    fun load(sectionId: String, forceRefresh: Boolean = false): List<Song> {
        val sec = SECTIONS.firstOrNull { it.id == sectionId } ?: throw IOException("未知分类")
        if (forceRefresh) { qqCache.clear(); neCache.clear() }
        return when (sec.source) {
            ChartSource.QQ -> loadQQ(sectionId.removePrefix("qq"))
            ChartSource.NETEASE -> loadNetease(sectionId.removePrefix("ne"))
        }
    }

    /**
     * 清洗歌名：去掉 (Live) / [原唱] / 歌手后缀 之类的噪音，只留能用于检索的主标题。
     * 注意这里不删括号内容里的关键信息，只做轻度规整。
     */
    fun cleanTitle(raw: String): String {
        var s = raw
        // 全角括号统一
        s = s.replace('（', '(').replace('）', ')')
        // 去掉常见后缀
        val dropSuffix = listOf(
            "(Live)", "(live)", "(LIVE)", "(现场版)", "(翻唱)", "(cover)", "(Cover)",
            "(伴奏)", "(消音版)", "(DJ版)", "(DJ 版)", "(Remix)", "(remix)",
            "(女声版)", "(男声版)", "(完整版)", "(纯享版)", "(清风版)",
        )
        for (d in dropSuffix) s = s.replace(d, "")
        // 去掉 “- 歌手” 这类尾巴
        s = s.replace(Regex("\\s*-\\s*[^-]{1,20}$"), "")
        s = s.replace(Regex("\\s+"), " ").trim()
        // 清理首尾标点
        s = s.trim(' ', '-', '_', '|', '/', '.', ',', ':')
        return s.ifBlank { raw.trim() }
    }

    /**
     * 在线搜索：把用户输入当歌名/歌手，先用 QQ 音乐搜出规范歌曲，再落到「歌名+歌手」。
     * 这样搜到的结果同样是规范歌名歌手，而不是 B 站的视频标题。
     */
    /**
     * 在线搜索：把用户输入当歌名/歌手，先用 QQ 音乐搜出规范歌曲，再落到「歌名+歌手」。
     *
     * QQ 音乐搜索接口每页最多 30 条（n=30），搜歌手时一页远远不够（周杰伦有几百首），
     * 所以这里按页拉取，直到凑够 want 首或没有更多结果。
     */
    fun searchOnline(query: String, want: Int = 120): List<Song> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val out = LinkedHashMap<String, Song>()     // key = 歌名|歌手，天然去重
        val pageSize = 30
        val maxPages = ((want + pageSize - 1) / pageSize).coerceIn(1, 8)
        var lastErr: Exception? = null

        for (page in 1..maxPages) {
            if (out.size >= want) break
            val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp" +
                    "?p=$page&n=$pageSize&w=" + enc(q) + "&format=json&cr=1&new_json=1"
            try {
                val json = JSONObject(get(url, "https://y.qq.com/"))
                val songObj = json.optJSONObject("data")?.optJSONObject("song")
                val list = songObj?.optJSONArray("list") ?: break
                if (list.length() == 0) break
                for (i in 0 until list.length()) {
                    val s = list.optJSONObject(i) ?: continue
                    val name = s.optString("title").ifBlank { s.optString("songname") }.trim()
                    if (name.isBlank()) continue
                    val sb = StringBuilder()
                    val singers = s.optJSONArray("singer")
                    if (singers != null) {
                        for (j in 0 until singers.length()) {
                            val n = singers.optJSONObject(j)?.optString("name").orEmpty()
                            if (n.isBlank()) continue
                            if (sb.isNotEmpty()) sb.append("/")
                            sb.append(n)
                        }
                    }
                    val title = cleanTitle(name)
                    val artist = sb.toString().ifBlank { "未知歌手" }
                    val key = title + "|" + artist
                    if (out.containsKey(key)) continue
                    out[key] = Song(
                        title = title,
                        artist = artist,
                        durationMs = s.optInt("interval", 0).toLong() * 1000L,
                        album = s.optJSONObject("album")?.optString("name").orEmpty(),
                        chart = "search",
                    )
                }
                // 这一页没带来新歌就停止，避免无意义翻页
                if (list.length() < pageSize) break
            } catch (e: Exception) {
                lastErr = e
                if (out.isEmpty()) throw IOException("搜索失败：${e.message}")
                break
            }
        }
        if (out.isEmpty() && lastErr != null) throw IOException("搜索失败：${lastErr.message}")
        return out.values.toList()
    }



    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
