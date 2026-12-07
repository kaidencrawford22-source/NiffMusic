package com.music.bitchord.data.playcount

import com.music.bitchord.data.canvas.normalizeForMatch
import com.music.bitchord.data.canvas.splitArtists
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Spotify's play counts for the songs that Dial lists. Spotify's public Web
 * API has no play counts. The web player has them, in three Pathfinder
 * answers: the artist page (its ten popular tracks), the album page (each
 * track) and the track page.
 *
 * A YouTube Music song has no Spotify id, so each lookup first finds the
 * Spotify artist, album or track by name, and then gives a count only to a
 * row whose title is the same ([PlayCounts.sameTitle]). A row with no sure
 * match gets no count. The counts go to [PlayCounts].
 *
 * This object has no HTTP client: [api] sends the requests, so the logic can
 * be tested without a network.
 */
object SpotifyPlayCounts {

    /** A song row that wants a count. */
    data class Row(val videoId: String, val title: String, val artist: String)

    /** A search hit: its Spotify id, its name, and for an album or a track, its artists. */
    data class Hit(val id: String, val name: String, val artist: String = "")

    /** A track of a Spotify answer and its play count. */
    data class Counted(val title: String, val count: Long)

    /** The Spotify requests this needs. A request that fails throws. */
    interface Api {
        suspend fun artists(query: String): List<Hit>
        suspend fun albums(query: String): List<Hit>
        suspend fun tracks(query: String): List<Hit>

        /** The `queryArtistOverview` answer for the artist. */
        suspend fun artistOverview(artistId: String): JsonObject

        /** The `getAlbum` answer for the album: up to [ALBUM_PAGE] tracks from [offset]. */
        suspend fun album(albumId: String, offset: Int): JsonObject

        /** The `getTrack` answer for the track. */
        suspend fun track(trackId: String): JsonObject
    }

    /** Installed by [SpotifyPlayCountsApi]; null in tests until they set one. */
    @Volatile
    var api: Api? = null

    const val ALBUM_PAGE = 50
    private const val MAX_ALBUM_PAGES = 6
    private const val MAX_ARTIST_CANDIDATES = 3

    /** How long a lookup that failed or found nothing is not sent again. */
    private const val RETRY_MS = 5L * 60 * 1000

    internal var now: () -> Long = System::currentTimeMillis

    private val lock = Mutex()

    /** What Spotify says of an artist: its popular tracks, and how many listen to it in a month. */
    data class ArtistOverview(val tracks: List<Counted>, val monthlyListeners: Long?)

    /** The overview of each Spotify artist with the name, by normalized artist name. */
    private val artistTracks = ConcurrentHashMap<String, List<ArtistOverview>>()

    /** Spotify's monthly listeners of the artist each page was matched to, by normalized artist name. */
    private val artistMonthly = ConcurrentHashMap<String, Long>()
    private val albumTracks = ConcurrentHashMap<String, List<Counted>>()
    private val failedAt = ConcurrentHashMap<String, Long>()

    /**
     * Gives [rows] the counts of the artist's popular tracks on Spotify. When
     * more than one Spotify artist has the name, the first one that has a
     * track with the title of a row is used.
     */
    suspend fun loadArtist(artistName: String, rows: List<Row>) {
        val name = artistName.normalizeForMatch()
        if (name.isEmpty() || rows.isEmpty()) return
        val key = "artist:$name"
        val candidates = artistTracks[key] ?: fetch(key) {
            artistTracks[key]?.let { return@fetch it }
            val api = api ?: return@fetch null
            api.artists(artistName)
                .filter { it.name.normalizeForMatch() == name }
                .take(MAX_ARTIST_CANDIDATES)
                .map { val root = api.artistOverview(it.id); ArtistOverview(parseArtistTopTracks(root), parseMonthlyListeners(root)) }
                .also { artistTracks[key] = it }
        } ?: return
        val chosen = pickArtist(candidates, rows) ?: return
        chosen.monthlyListeners?.let { monthly ->
            if (artistMonthly.put(name, monthly) != monthly) PlayCounts.version.value++
        }
        note(rows, chosen.tracks)
    }

    /**
     * Spotify's monthly listeners of [artistName], once its artist page has
     * been matched (see [loadArtist]); null before that, or with no sure match.
     */
    fun monthlyListeners(artistName: String): Long? = artistMonthly[artistName.normalizeForMatch()]

    /**
     * Forgets what was looked up of [artistName], a failure included, so the
     * next [loadArtist] asks Spotify again (a tap on a badge that failed).
     */
    fun forgetArtist(artistName: String) {
        val key = "artist:${artistName.normalizeForMatch()}"
        artistTracks.remove(key)
        failedAt.remove(key)
    }

    /**
     * Of the Spotify artists with the name, the one that has a popular track
     * with the title of a row; with no such track, the one artist when there
     * is only one. Pure, for the tests.
     */
    internal fun pickArtist(candidates: List<ArtistOverview>, rows: List<Row>): ArtistOverview? =
        candidates.firstOrNull { c -> c.tracks.any { track -> rows.any { PlayCounts.sameTitle(it.title, track.title) } } }
            ?: candidates.singleOrNull()

    /** `data.artistUnion.stats.monthlyListeners`. */
    internal fun parseMonthlyListeners(root: JsonObject): Long? =
        (root.obj("data")?.obj("artistUnion")?.obj("stats")?.get("monthlyListeners") as? JsonPrimitive)
            ?.takeUnless { it is JsonNull }?.contentOrNull?.toLongOrNull()?.takeIf { it >= 0 }

