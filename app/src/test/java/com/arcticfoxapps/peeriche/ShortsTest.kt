package com.arcticfoxapps.peeriche

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortsTest {
    private fun video(id: String, host: String = "a.org", seconds: Long = 30, aspect: Float? = 0.5625f, live: Boolean = false) =
        Video(uuid = id, name = id, host = host, duration = seconds, aspectRatio = aspect, isLive = live)

    @Test fun shortIsVerticalFinishedAndAtMostNinetySeconds() {
        assertTrue(video("a").isShort())
        assertTrue(video("edge", seconds = 90).isShort())
        assertFalse(video("long", seconds = 91).isShort())
        assertFalse(video("wide", aspect = 1.7778f).isShort())
        assertFalse(video("square", aspect = 1f).isShort())
        assertFalse(video("unknown", aspect = null).isShort())
        assertFalse(video("live", live = true).isShort())
        assertFalse(video("zero", seconds = 0).isShort())
    }

    @Test fun activeServerFirstThenIndexWithFewPerServer() {
        val local = listOf(video("own", host = "home.org"), video("ownWide", host = "home.org", aspect = 1.7778f))
        val global = listOf("b1", "b2", "b3", "b4").map { video(it, host = "b.org") } + video("own", host = "home.org") + video("c1", host = "c.org")
        val shorts = selectShorts(Result.success(local), Result.success(global), "https://home.org")
        assertEquals(listOf("own", "b1", "b2", "b3", "c1"), shorts.map { it.uuid })
    }

    @Test fun oneSourceFailingStillFillsTheShelf() {
        assertEquals(listOf("g"), selectShorts(Result.failure(Exception("down")), Result.success(listOf(video("g"))), "https://a.org").map { it.uuid })
        assertEquals(listOf("l"), selectShorts(Result.success(listOf(video("l"))), Result.failure(Exception("down")), "https://a.org").map { it.uuid })
        assertThrows(Exception::class.java) { selectShorts(Result.failure(Exception("a")), Result.failure(Exception("b")), "https://a.org") }
    }

    @Test fun shortsUseOneRenditionWithinTheQualityLimit() {
        fun file(height: Int, video: Boolean? = true) = VideoFile(fileUrl = "https://a.org/hls/x/$height-fragmented.mp4", resolution = Resolution(height), hasVideo = video)
        val hls = StreamingPlaylist("https://a.org/hls/x/master.m3u8", listOf(file(0, false), file(360), file(720), file(1080)))
        val short = video("a").copy(streamingPlaylists = listOf(hls))
        assertEquals(720, short.shortsResolution(0))
        assertEquals(1080, short.shortsResolution(1080))
        assertEquals(360, short.shortsResolution(480))
        assertEquals(360, short.shortsResolution(240))
        assertEquals(null, video("b").shortsResolution(0))
        assertEquals(listOf("https://a.org/hls/x/0-fragmented.mp4", "https://a.org/hls/x/720-fragmented.mp4"),
            short.shortsPrefetchFiles(720).map { it.first })
    }

    @Test fun variantPlaylistsAreReadFromTheMasterPlaylist() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",URI="a-0.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=360x640,AUDIO="audio"
            b-360.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=720x1280
            https://cdn.org/c-720.m3u8
        """.trimIndent()
        assertEquals(listOf("https://a.org/hls/x/a-0.m3u8", "https://a.org/hls/x/b-360.m3u8", "https://cdn.org/c-720.m3u8"),
            hlsVariantPlaylists("https://a.org/hls/x/master.m3u8", master))
    }
}
