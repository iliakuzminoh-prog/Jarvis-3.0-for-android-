package com.urchi.jarvis

import java.net.HttpURLConnection
import java.net.URL

/**
 * Finds the newest video of a known YouTube channel without an API key.
 *
 * Uses the public per-channel Atom feed (youtube.com/feeds/videos.xml?channel_id=...),
 * which lists recent uploads with the newest entry first. Only the channel ID is needed.
 * The feed format is not guaranteed by YouTube, so the parser is kept small and tested.
 */
object YoutubeLatestVideo {

    /** Known channel names (lowercase, normalized) mapped to YouTube channel IDs. */
    private val ALIASES: Map<String, String> = mapOf(
        "edisonpts" to "UCrpt82vHWIWZSHtNQxncPrg",
        "edison pts" to "UCrpt82vHWIWZSHtNQxncPrg",
        "эдисон" to "UCrpt82vHWIWZSHtNQxncPrg",
        "эдисон pts" to "UCrpt82vHWIWZSHtNQxncPrg",
        "эд" to "UCrpt82vHWIWZSHtNQxncPrg",
        "эдисон пиэтиэс" to "UCrpt82vHWIWZSHtNQxncPrg"
    )

    fun channelIdFor(name: String): String? = ALIASES[normalize(name)]

    internal fun normalize(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

    fun feedUrl(channelId: String): String =
        "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"

    fun watchUrl(videoId: String): String = "https://www.youtube.com/watch?v=$videoId"

    /** Returns (videoId, title) of the first entry in the feed, or null if there is none. */
    fun parseLatest(feed: String): Pair<String, String>? {
        val entry = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL)
            .find(feed)?.groupValues?.get(1) ?: return null
        val id = Regex("<yt:videoId>([^<]+)</yt:videoId>").find(entry)?.groupValues?.get(1)?.trim()
            ?: return null
        if (id.isEmpty()) return null
        val title = Regex("<title>([^<]*)</title>").find(entry)?.groupValues?.get(1)?.trim().orEmpty()
        return id to title
    }

    /** Network call. Must not run on the main thread. */
    fun fetchLatest(channelId: String): Result<Pair<String, String>> = runCatching {
        val conn = (URL(feedUrl(channelId)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
        }
        try {
            val status = conn.responseCode
            if (status !in 200..299) error("Feed returned HTTP $status")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            parseLatest(text) ?: error("Feed has no video entries")
        } finally {
            conn.disconnect()
        }
    }
}
