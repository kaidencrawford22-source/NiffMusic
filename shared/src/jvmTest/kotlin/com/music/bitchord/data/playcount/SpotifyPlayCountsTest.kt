package com.music.bitchord.data.playcount

import com.music.bitchord.data.playcount.SpotifyPlayCounts.Hit
import com.music.bitchord.data.playcount.SpotifyPlayCounts.Row
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SpotifyPlayCountsTest {
    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun track(name: String, plays: String) =
        """{"track":{"name":"$name","playcount":"$plays","uri":"spotify:track:x"},"uid":"u"}"""

    private fun overview(vararg tracks: String) =
        json("""{"data":{"artistUnion":{"discography":{"topTracks":{"items":[${tracks.joinToString(",")}]}}}}}""")

    private fun albumPage(total: Int, vararg tracks: String) =
        json("""{"data":{"albumUnion":{"tracksV2":{"totalCount":$total,"items":[${tracks.joinToString(",")}]}}}}""")

    /** A Spotify that answers from maps, and counts its requests. */
    private class FakeApi(
        val artistHits: List<Hit> = emptyList(),
        val albumHits: List<Hit> = emptyList(),
        val trackHits: List<Hit> = emptyList(),
        val overviews: Map<String, JsonObject> = emptyMap(),
        val albums: Map<Pair<String, Int>, JsonObject> = emptyMap(),
        val tracks: Map<String, JsonObject> = emptyMap(),
        var fails: Boolean = false,
    ) : SpotifyPlayCounts.Api {
        var requests = 0
        private fun <T> answer(value: T?): T {
            requests++
            if (fails) error("Spotify sign-in expired")
            return value ?: error("no answer")
        }
        override suspend fun artists(query: String) = answer(artistHits)
        override suspend fun albums(query: String) = answer(albumHits)
        override suspend fun tracks(query: String) = answer(trackHits)
        override suspend fun artistOverview(artistId: String) = answer(overviews[artistId])
        override suspend fun album(albumId: String, offset: Int) = answer(albums[albumId to offset])
        override suspend fun track(trackId: String) = answer(tracks[trackId])
    }

    private var clock = 0L

    @BeforeTest
    fun reset() {
        PlayCounts.clear()
        SpotifyPlayCounts.clear()
        clock = 1_000_000L
        SpotifyPlayCounts.now = { clock }
    }

    @AfterTest
    fun restore() {
        SpotifyPlayCounts.api = null
        SpotifyPlayCounts.now = System::currentTimeMillis
    }

    @Test
    fun `the artist page answer gives each popular track and its count`() {
        val tracks = SpotifyPlayCounts.parseArtistTopTracks(
            overview(track("Complicated", "1545674341"), track("Sk8er Boi", "931996040"), """{"track":{"name":"No count"}}"""),
        )
        assertEquals(
            listOf(SpotifyPlayCounts.Counted("Complicated", 1545674341L), SpotifyPlayCounts.Counted("Sk8er Boi", 931996040L)),
            tracks,
        )
        assertEquals(emptyList(), SpotifyPlayCounts.parseArtistTopTracks(json("""{"data":{"artistUnion":null}}""")))
    }

    @Test
    fun `the album and track answers are read`() {
        val (tracks, total) = SpotifyPlayCounts.parseAlbumTracks(albumPage(14, track("Cannonball", "4800000")))
        assertEquals(listOf(SpotifyPlayCounts.Counted("Cannonball", 4_800_000L)), tracks)
        assertEquals(14, total)
        assertEquals(198947520L, SpotifyPlayCounts.parseTrackCount(json("""{"data":{"trackUnion":{"playcount":"198947520"}}}""")))
        assertNull(SpotifyPlayCounts.parseTrackCount(json("""{"data":{"trackUnion":{"name":"x"}}}""")))
    }

    @Test
    fun `an artist's songs get the counts of the Spotify tracks with the same titles`() = runBlocking {
        val api = FakeApi(
            artistHits = listOf(Hit("avril", "Avril Lavigne"), Hit("tribute", "Avril Lavigne Tribute Band")),
            overviews = mapOf("avril" to overview(track("Complicated", "1545674341"), track("Girlfriend", "745017292"))),
        )
        SpotifyPlayCounts.api = api
        val rows = listOf(Row("v1", "Girlfriend", "Avril Lavigne"), Row("v2", "Complicated", "Avril Lavigne"), Row("v3", "Losing Grip", "Avril Lavigne"))
        SpotifyPlayCounts.loadArtist("Avril Lavigne", rows)
        assertEquals(745017292L, PlayCounts.spotifyCount("v1"))
        assertEquals(1545674341L, PlayCounts.spotifyCount("v2"))
        assertNull(PlayCounts.spotifyCount("v3"))
        assertEquals(2, api.requests)
        // A second page of the same artist's songs sends nothing.
        SpotifyPlayCounts.loadArtist("avril lavigne", rows + Row("v4", "Complicated", "Avril Lavigne"))
        assertEquals(2, api.requests)
        assertEquals(1545674341L, PlayCounts.spotifyCount("v4"))
    }

    @Test
    fun `of two Spotify artists with one name, the one with a song of the page is used`() = runBlocking {
        SpotifyPlayCounts.api = FakeApi(
            artistHits = listOf(Hit("other", "Nirvana"), Hit("band", "Nirvana")),
            overviews = mapOf(
                "other" to overview(track("Rainbow Chaser", "5000000")),
                "band" to overview(track("Smells Like Teen Spirit", "2400000000")),
            ),
        )
        SpotifyPlayCounts.loadArtist("Nirvana", listOf(Row("v1", "Smells Like Teen Spirit", "Nirvana")))
        assertEquals(2400000000L, PlayCounts.spotifyCount("v1"))
    }

    @Test
    fun `an artist with no Spotify artist of the same name gets no counts`() = runBlocking {
        SpotifyPlayCounts.api = FakeApi(
            artistHits = listOf(Hit("x", "Avril Lavigne Tribute Band")),
            overviews = mapOf("x" to overview(track("Complicated", "12"))),
        )
        SpotifyPlayCounts.loadArtist("Avril Lavigne", listOf(Row("v1", "Complicated", "Avril Lavigne")))
        assertNull(PlayCounts.spotifyCount("v1"))
    }

    @Test
    fun `an album's tracks get their counts, from all pages of the album`() = runBlocking {
        val api = FakeApi(
            albumHits = listOf(Hit("wrong", "Love Sux", "Somebody Else"), Hit("deluxe", "Love Sux (Deluxe)", "Avril Lavigne"), Hit("lovesux", "Love Sux", "Avril Lavigne")),
            albums = mapOf(
                ("lovesux" to 0) to albumPage(51, *Array(50) { track(if (it == 0) "Cannonball" else "Filler $it", "${4800000 - it}") }),
                ("lovesux" to 50) to albumPage(51, track("Break of a Heartache", "7000000")),
            ),
        )
        SpotifyPlayCounts.api = api
        val rows = listOf(Row("v1", "Cannonball", "Avril Lavigne"), Row("v2", "Break of a Heartache", "Avril Lavigne"), Row("v3", "Bite Me (Acoustic)", "Avril Lavigne"))
        SpotifyPlayCounts.loadAlbum("Love Sux", "Avril Lavigne", rows)
        assertEquals(4800000L, PlayCounts.spotifyCount("v1"))
        assertEquals(7000000L, PlayCounts.spotifyCount("v2"))
        assertNull(PlayCounts.spotifyCount("v3"))
        assertEquals(3, api.requests)
    }

    @Test
    fun `an album is found with more words in its Spotify name, but not from a different artist`() {
        val hits = listOf(Hit("a", "Let Go", "Somebody Else"), Hit("b", "Let Go (20th Anniversary Edition)", "Avril Lavigne"))
        assertEquals("b", SpotifyPlayCounts.pickAlbum(hits, "Let Go", "Avril Lavigne")?.id)
        assertNull(SpotifyPlayCounts.pickAlbum(hits, "Under My Skin", "Avril Lavigne"))
        assertNull(SpotifyPlayCounts.pickAlbum(listOf(Hit("a", "Let Go", "Somebody Else")), "Let Go", "Avril Lavigne"))
    }

    @Test
    fun `a song gets the count of the Spotify track with its title and an artist of it`() = runBlocking {
        val api = FakeApi(
            trackHits = listOf(Hit("live", "Hero - Live", "Chad Kroeger"), Hit("cover", "Hero", "Some Cover Band"), Hit("hero", "Hero (feat. Josey Scott)", "Chad Kroeger, Josey Scott")),
            tracks = mapOf("hero" to json("""{"data":{"trackUnion":{"playcount":"198947520"}}}""")),
        )
        SpotifyPlayCounts.api = api
        val row = Row("v1", "Hero", "Chad Kroeger & Josey Scott")
        assertEquals(198947520L, SpotifyPlayCounts.loadTrack(row))
        assertEquals(198947520L, PlayCounts.spotifyCount("v1"))
        assertEquals(198947520L, SpotifyPlayCounts.loadTrack(row))
        assertEquals(2, api.requests)
    }

    @Test
    fun `a lookup that fails gives no count and is sent again only after five minutes`() = runBlocking {
        val api = FakeApi(
            trackHits = listOf(Hit("hero", "Hero", "Chad Kroeger")),
            tracks = mapOf("hero" to json("""{"data":{"trackUnion":{"playcount":"7"}}}""")),
            fails = true,
        )
        SpotifyPlayCounts.api = api
        val row = Row("v1", "Hero", "Chad Kroeger")
        assertNull(SpotifyPlayCounts.loadTrack(row))
        assertEquals(1, api.requests)
        api.fails = false
        assertNull(SpotifyPlayCounts.loadTrack(row))
        assertEquals(1, api.requests)
        clock += 5 * 60 * 1000
        assertEquals(7L, SpotifyPlayCounts.loadTrack(row))
    }

    @Test
    fun `with no sender installed nothing is sent and nothing fails`() = runBlocking {
        SpotifyPlayCounts.api = null
        SpotifyPlayCounts.loadArtist("Avril Lavigne", listOf(Row("v1", "Complicated", "Avril Lavigne")))
        assertNull(SpotifyPlayCounts.loadTrack(Row("v1", "Complicated", "Avril Lavigne")))
        assertNull(PlayCounts.spotifyCount("v1"))
    }

    @Test
    fun `the artist page answer gives its monthly listeners`() {
        val root = json("""{"data":{"artistUnion":{"stats":{"followers":123,"monthlyListeners":31820045,"worldRank":0}}}}""")
        assertEquals(31_820_045L, SpotifyPlayCounts.parseMonthlyListeners(root))
        assertNull(SpotifyPlayCounts.parseMonthlyListeners(json("""{"data":{"artistUnion":{"stats":{}}}}""")))
        assertNull(SpotifyPlayCounts.parseMonthlyListeners(json("""{"data":{"artistUnion":null}}""")))
    }

    @Test
    fun `an artist page matched on Spotify keeps its monthly listeners`() = runBlocking {
        val api = FakeApi(
            artistHits = listOf(Hit("a1", "Avril Lavigne")),
            overviews = mapOf(
                "a1" to json(
                    """{"data":{"artistUnion":{"stats":{"monthlyListeners":25000000},"discography":{"topTracks":{"items":[${track("Complicated", "100")}]}}}}}""",
                ),
            ),
        )
        SpotifyPlayCounts.api = api
        SpotifyPlayCounts.loadArtist("Avril Lavigne", listOf(Row("v1", "Complicated", "Avril Lavigne")))
        assertEquals(25_000_000L, SpotifyPlayCounts.monthlyListeners("Avril Lavigne"))
        assertNull(SpotifyPlayCounts.monthlyListeners("Someone Else"))
    }
}
