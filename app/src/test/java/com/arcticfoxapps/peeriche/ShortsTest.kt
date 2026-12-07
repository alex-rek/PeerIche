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
}
