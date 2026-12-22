package com.urchi.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YoutubeLatestVideoTest {

    private val sampleFeed = """
        <?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
          <title>Sample channel</title>
          <entry>
            <id>yt:video:AAAAAAAAAAA</id>
            <yt:videoId>AAAAAAAAAAA</yt:videoId>
            <title>Newest sample title</title>
          </entry>
          <entry>
            <id>yt:video:BBBBBBBBBBB</id>
            <yt:videoId>BBBBBBBBBBB</yt:videoId>
            <title>Older sample title</title>
          </entry>
        </feed>
    """.trimIndent()

    private val sampleId = "UCabcdefghijklmnopqrstuv"

    @Test
    fun parseLatestReturnsFirstEntry() {
        assertEquals("AAAAAAAAAAA" to "Newest sample title", YoutubeLatestVideo.parseLatest(sampleFeed))
    }

    @Test
    fun parseLatestReturnsNullWithoutEntries() {
        assertNull(YoutubeLatestVideo.parseLatest("<feed><title>empty</title></feed>"))
    }

    @Test
    fun parseChannelIdFromMetaTag() {
        val html = """<html><meta itemprop="channelId" content="$sampleId"></html>"""
        assertEquals(sampleId, YoutubeLatestVideo.parseChannelId(html))
    }

    @Test
    fun parseChannelIdFromEmbeddedJson() {
        val html = """<script>var x = {"channelId":"$sampleId","other":1};</script>"""
        assertEquals(sampleId, YoutubeLatestVideo.parseChannelId(html))
    }

    @Test
    fun parseChannelIdReturnsNullWhenMissing() {
        assertNull(YoutubeLatestVideo.parseChannelId("<html>no channel here</html>"))
    }

    @Test
    fun normalizeHandleAcceptsCommonForms() {
        assertEquals("edisonpts", YoutubeLatestVideo.normalizeHandle("@EdisonPTS"))
        assertEquals("edisonpts", YoutubeLatestVideo.normalizeHandle("edisonpts"))
        assertEquals("edisonpts", YoutubeLatestVideo.normalizeHandle("https://www.youtube.com/@edisonpts/videos"))
    }

    @Test
    fun normalizeHandleRejectsGarbage() {
        assertNull(YoutubeLatestVideo.normalizeHandle(""))
        assertNull(YoutubeLatestVideo.normalizeHandle("@"))
        assertNull(YoutubeLatestVideo.normalizeHandle("некий канал"))
    }

    @Test
    fun urlsAreBuiltFromParts() {
        assertEquals("https://www.youtube.com/@edisonpts", YoutubeLatestVideo.channelPageUrl("edisonpts"))
        assertEquals(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCx",
            YoutubeLatestVideo.feedUrl("UCx")
        )
        assertEquals("https://www.youtube.com/watch?v=abc", YoutubeLatestVideo.watchUrl("abc"))
    }
}
