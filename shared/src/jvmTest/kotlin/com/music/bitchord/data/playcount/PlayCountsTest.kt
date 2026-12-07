package com.music.bitchord.data.playcount

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayCountsTest {
    @BeforeTest
    fun reset() = PlayCounts.clear()

    @Test
    fun `a search row has its plays in the subtitle`() {
        val parts = listOf("Avril Lavigne", "Let Go", "4:05", "1.5B plays")
        assertEquals("1.5B plays", PlayCounts.youtubePlays(parts, emptyList()))
    }

    @Test
    fun `an album row has its plays in a later column`() {
        assertEquals("4.8M plays", PlayCounts.youtubePlays(emptyList(), listOf("4.8M plays")))
        assertEquals("4,8 Mio. Wiedergaben", PlayCounts.youtubePlays(emptyList(), listOf("4,8 Mio. Wiedergaben")))
    }

    @Test
    fun `a name, a year, a runtime and a different tally are not plays`() {
        assertNull(PlayCounts.youtubePlays(listOf("21 Savage", "3:12"), emptyList()))
        assertNull(PlayCounts.youtubePlays(listOf("Song", "50 Cent", "13 songs"), listOf("1989", "3:12", "13 songs")))
        assertNull(PlayCounts.youtubePlays(emptyList(), listOf("Let Go", "1 hour, 4 minutes")))
    }

    @Test
    fun `an English tally is read as a number`() {
        assertEquals(4_800_000L, PlayCounts.tallyNumber("4.8M plays"))
        assertEquals(1_500_000_000L, PlayCounts.tallyNumber("1.5B plays"))
        assertEquals(25_000_000L, PlayCounts.tallyNumber("25M plays"))
        assertEquals(12_000L, PlayCounts.tallyNumber("12K views"))
        assertEquals(1_234L, PlayCounts.tallyNumber("1,234 plays"))
        assertEquals(950L, PlayCounts.tallyNumber("950 plays"))
    }

    @Test
    fun `a tally in a different language is not read as a number`() {
        assertNull(PlayCounts.tallyNumber("4,8 Mio. Wiedergaben"))
        assertNull(PlayCounts.tallyNumber("480万 回再生"))
    }

    @Test
    fun `a new count changes the version and the same count does not`() {
        val start = PlayCounts.version.value
        PlayCounts.noteSpotify("a", 5)
        assertEquals(start + 1, PlayCounts.version.value)
        PlayCounts.noteSpotify("a", 5)
        assertEquals(start + 1, PlayCounts.version.value)
        PlayCounts.noteYouTube("a", "5 plays")
        assertEquals(start + 2, PlayCounts.version.value)
    }

    @Test
    fun `titles are the same without case, accents, punctuation and guests`() {
        assertTrue(PlayCounts.sameTitle("Sk8er Boi", "SK8ER BOI"))
        assertTrue(PlayCounts.sameTitle("Déjà Vu", "Deja Vu"))
        assertTrue(PlayCounts.sameTitle("Hero (feat. Josey Scott)", "Hero"))
        assertTrue(PlayCounts.sameTitle("Bois Lie [with Machine Gun Kelly]", "Bois Lie (feat. Machine Gun Kelly)"))
    }

    @Test
    fun `a different version is not the same title`() {
        assertFalse(PlayCounts.sameTitle("Complicated", "Complicated (Live)"))
        assertFalse(PlayCounts.sameTitle("damn! (with Chad Kroeger) [Remix]", "damn!"))
        assertFalse(PlayCounts.sameTitle("", ""))
    }

    @Test
    fun `Spotify is only a choice with a Spotify account`() {
        assertEquals(listOf(PlayCountSource.OFF, PlayCountSource.YOUTUBE), PlayCountSource.choices(false))
        assertEquals(PlayCountSource.YOUTUBE, PlayCountSource.SPOTIFY.effective(false))
        assertEquals(PlayCountSource.SPOTIFY, PlayCountSource.SPOTIFY.effective(true))
        assertEquals(PlayCountSource.OFF, PlayCountSource.OFF.effective(false))
    }
}