    /** Gives [rows], the tracks of an album, their counts from the same album on Spotify. */
    suspend fun loadAlbum(albumName: String, artistName: String, rows: List<Row>) {
        val name = albumName.normalizeForMatch()
        if (name.isEmpty() || rows.isEmpty()) return
        val key = "album:$name:${artistName.normalizeForMatch()}"
        val tracks = albumTracks[key] ?: fetch(key) {
            albumTracks[key]?.let { return@fetch it }
            val api = api ?: return@fetch null
            val album = pickAlbum(api.albums("$albumName $artistName".trim()), albumName, artistName)
                ?: return@fetch null
            val all = mutableListOf<Counted>()
            for (page in 0 until MAX_ALBUM_PAGES) {
                val (tracks, total) = parseAlbumTracks(api.album(album.id, page * ALBUM_PAGE))
                all += tracks
                if (tracks.isEmpty() || (page + 1) * ALBUM_PAGE >= total) break
            }
            all.also { albumTracks[key] = it }
        } ?: return
        note(rows, tracks)
    }

    /** Spotify's play count of the track that is the same song as [row], or null. The count is kept in [PlayCounts]. */
    suspend fun loadTrack(row: Row): Long? {
        PlayCounts.spotifyCount(row.videoId)?.let { return it }
        if (row.title.isBlank()) return null
        return fetch("track:${row.videoId}") {
            PlayCounts.spotifyCount(row.videoId)?.let { return@fetch it }
            val api = api ?: return@fetch null
            val hit = pickTrack(api.tracks("${row.title} ${row.artist}".trim()), row) ?: return@fetch null
            parseTrackCount(api.track(hit.id))?.also { PlayCounts.noteSpotify(row.videoId, it) }
        }
    }

    /** The album of [hits] with the name and an artist of the wanted album. A name with more words ("Deluxe") comes second. */
    internal fun pickAlbum(hits: List<Hit>, albumName: String, artistName: String): Hit? {
        val name = albumName.normalizeForMatch()
        val byArtist = hits.filter { sharesArtist(it.artist, artistName) }
        return byArtist.firstOrNull { it.name.normalizeForMatch() == name }
            ?: byArtist.firstOrNull { hit ->
                val other = hit.name.normalizeForMatch()
                other.isNotEmpty() && (other.startsWith("$name ") || name.startsWith("$other "))
            }
    }

    /** The track of [hits] with the title and an artist of [row]. */
    internal fun pickTrack(hits: List<Hit>, row: Row): Hit? =
        hits.firstOrNull { PlayCounts.sameTitle(it.name, row.title) && sharesArtist(it.artist, row.artist) }

    /** True when the two credits have an artist in common. A blank credit matches all. */
    private fun sharesArtist(a: String, b: String): Boolean {
        val first = splitArtists(a)
        val second = splitArtists(b)
        if (first.isEmpty() || second.isEmpty()) return true
        return first.any { it in second }
    }

    /** `data.artistUnion.discography.topTracks.items[].track`: name and playcount. */
    internal fun parseArtistTopTracks(root: JsonObject): List<Counted> =
        root.obj("data")?.obj("artistUnion")?.obj("discography")?.obj("topTracks")?.arr("items").orEmpty()
            .mapNotNull { item -> (item as? JsonObject)?.obj("track")?.counted() }

    /** `data.albumUnion.tracksV2`: the tracks of this page, and the number of tracks on the album. */
    internal fun parseAlbumTracks(root: JsonObject): Pair<List<Counted>, Int> {
        val list = root.obj("data")?.obj("albumUnion")?.obj("tracksV2")
        val tracks = list?.arr("items").orEmpty().mapNotNull { item -> (item as? JsonObject)?.obj("track")?.counted() }
        return tracks to (list?.int("totalCount") ?: tracks.size)
    }

    /** `data.trackUnion.playcount`. */
    internal fun parseTrackCount(root: JsonObject): Long? =
        root.obj("data")?.obj("trackUnion")?.str("playcount")?.toLongOrNull()?.takeIf { it >= 0 }

    private fun JsonObject.counted(): Counted? {
        val title = str("name")?.takeIf { it.isNotBlank() } ?: return null
        val count = str("playcount")?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return Counted(title, count)
    }

    /** Each row gets the count of the track with its title; of two such tracks, the larger count. */
    private fun note(rows: List<Row>, tracks: List<Counted>) {
        for (row in rows) {
            val count = tracks.filter { PlayCounts.sameTitle(row.title, it.title) }.maxOfOrNull { it.count } ?: continue
            PlayCounts.noteSpotify(row.videoId, count)
        }
    }

    /**
     * Runs [block] for [key], one lookup at a time. A lookup that fails or
     * finds nothing gives null, and is not run again for [RETRY_MS].
     */
    private suspend fun <T : Any> fetch(key: String, block: suspend () -> T?): T? = lock.withLock {
        failedAt[key]?.let { if (now() - it < RETRY_MS) return@withLock null }
        val result = try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (result == null) failedAt[key] = now() else failedAt.remove(key)
        result
    }

    /** For tests. */
    internal fun clear() {
        artistTracks.clear()
        artistMonthly.clear()
        albumTracks.clear()
        failedAt.clear()
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
