package cc.tomko.outify.playback

import cc.tomko.outify.core.connect.ConnectPlaybackMonitor
import cc.tomko.outify.soloist.SoloistManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Where the sound comes from right now. */
enum class PlaybackSource { Soloist, Librespot, OtherDevice, Idle }

/**
 * [remoteDeviceId] is the Connect device playing when it is not this app's own librespot player.
 * While Soloist is on, librespot's device is hidden, so Soloist is the source whenever it is the
 * playing device (by id, or as the active device with nothing else playing).
 */
fun playbackSource(
    soloist: SoloistManager.State,
    remoteDeviceId: String?,
    hasAudio: Boolean,
): PlaybackSource = when {
    remoteDeviceId != null ->
        if (soloist.enabled && remoteDeviceId == soloist.deviceId) PlaybackSource.Soloist
        else PlaybackSource.OtherDevice
    soloist.enabled && soloist.active -> PlaybackSource.Soloist
    hasAudio -> PlaybackSource.Librespot
    else -> PlaybackSource.Idle
}

fun playbackSourceFlow(
    connect: ConnectPlaybackMonitor,
    holder: PlaybackStateHolder,
): Flow<PlaybackSource> = combine(
    SoloistManager.state,
    connect.snapshot,
    holder.state.map { it.currentAudio != null }.distinctUntilChanged(),
) { soloist, snapshot, hasAudio ->
    playbackSource(soloist, snapshot?.takeIf { it.isRemote }?.target?.deviceId, hasAudio)
}.distinctUntilChanged()
