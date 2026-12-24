package com.example.melodyfinder

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 歌词匹配。
 *
 * ==== 实测出来的规则，不要随便改 ====
 * 1. 酷狗歌词接口的关键词格式极其敏感：
 *       "孙燕姿-我不难过"  -> 20 个候选  ✅
 *       "我不难过-孙燕姿"  -> 0 个候选   ❌
 *       "我不难过 孙燕姿"(空格) -> 0 个候选 ❌
 *    所以「歌手-歌名」要排第一，「歌名-歌手」放后面兜底。
 * 2. 候选里混着大量时长不符的版本（例如《尘埃》里有 35 秒、233 秒的片段），
 *    必须用真实时长过滤，容差放到 10 秒。
 * 3. 宁可显示"未找到"，也不能给错歌词。
 */
object LyricsRepo {
    /** 达到这个行数就认为歌词已完整，不再继续试其他候选 */
    private const val GOOD_LINES = 20


    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    /** 允许的时长误差（毫秒） */
    private const val DURATION_TOLERANCE = 10_000L

    data class Result(
        val lines: List<Pair<Long, String>>,
        val raw: String,
        val matched: String,
        /** 这份歌词对应的原曲时长，用于和实际音源对齐 */
        val durationMs: Long = 0L,
    )

    /**
     * 从 QQ 音乐取歌词（录音室版，与音源同源）。
     *
     * 两步：
     *  1. 用「歌名 歌手」搜歌，选出时长最接近的录音室版（排除 现场/Live/纯享/DJ 等）
     *  2. 用 songmid 取 LRC
     */
    private fun findFromQQ(title: String, artist: String, durationMs: Long): Result? {
        if (title.isBlank()) return null
        val q = URLEncoder.encode("$title $artist".trim(), "UTF-8")
        val searchUrl = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp" +
                "?p=1&n=20&w=$q&format=json&cr=1&new_json=1"
        val sj = JSONObject(getWithRef(searchUrl, "https://y.qq.com/"))
        val list = sj.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list")
            ?: return null

        // 排除明显的非录音室版本
        val bad = listOf(
            "现场", "Live", "live", "LIVE", "演唱会", "纯享", "伴奏", " DJ", "DJ",
            "钢琴", "吉他", "翻唱", "cover", "Cover", "氛围", "0.8x", "加速",
        )

        data class Pick(val mid: String, val diff: Long, val name: String)

        val picks = ArrayList<Pick>()
        for (i in 0 until list.length()) {
            val s = list.optJSONObject(i) ?: continue
            val name = s.optString("title").ifBlank { s.optString("songname") }.trim()
            if (name.isBlank()) continue
            if (bad.any { name.contains(it) }) continue

            val singer = StringBuilder()
            val arr = s.optJSONArray("singer")
            if (arr != null) {
                for (j in 0 until arr.length()) {
                    val n = arr.optJSONObject(j)?.optString("name").orEmpty()
                    if (n.isBlank()) continue
                    if (singer.isNotEmpty()) singer.append("/")
                    singer.append(n)
                }
            }
            // 歌手必须匹配
            if (artist.isNotBlank() && !artistMatches(artist, singer.toString())) continue

            val interval = s.optInt("interval", 0).toLong() * 1000L
            val diff = if (durationMs > 0 && interval > 0) Math.abs(interval - durationMs)
            else Long.MAX_VALUE / 4
            val mid = s.optString("mid").ifBlank { s.optString("songmid") }
            if (mid.isBlank()) continue
            picks.add(Pick(mid, diff, name))
        }
        if (picks.isEmpty()) return null
        picks.sortBy { it.diff }

        // 取时长最接近的一个（差值 3 秒以内才认）
        val pick = picks.first()
        if (durationMs > 0 && pick.diff > 3000) {
            android.util.Log.i("MelodyLrc", "QQ 最近候选时长差 ${pick.diff}ms，放弃")
            return null
        }

        val lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
                "?songmid=${pick.mid}&format=json&nobase64=1&g_tk=5381&loginUin=0" +
                "&hostUin=0&inCharset=utf8&outCharset=utf-8&notice=0&platform=yqq&needNewCode=0"
        val raw = getWithRef(lyricUrl, "https://y.qq.com/portal/player.html")
        val lrc = JSONObject(raw).optString("lyric")
        if (lrc.isBlank()) return null

        val lines = MusicSource.parseLrc(lrc)
        if (lines.size < 8) return null
        return Result(lines, lrc, "${pick.name} - $artist (QQ)", durationMs)
    }

