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
    )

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
        if (b64.isBlank()) "" else String(
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8
        )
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

        // 关键词顺序：歌手-歌名 优先（实测命中率最高）
        val keywords = buildList {
            if (a.isNotBlank() && t.isNotBlank()) {
                add("$a-$t")
                add("$t-$a")
            }
            if (t.isNotBlank()) add(t)
        }.distinct()

        data class Cand(val obj: JSONObject, val okArtist: Boolean, val diff: Long)

        val pool = ArrayList<Cand>()
        for (kw in keywords) {
            for (c in query(kw)) {
                val okArtist = artistMatches(a, c.optString("singer"))
                val d = c.optLong("duration", 0L)
                val diff = if (durationMs > 0 && d > 0) Math.abs(d - durationMs) else Long.MAX_VALUE / 4
                pool.add(Cand(c, okArtist, diff))
            }
            // 已经有「歌手对 + 时长在容差内」的，不用再查后面的关键词
            if (pool.any { it.okArtist && durationMs > 0 && it.diff <= DURATION_TOLERANCE }) break
            // 没有时长信息时，只要歌手对上就够
            if (durationMs <= 0 && pool.any { it.okArtist }) break
        }
        if (pool.isEmpty()) return Result(emptyList(), "", "")

        // 只接受「歌手核验通过 + 时长在容差内」的候选
        val usable = pool.filter { it.okArtist && (durationMs <= 0 || it.diff <= DURATION_TOLERANCE) }
            .sortedBy { it.diff }
        if (usable.isEmpty()) return Result(emptyList(), "", "")

        // 依次尝试，直到拿到带时间轴的歌词
        for (cand in usable.take(5)) {
            val raw = fetchLrc(cand.obj)
            if (raw.isBlank()) continue
            val lines = MusicSource.parseLrc(raw)
            if (lines.size < 4) continue
            return Result(
                lines, raw,
                "${cand.obj.optString("song")} - ${cand.obj.optString("singer")}"
            )
        }
        return Result(emptyList(), "", "")
    }
}
