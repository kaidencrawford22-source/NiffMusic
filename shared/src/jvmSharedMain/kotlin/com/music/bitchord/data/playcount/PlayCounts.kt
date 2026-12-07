package com.music.bitchord.data.playcount

import com.music.bitchord.data.canvas.normalizeForMatch
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the play counts on song rows come from: none, YouTube Music's own
 * counts (the default, no account necessary), or Spotify's. Spotify is only
 * offered while a Spotify account is signed in.
 */
enum class PlayCountSource {
    OFF, YOUTUBE, SPOTIFY;

    /** This choice as it applies now: Spotify without a Spotify account is YouTube Music. */
    fun effective(spotifyConnected: Boolean): PlayCountSource =
        if (this == SPOTIFY && !spotifyConnected) YOUTUBE else this

    companion object {
        /** The sources a picker offers. */
        fun choices(spotifyConnected: Boolean): List<PlayCountSource> =
            if (spotifyConnected) entries else entries - SPOTIFY
    }
}

/**
 * The play counts known for songs, by video id. They are kept beside the
 * songs and not on them: YouTube Music's count is read off a row while the
 * row is parsed, and Spotify's count comes later, after its track is found.
 *
 * [version] changes each time a count is added, so a list can read it and
 * show the new counts.
 */
object PlayCounts {
    private val youtube = ConcurrentHashMap<String, String>()
    private val spotify = ConcurrentHashMap<String, Long>()

    val version = MutableStateFlow(0)

    /** Keeps the count that a YouTube Music row shows for [videoId], in YouTube's own words ("4.8M plays"). */
    fun noteYouTube(videoId: String, text: String) {
        if (text.isBlank() || youtube.put(videoId, text) == text) return
        version.value++
    }

    /** Keeps Spotify's play count of the track that is the same recording as [videoId]. */
    fun noteSpotify(videoId: String, count: Long) {
        if (count < 0 || spotify.put(videoId, count) == count) return
        version.value++
    }

    fun youtubeText(videoId: String): String? = youtube[videoId]

    fun spotifyCount(videoId: String): Long? = spotify[videoId]

    /** The count of [videoId] from [source] as a number, to sort with. Null when not known. */
    fun count(videoId: String, source: PlayCountSource): Long? = when (source) {
        PlayCountSource.OFF -> null
        PlayCountSource.YOUTUBE -> youtube[videoId]?.let(::tallyNumber)
        PlayCountSource.SPOTIFY -> spotify[videoId]
    }

    /**
     * The play count that a YouTube Music row shows, or null. [subtitleParts]
     * are the " • " parts of the row's second column, where a search row has
     * "1.5B plays". [laterColumns] are the columns after it, where an album
     * row has its count, in the language of the account.
     */
    fun youtubePlays(subtitleParts: List<String>, laterColumns: List<String>): String? {
        subtitleParts.firstOrNull { PLAYS.matches(it.trim()) }?.let { return it.trim() }
        return laterColumns.map { it.trim() }.firstOrNull { text ->
            PLAYS.matches(text) ||
                // A count in a different language: it starts with a number and has a word.
                (text.firstOrNull()?.isDigit() == true && text.any(Char::isLetter) && !DURATION.matches(text) &&
                    !OTHER_TALLY.containsMatchIn(text))
        }
    }

    /**
     * "4.8M plays" as 4800000, to sort with. Null for a text that is not in
     * this English form: a count in a different language is shown, but it
     * is not sorted by.
     */
    fun tallyNumber(text: String): Long? {
        val match = NUMBER.matchEntire(text.trim()) ?: return null
        val digits = match.groupValues[1]
        val unit = when (match.groupValues[2].uppercase()) {
            "K" -> 1_000L
            "M" -> 1_000_000L
            "B" -> 1_000_000_000L
            else -> 1L
        }
        val value = if (unit == 1L) {
            // "1,234": a full number with group separators.
            digits.filter(Char::isDigit).toLongOrNull()?.toDouble()
        } else {
            digits.toDoubleOrNull()
        } ?: return null
        return (value * unit).toLong()
    }

    /**
     * True when two titles name the same song. The titles are compared
     * without case, accents and punctuation; a "(feat. …)" or "(with …)"
     * part is not necessary on both sides. "(Live)" and "(Remix)" stay, so
     * that a different version does not get the count of the original.
     */
    fun sameTitle(a: String, b: String): Boolean {
        val first = a.normalizeForMatch()
        val second = b.normalizeForMatch()
        if (first.isNotEmpty() && first == second) return true
        val firstBase = a.withoutGuests().normalizeForMatch()
        return firstBase.isNotEmpty() && firstBase == b.withoutGuests().normalizeForMatch()
    }

    /** For tests. */
    internal fun clear() {
        youtube.clear()
        spotify.clear()
    }

    private fun String.withoutGuests(): String = replace(GUESTS, " ")

    private val PLAYS = Regex("""[\d.,]+\s*[KMB]?\s+(plays|views)""", RegexOption.IGNORE_CASE)
    private val OTHER_TALLY = Regex("""\b(likes|songs|tracks|subscribers|hours?|minutes?|seconds?)\b""", RegexOption.IGNORE_CASE)
    private val DURATION = Regex("""\d+:\d{2}(:\d{2})?""")
    private val NUMBER = Regex("""(\d[\d.,]*)\s*([KMB]?)\s+(?:plays|views)""", RegexOption.IGNORE_CASE)
    private val GUESTS = Regex("""[(\[]\s*(feat\.?|ft\.?|featuring|with)\b[^)\]]*[)\]]""", RegexOption.IGNORE_CASE)
}
