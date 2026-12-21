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

    @Test
    fun parseLatestReturnsFirstEntry() {
        assertEquals("AAAAAAAAAAA" to "Newest sample title", YoutubeLatestVideo.parseLatest(sampleFeed))
    }

    @Test
    fun parseLatestReturnsNullWithoutEntries() {
        assertNull(YoutubeLatestVideo.parseLatest("<feed><title>empty</title></feed>"))
    }

    @Test
    fun aliasesResolveToChannelIdCaseInsensitive() {
        val id = "UCrpt82vHWIWZSHtNQxncPrg"
        assertEquals(id, YoutubeLatestVideo.channelIdFor("Edison PTS"))
        assertEquals(id, YoutubeLatestVideo.channelIdFor("  EDISONPTS "))
        assertEquals(id, YoutubeLatestVideo.channelIdFor("эд"))
    }

    @Test
    fun unknownNameHasNoChannel() {
        assertNull(YoutubeLatestVideo.channelIdFor("некий канал"))
    }

    @Test
    fun urlsAreBuiltFromIds() {
        assertEquals(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCx",
            YoutubeLatestVideo.feedUrl("UCx")
        )
        assertEquals("https://www.youtube.com/watch?v=abc", YoutubeLatestVideo.watchUrl("abc"))
    }
}