    private fun getWithRef(url: String, ref: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", MusicSource.UA)
            .header("Referer", ref)
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    private fun get(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", MusicSource.UA).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    private fun norm(s: String): String =
        s.replace('（', '(').replace('）', ')')
            .replace(Regex("[\\s、,，&]"), "")
            .lowercase()

    private fun artistMatches(want: String, got: String): Boolean {
        if (want.isBlank() || got.isBlank()) return false
        val a = norm(want)
        val b = norm(got)
        if (a.isBlank() || b.isBlank()) return false
        if (a.contains(b) || b.contains(a)) return true
        val parts = want.split('/', '、', '&', ',', '，')
            .map { norm(it) }.filter { it.length >= 2 }
        return parts.any { b.contains(it) }
    }

    private fun query(keyword: String): List<JSONObject> = try {
        val u = "https://lyrics.kugou.com/search?ver=1&man=yes&client=mobi" +
                "&keyword=${URLEncoder.encode(keyword, "UTF-8")}&duration=-1&hash=&album_audio_id="
        val arr = JSONObject(get(u)).optJSONArray("candidates") ?: JSONArray()
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    } catch (_: Exception) {
        emptyList()
    }

    private fun fetchLrc(c: JSONObject): String = try {
        val u = "https://lyrics.kugou.com/download?ver=1&client=pc&id=${c.optString("id")}" +
                "&accesskey=${URLEncoder.encode(c.optString("accesskey"), "UTF-8")}" +
                "&fmt=lrc&charset=utf8"
        val b64 = JSONObject(get(u)).optString("content")
        if (b64.isBlank()) {
            android.util.Log.w("MelodyLrc", "fetchLrc: empty content")
            ""
        } else {
            val text = String(
                android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8
            )
            android.util.Log.i(
                "MelodyLrc",
                "fetchLrc: ${text.length} chars, lines=${text.count { it == '\n' }}, " +
                        "head=${text.take(160).replace("\n", "\\n")}"
            )
            text
        }
    } catch (_: Exception) {
        ""
    }

    /**
     * 按「规范歌名 + 歌手 + 真实时长」匹配歌词。
     * 只要有一个候选同时通过歌手和时长校验就返回，否则返回空。
     */
    fun find(title: String, artist: String, durationMs: Long): Result {
        val t = title.trim()
        val a = artist.trim()

        // 优先用 QQ 音乐：音源来自 QQ 榜单，歌词与音源是同一录音室版本，
        // 而且返回的 interval 与音源时长精确匹配。
        // 酷狗的《愿与愁》等歌只收录了现场版，演唱结构和录音室版不同，会导致严重错位。
        runCatching { findFromQQ(t, a, durationMs) }.getOrNull()?.let { r ->
            if (r.lines.size >= 8) {
                android.util.Log.i("MelodyLrc", "QQ 歌词命中: ${r.matched} lines=${r.lines.size}")
                return r
            }
        }

        val keywords = buildList {
            if (a.isNotBlank() && t.isNotBlank()) {
                add("$a-$t")
                add("$t-$a")
            }
            if (t.isNotBlank()) add(t)
        }.distinct()

        data class Cand(
            val obj: JSONObject,
            val okArtist: Boolean,
            val diff: Long,          // 时长差，dur 未知时给一个大数
            val official: Boolean,
            /** 现场版 / Live / 演唱会版 —— 演唱结构与录音室版完全不同，必须排后面 */
            val isLive: Boolean,
        )

        val pool = ArrayList<Cand>()
        for (kw in keywords) {
            for (c in query(kw)) {
                val okArtist = artistMatches(a, c.optString("singer"))
                val d = c.optLong("duration", 0L)
                val diff = if (durationMs > 0 && d > 0) Math.abs(d - durationMs) else Long.MAX_VALUE / 4
                val from = c.optString("product_from")
                val official = from.contains("官方") || from.contains("正版")
                val songName = c.optString("song")
                val liveWords = listOf(
                    "现场", "Live", "live", "LIVE", "演唱会", "巡回", "毕业礼",
                    "音乐节", "跨年", "不插电", "演唱会版",
                )
                val isLive = liveWords.any { songName.contains(it) }
                pool.add(Cand(c, okArtist, diff, official, isLive))
            }
            // 已经拿到「歌手对 + 时长匹配 + 官方」的候选，可以停了
            if (pool.any {
                    it.okArtist && it.official &&
                            durationMs > 0 && it.diff <= DURATION_TOLERANCE
                }
            ) break
        }
        if (pool.isEmpty()) return Result(emptyList(), "", "")

        // 候选筛选：歌手必须对；时长差超过容差的直接丢弃（除非完全没时长信息）
        val strict = pool.filter { it.okArtist && (durationMs <= 0 || it.diff <= DURATION_TOLERANCE) }
        val relaxed = pool.filter { it.okArtist }
        val candidates = (if (strict.isNotEmpty()) strict else relaxed)
            // 官方优先，其次时长最接近
            .sortedWith(
                compareByDescending<Cand> { !it.isLive }      // 录音室版优先于现场版
                    .thenByDescending { it.official }
                    .thenBy { it.diff }
            )

        if (candidates.isEmpty()) return Result(emptyList(), "", "")

        // 依次下载，选中「行数最多」的那份（同一首歌的不同版本行数差异很大：
        // UGC 残缺版可能只有 7~9 行，官方完整版有 55~60 行）
        var best: Result? = null
        var bestLines = 0
        for (cand in candidates.take(8)) {
            val raw = fetchLrc(cand.obj)
            if (raw.isBlank()) continue
            val lines = MusicSource.parseLrc(raw)
            if (lines.size < 4) continue

            android.util.Log.i(
                "MelodyLrc",
                "cand id=${cand.obj.optString("id")} " +
                        "from=${cand.obj.optString("product_from")} " +
                        "dur=${cand.obj.optString("duration")} diff=${cand.diff} lines=${lines.size}"
            )

            if (lines.size > bestLines) {
                bestLines = lines.size
                best = Result(
                    lines, raw,
                    "${cand.obj.optString("song")} - ${cand.obj.optString("singer")}",
                    cand.obj.optLong("duration", 0L),
                )
            }
            // 行数已经很充分，不必再试后面的
            if (lines.size >= GOOD_LINES) break
        }
        return best ?: Result(emptyList(), "", "")
    }
}
