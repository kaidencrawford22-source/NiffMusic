package com.music.bitchord

import com.music.bitchord.data.settings.AudioQuality
import com.music.bitchord.data.settings.permits
import com.music.bitchord.data.sources.SourceConfig
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spotify as a source of its own.
 *
 * The catalogue half is testable without a network: what matters here is where
 * the source sits in the walk and that an install that never asked for it
 * leaves its switch where the listener put it.
 */
class SpotifySourceTest {

    @Test
    fun `Spotify is built in, off by default, and needs no address`() {
        assertFalse(SourceConfig(kind = SourceKind.SPOTIFY).enabled)
        assertFalse(SourceKind.SPOTIFY.needsServer)
        assertFalse(SourceKind.SPOTIFY.isUserAdded)
        assertFalse(SourceKind.SPOTIFY.canServeLossless)

        val seeded = SourceRegistry.sourcesForInit(emptyList(), forceJioSaavnOff = false)
        assertFalse(seeded.single { it.kind == SourceKind.SPOTIFY }.enabled)
    }

    @Test
    fun `an install from before Spotify gets it seeded once and keeps the switch`() {
        val stored = listOf(SourceConfig(kind = SourceKind.YOUTUBE))
        val seeded = SourceRegistry.sourcesForInit(stored, forceJioSaavnOff = false)
        val spotify = seeded.single { it.kind == SourceKind.SPOTIFY }
        assertFalse(spotify.enabled)

        val switchedOn = seeded.map { if (it.id == spotify.id) it.copy(enabled = true) else it }
        val nextLaunch = SourceRegistry.sourcesForInit(switchedOn, forceJioSaavnOff = false)
        assertNotNull(nextLaunch.singleOrNull { it.kind == SourceKind.SPOTIFY && it.enabled })
    }

    @Test
    fun `Spotify is asked at High and above and skipped on the metered rungs`() {
        assertTrue(AudioQuality.LOSSLESS.permits(SourceKind.SPOTIFY))
        assertTrue(AudioQuality.HIGH.permits(SourceKind.SPOTIFY))
        assertFalse(AudioQuality.MEDIUM.permits(SourceKind.SPOTIFY))
        assertFalse(AudioQuality.LOW.permits(SourceKind.SPOTIFY))
    }

    @Test
    fun `Spotify ranks above JioSaavn and below Monochrome`() {
        val order = SourceKind.entries.sortedBy { it.rank }
        assertTrue(order.indexOf(SourceKind.MONOCHROME) < order.indexOf(SourceKind.SPOTIFY))
        assertTrue(order.indexOf(SourceKind.SPOTIFY) < order.indexOf(SourceKind.JIOSAAVN))
        assertTrue(order.indexOf(SourceKind.JIOSAAVN) < order.indexOf(SourceKind.YOUTUBE))
    }
}
