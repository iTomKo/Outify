package cc.tomko.outify.playback

import cc.tomko.outify.core.connect.ConnectPlayback
import cc.tomko.outify.core.connect.ConnectTarget
import cc.tomko.outify.data.repository.CollectionSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoloistOptimisticTest {
    private val target = ConnectTarget(CollectionSession("account", "login"), 7, 4, 2, "soloist", "pending")

    private fun sample(playing: Boolean, positionMs: Long) = ConnectPlayback(
        target = target, localDeviceId = "outify", deviceName = "Soloist", uri = "spotify:track:abc",
        durationMs = 180000, positionMs = positionMs, sampledAtMs = System.currentTimeMillis(),
        speed = 1.0, playing = playing, buffering = false, shuffle = false,
        repeatContext = false, repeatTrack = false, allowed = listOf("skip_next"),
    )

    @Test
    fun skipShowsTheNewSongPlayingFromZeroAndHoldsOffStaleSamples() {
        val holder = PlaybackStateHolder()
        holder.applyConnectPlayback(sample(playing = false, positionMs = 90_000))
        holder.applySoloistCommand("soloist", "skip_next")
        assertTrue(holder.state.value.isPlaying)
        assertEquals(0L, holder.state.value.position.active.inWholeMilliseconds)
        // A sample taken before Soloist acted must not flip it back.
        holder.applyConnectPlayback(sample(playing = false, positionMs = 90_000))
        assertTrue(holder.state.value.isPlaying)
        assertEquals(0L, holder.state.value.position.active.inWholeMilliseconds)
    }

    @Test
    fun pauseIsShownAtOnce() {
        val holder = PlaybackStateHolder()
        holder.applyConnectPlayback(sample(playing = true, positionMs = 1_000))
        holder.applySoloistCommand("soloist", "pause")
        holder.applyConnectPlayback(sample(playing = true, positionMs = 1_000))
        assertFalse(holder.state.value.isPlaying)
    }
}
