package com.urchi.jarvis

import java.net.HttpURLConnection
import java.net.URL

/**
 * Finds the newest video of a YouTube channel without an API key and without a hardcoded channel ID.
 *
 * Steps:
 * 1. Turn a handle (e.g. "@edisonpts") into the channel's page URL.
 * 2. Read the channel ID from that page (the page embeds it as "channelId").
 * 3. Read the public Atom feed (youtube.com/feeds/videos.xml?channel_id=...), newest entry first.
 *
 * Both the page format and the feed format are not guaranteed by YouTube, so the parsers are kept
 * small and tested on synthetic input. Live behavior has not been verified from a device.
 */
object YoutubeLatestVideo {

    private val CHANNEL_ID_REGEX = Regex("\"channelId\"\\s*:\\s*\"(UC[A-Za-z0-9_-]{22})\"")
    private val CHANNEL_ID_META_REGEX = Regex("itemprop=\"channelId\"\\s+content=\"(UC[A-Za-z0-9_-]{22})\"")

    /** Turns "@EdisonPTS", "edisonpts" or "https://www.youtube.com/@edisonpts" into "edisonpts". */
    fun normalizeHandle(input: String): String? {
        var s = input.trim()
        s = s.substringAfter("youtube.com/", s).substringBefore('?').substringBefore('/')
        s = s.removePrefix("@").trim()
        if (s.isEmpty() || !s.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }) return null
        return s.lowercase()
    }

    fun channelPageUrl(handle: String): String = "https://www.youtube.com/@$handle"

    fun feedUrl(channelId: String): String =
        "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"

    fun watchUrl(videoId: String): String = "https://www.youtube.com/watch?v=$videoId"

    /** Returns the channel ID found in a channel page's HTML, or null. */
    fun parseChannelId(pageHtml: String): String? =
        CHANNEL_ID_META_REGEX.find(pageHtml)?.groupValues?.get(1)
            ?: CHANNEL_ID_REGEX.find(pageHtml)?.groupValues?.get(1)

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

    private fun get(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android) JARVIS")
        }
        try {
            val status = conn.responseCode
            if (status !in 200..299) error("HTTP $status for $url")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Network call. Must not run on the main thread. Input may be a handle, a name with @, or a channel URL. */
    fun fetchLatestByHandle(input: String): Result<Pair<String, String>> = runCatching {
        val handle = normalizeHandle(input) ?: error("Not a valid channel handle: $input")
        val channelId = parseChannelId(get(channelPageUrl(handle)))
            ?: error("Channel ID not found on the channel page")
        parseLatest(get(feedUrl(channelId))) ?: error("Feed has no video entries")
    }
}
