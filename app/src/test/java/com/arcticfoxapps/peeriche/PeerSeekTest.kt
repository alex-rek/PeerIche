package com.arcticfoxapps.peeriche

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PeerSeekTest {
    /** A result as PeerSeek returns it since its December 2026 update: plain strings for server and channel. */
    private val reply = """{"videos":[{"id":"c2eeb3dc-fe97-4f7a-a662-208968cf663e","title":"Classical Music","description":"Piano",
        "tags":["piano"],"thumbnailUrl":"https://peerseek.example/thumb.jpg","isLive":false,"views":802,"likes":13,"comments":14,
        "instance":"wiwi.video","channel":"Janet's channel","channelHandle":"lemonjanet","account":"Janet","accountHandle":"janet",
        "category":"Music","language":"en","durationSeconds":85,"publishedAt":"2021-07-09T18:58:32.426Z",
        "videoUrl":"https://wiwi.video/w/c2eeb3dc-fe97-4f7a-a662-208968cf663e","nsfw":false}],"total":1,"page":1,"size":30,"hasMore":false}"""

    @Test fun resultsKeepDurationDateAndChannel() {
        val video = Gson().fromJson(reply, PeerSeekPage::class.java).videos.single().asVideo()!!
        assertEquals("c2eeb3dc-fe97-4f7a-a662-208968cf663e", video.apiId())
        assertEquals("https://wiwi.video", video.sourceServer("https://other.example"))
        assertEquals(85L, video.duration)
        assertEquals("2021-07-09T18:58:32.426Z", video.publishedAt)
        assertEquals(802L, video.views)
        assertEquals(13L, video.likes)
        assertEquals("Janet's channel", video.channel?.displayName)
        assertEquals("lemonjanet", video.channel?.name)
        assertEquals("Janet", video.account?.displayName)
        assertFalse(video.isLive)
    }

    @Test fun olderRepliesWithObjectsStillWork() {
        val old = """{"videos":[{"uuid":"u1","name":"Old","instance":{"host":"a.example"},"channel":{"displayName":"Chan","name":"chan"}}],"total":1}"""
        val video = Gson().fromJson(old, PeerSeekPage::class.java).videos.single().asVideo()!!
        assertEquals("u1", video.apiId())
        assertEquals("Chan", video.channel?.displayName)
        assertEquals("chan", video.channel?.name)
        assertEquals(0L, video.duration)
    }
}
