package com.arcticfoxapps.peeriche

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechSubtitlesTest {
    private fun file(url: String, resolution: Int, size: Long, video: Boolean) =
        VideoFile(fileUrl = url, resolution = Resolution(resolution), size = size, hasVideo = video)

    @Test fun audioOnlyFilesAreReadFirst() {
        val video = Video(files = listOf(file("https://a.example/720.mp4", 720, 500, true), file("https://a.example/audio.mp4", 0, 20, false)),
            streamingPlaylists = listOf(StreamingPlaylist(files = listOf(file("https://a.example/0-fragmented.mp4", 0, 10, false)))))
        assertEquals("https://a.example/audio.mp4", video.speechAudioUrl())
    }

    @Test fun withoutAudioOnlyTheSmallestFileIsRead() {
        val video = Video(streamingPlaylists = listOf(StreamingPlaylist(files = listOf(
            file("https://a.example/720-fragmented.mp4", 720, 300, true), file("https://a.example/144-fragmented.mp4", 144, 40, true)))))
        assertEquals("https://a.example/144-fragmented.mp4", video.speechAudioUrl())
        assertNull(Video().speechAudioUrl())
    }

    @Test fun cuesStayUntilTheNextOneStarts() {
        val cues = emptyList<SpeechCue>()
            .withSpeechCue(SpeechCue(5_000, 7_000, "Second", ""))
            .withSpeechCue(SpeechCue(1_000, 4_800, "First", ""))
        assertEquals(listOf("First", "Second"), cues.map { it.text })
        assertEquals(5_000L, cues[0].endMs)
        assertEquals(7_800L, cues[1].endMs)
        assertEquals("First", SubtitleCueAdapter.current(cues, 4_900)?.text)
    }

    @Test fun recognizedTextIsTidied() {
        assertEquals("Привет мир", speechText("  привет   мир "))
    }
}

class HlsLayoutTest {
    private val playlist = """
        #EXTM3U
        #EXT-X-VERSION:7
        #EXT-X-TARGETDURATION:5
        #EXT-X-MAP:URI="abc-360-fragmented.mp4",BYTERANGE="1396@0"
        #EXTINF:4.000000,
        #EXT-X-BYTERANGE:151011@1396
        abc-360-fragmented.mp4
        #EXTINF:4.000000,
        #EXT-X-BYTERANGE:159259@152407
        abc-360-fragmented.mp4
        #EXTINF:2.500000,
        #EXT-X-BYTERANGE:145925
        abc-360-fragmented.mp4
        #EXT-X-ENDLIST
    """.trimIndent()

    @Test fun fragmentsKeepTheirStartAndOffset() {
        val layout = parseHlsLayout(playlist)!!
        assertEquals(1396L, layout.headerLength)
        assertEquals(listOf(HlsSegment(0, 1396), HlsSegment(4_000, 152_407), HlsSegment(8_000, 311_666)), layout.segments)
        assertNull(parseHlsLayout("#EXTM3U"))
    }

    @Test fun thePlaylistIsNamedAfterTheFile() {
        val file = "https://cdn.example/hls/uuid/abc-360-fragmented.mp4"
        val video = Video(streamingPlaylists = listOf(StreamingPlaylist("https://cdn.example/hls/uuid/master.m3u8",
            listOf(VideoFile(fileUrl = file, resolution = Resolution(360))))))
        assertEquals("https://cdn.example/hls/uuid/abc-360.m3u8", video.speechAudioPlaylist(file))
        assertNull(video.speechAudioPlaylist("https://cdn.example/web/abc-360.mp4"))
    }
}

class SpeechLinesTest {
    private val text = "for our purposes it doesn't really matter what you pick and I'm not going to beat that dead horse to death today"

    @Test fun shortSpeechIsOneLine() {
        assertEquals(listOf(SpeechCue(1_000, 3_000, "Hello there", "")), speechLines("hello there", emptyList(), emptyList(), 1_000, 3_000))
    }

    @Test fun longSpeechIsSplitWhereTheWordsWereSpoken() {
        val words = text.split(' ')
        val tokens = words.map { "▁$it" }
        val times = words.indices.map { it * 0.5f }
        val lines = speechLines(text, tokens, times, 10_000, 30_000)
        assertEquals(2, lines.size)
        assertTrue(lines.all { it.text.length <= 84 })
        assertEquals(text, lines.joinToString(" ") { it.text }.replaceFirstChar { it.lowercase() })
        assertEquals(10_000L, lines[0].startMs)
        assertEquals(lines[1].startMs, lines[0].endMs)
        assertEquals(10_000L + words.indexOf(lines[1].text.substringBefore(' ')) * 500L, lines[1].startMs)
        assertEquals(30_000L, lines[1].endMs)
    }

    @Test fun withoutTokenTimesTimeIsSharedByLength() {
        val lines = speechLines(text, emptyList(), emptyList(), 0, 11_200)
        assertEquals(2, lines.size)
        assertTrue(lines[1].startMs in 1..11_199)
    }
}

class SpeechSubtitlesOptionTest {
    @Test fun offUntilTurnedOnAndKeptAfterwards() {
        assertEquals(false, AppOptions().speechSubtitles)
        assertEquals(false, restoredAppOptions("""{"autoplay":true}""").speechSubtitles)
        assertEquals(true, restoredAppOptions(com.google.gson.Gson().toJson(AppOptions(speechSubtitles = true))).speechSubtitles)
    }
}

class SpeechSourceLanguageTest {
    @Test fun aVideoInAHeardLanguageIsTranslatedFromIt() {
        assertEquals("ru", Video(language = VideoLanguage("ru", "Russian")).speechSourceLanguage())
        assertEquals("en", Video(language = VideoLanguage("en-US", "English")).speechSourceLanguage())
        assertNull(Video(language = VideoLanguage("ja", "Japanese")).speechSourceLanguage())
        assertNull(Video().speechSourceLanguage())
    }
}
