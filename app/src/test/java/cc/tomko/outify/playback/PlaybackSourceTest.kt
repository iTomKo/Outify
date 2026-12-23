package cc.tomko.outify.playback

import cc.tomko.outify.soloist.SoloistManager.State
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSourceTest {
    private val off = State()
    private val on = State(enabled = true, running = true, loggedIn = true, deviceId = "soloist")

    @Test fun librespotWhenSoloistIsOffAndTheLocalPlayerHasAudio() =
        assertEquals(PlaybackSource.Librespot, playbackSource(off, null, hasAudio = true))

    @Test fun idleWithoutAudio() =
        assertEquals(PlaybackSource.Idle, playbackSource(off, null, hasAudio = false))

    @Test fun soloistWhenItIsTheRemoteTarget() =
        assertEquals(PlaybackSource.Soloist, playbackSource(on, "soloist", hasAudio = true))

    @Test fun soloistWhenItIsTheActiveDevice() =
        assertEquals(PlaybackSource.Soloist, playbackSource(on.copy(active = true), null, hasAudio = true))

    @Test fun anotherDeviceIsNotSoloist() =
        assertEquals(PlaybackSource.OtherDevice, playbackSource(on.copy(active = true), "tv", hasAudio = true))

    @Test fun aStaleSoloistIdIsNotSoloistWhenItIsOff() =
        assertEquals(PlaybackSource.OtherDevice, playbackSource(on.copy(enabled = false), "soloist", hasAudio = true))
}
