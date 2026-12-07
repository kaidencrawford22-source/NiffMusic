package com.music.bitchord.data.spotify

import com.music.bitchord.data.canvas.CANVAS_UA
import com.music.bitchord.data.canvas.SpotifyCanvasQuery
import com.music.bitchord.data.canvas.canvasGet
import com.music.bitchord.data.playcount.SpotifyPlayCounts
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The Spotify requests of [SpotifyPlayCounts], sent the way the web player
 * sends them, with the signed-in session of [SpotifyLibrary]. The three page
 * queries and their variables were read off the web player on 2026-12-03.
 *
 * The hashes are persisted query ids like every Pathfinder operation, so the
 * live ones are read out of the web player's own scripts (the same reader the
 * Canvas query uses) and these constants are only what it falls back to.
 */
object SpotifyPlayCountsApi : SpotifyPlayCounts.Api {

    /** Makes this the sender of [SpotifyPlayCounts]. Safe to call again. */
    fun install() {
        if (SpotifyPlayCounts.api == null) SpotifyPlayCounts.api = this
    }

    private val scriptFetch: (String) -> String? = { url -> canvasGet(url, mapOf("User-Agent" to CANVAS_UA)) }

    private val artistHash = hashes(ARTIST_OVERVIEW, ARTIST_OVERVIEW_HASH)
    private val albumHash = hashes(GET_ALBUM, GET_ALBUM_HASH)
    private val trackHash = hashes(GET_TRACK, GET_TRACK_HASH)

    private fun hashes(operation: String, fallback: String) =
        SpotifyCanvasQuery.QueryHashes(fetch = scriptFetch, operation = operation, fallback = fallback)

    override suspend fun artists(query: String): List<SpotifyPlayCounts.Hit> =
        SpotifyLibrary.search(query, limit = 10).artists.map { SpotifyPlayCounts.Hit(it.id, it.name) }

    override suspend fun albums(query: String): List<SpotifyPlayCounts.Hit> =
        SpotifyLibrary.search(query, limit = 10).albums.map { SpotifyPlayCounts.Hit(it.id, it.name, it.artist) }

    override suspend fun tracks(query: String): List<SpotifyPlayCounts.Hit> =
        SpotifyLibrary.search(query, limit = 10).tracks.map { SpotifyPlayCounts.Hit(it.id, it.title, it.artist) }

    override suspend fun artistOverview(artistId: String): JsonObject = SpotifyLibrary.query(
        ARTIST_OVERVIEW,
        artistHash.hash(),
        buildJsonObject {
            put("uri", "spotify:artist:$artistId")
            put("locale", "")
            put("preReleaseV2", false)
            put("includeMusicVideoPreviews", false)
        },
    )

    override suspend fun album(albumId: String, offset: Int): JsonObject = SpotifyLibrary.query(
        GET_ALBUM,
        albumHash.hash(),
        buildJsonObject {
            put("uri", "spotify:album:$albumId")
            put("locale", "")
            put("offset", offset)
            put("limit", SpotifyPlayCounts.ALBUM_PAGE)
        },
    )

    override suspend fun track(trackId: String): JsonObject = SpotifyLibrary.query(
        GET_TRACK,
        trackHash.hash(),
        buildJsonObject {
            put("uri", "spotify:track:$trackId")
            put("includeMusicVideoPreviews", false)
            put("includeVideoAssociationItems", true)
        },
    )

    private const val ARTIST_OVERVIEW = "queryArtistOverview"
    private const val GET_ALBUM = "getAlbum"
    private const val GET_TRACK = "getTrack"

    /** Read on 2026-12-03; only used when the web player cannot be read. */
    private const val ARTIST_OVERVIEW_HASH = "eafb1620d783ece118e72fbfede2b0064483e029d3c1aafafa1c2de0e25a89e7"
    private const val GET_ALBUM_HASH = "0b6ce3511e1b02e4a40fa95440f992acbe85080eb308af9194322d708fc1914f"
    private const val GET_TRACK_HASH = "e7b1bf4e95cb3d733d48b442f93006e9712fd504e8b88d7a82e6e3bac9306a6b"
}
