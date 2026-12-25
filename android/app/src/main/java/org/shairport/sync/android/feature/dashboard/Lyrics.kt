// SPDX-License-Identifier: MIT
package org.shairport.sync.android.feature.dashboard

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/** 用于匹配歌词的原始曲目信息。 */
internal data class LyricsTrack(
    /** 歌名。 */
    val title: String,
    /** 歌手。 */
    val artist: String,
    /** 总时长（毫秒）。 */
    val duration: Long
) {
    private fun difference(record: JSONObject): Double {
        val seconds = record.optDouble("duration")
        return if (seconds > 0) abs(seconds * 1000 - duration) else Double.POSITIVE_INFINITY
    }

    /** 直接查询校验全部字段，单项搜索只按时差选取可用的同步歌词。 */
    suspend fun loadLyrics(
        request: (String) -> String? = ::fetchLyricsJson
    ): List<Lyric> = withContext(Dispatchers.IO) {
        val track = URLEncoder.encode(title, "UTF-8")
        val performer = URLEncoder.encode(artist, "UTF-8")
        fun fetch(path: String): String? {
            ensureActive()
            val response = request(path)
            ensureActive()
            return response
        }

        fun search(query: String): List<Lyric> {
            val results = JSONArray(fetch("search?$query") ?: return emptyList())
            return (0 until results.length()).mapNotNull { results.optJSONObject(it) }
                .filter { difference(it) <= 2000 }
                .sortedBy(::difference)
                .firstNotNullOfOrNull { record ->
                    parseLyrics(record.optString("syncedLyrics")).takeIf { it.isNotEmpty() }
                }.orEmpty()
        }

        try {
            val query = "track_name=$track&artist_name=$performer&duration=${(duration + 500) / 1000}"
            val direct = fetch("get?$query")?.let { JSONObject(it) }
            if (direct != null && difference(direct) <= 2000 &&
                title.equals(direct.optString("trackName").trim(), true) &&
                artist.equals(direct.optString("artistName").trim(), true)
            ) {
                val lines = parseLyrics(direct.optString("syncedLyrics"))
                if (lines.isNotEmpty()) return@withContext lines
            }
            // 搜索接口要求提供 q 或 track_name，第三轮仅使用歌手名作为关键词。
            search("track_name=$track").ifEmpty { search("q=$performer&artist_name=$performer") }
        } catch (_: Exception) {
            ensureActive()
            emptyList()
        }
    }
}

/** 单句同步歌词。 */
internal data class Lyric(
    /** 起始毫秒。 */
    val time: Long,
    /** 歌词正文。 */
    val text: String
)

private val timestamp = Regex("""\[(\d{1,5}):([0-5]\d)(?:[.:](\d{1,3}))?]""")

/** 展开多时间戳，同一时刻的原文和翻译一起展示。 */
internal fun parseLyrics(raw: String): List<Lyric> {
    val lines = sortedMapOf<Long, String>()
    for (line in raw.lineSequence()) {
        val tags = timestamp.findAll(line).toList()
        val text = line.substring((tags.lastOrNull() ?: continue).range.last + 1).trim()
        if (text.isEmpty()) continue
        for (tag in tags) {
            val (minutes, seconds, fraction) = tag.destructured
            val time = minutes.toLong() * 60000 + seconds.toLong() * 1000 + fraction.padEnd(3, '0').toLong()
            lines[time] = lines[time]?.let { "$it\n$text" } ?: text
        }
    }
    return lines.map { Lyric(it.key, it.value) }
}

/** 二分定位已开始的最后一句，首句前返回负一。 */
internal fun List<Lyric>.activeLine(position: Long): Int =
    binarySearchBy(position) { it.time }.let { if (it >= 0) it else -it - 2 }

private fun fetchLyricsJson(path: String): String? {
    val connection = URL("https://lrclib.net/api/$path").openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 4000
        connection.readTimeout = 6000
        connection.setRequestProperty("User-Agent", "ShairportSyncAndroid (https://github.com/Pixelw/shairport-sync-android)")
        when (connection.responseCode) {
            404 -> null
            200 -> connection.inputStream.bufferedReader().use { it.readText() }
            else -> error("歌词服务不可用")
        }
    } finally {
        connection.disconnect()
    }
}
