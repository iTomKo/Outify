package cc.tomko.outify.core.spirc

import cc.tomko.outify.soloist.SoloistManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface SoloistPlayResult {
    data object Played : SoloistPlayResult
    data object NotReady : SoloistPlayResult
    /** The user turned Soloist off while the load was pending. */
    data object Disabled : SoloistPlayResult
    /** The user picked another Connect device while the load was pending. */
    data object Superseded : SoloistPlayResult
    data class Failed(val error: String?) : SoloistPlayResult
}

/**
 * Waits for Soloist, then asks Spotify to start playback on it, retrying while the device
 * is not yet known (or the network changed). [remoteDeviceId] is the Connect device that
 * currently plays, if any.
 */
internal suspend fun playOnSoloist(
    state: StateFlow<SoloistManager.State>,
    remoteDeviceId: () -> String?,
    playOnDevice: suspend (deviceId: String) -> Boolean,
    readyTimeoutMs: Long = 15_000,
    attempts: Int = 6,
): SoloistPlayResult {
    // Enabled but still starting (or reconnecting): wait rather than fall back to librespot.
    val ready = withTimeoutOrNull(readyTimeoutMs) { state.first { it.ready || !it.enabled } }
    if (ready == null) return SoloistPlayResult.NotReady
    if (!ready.enabled) return SoloistPlayResult.Disabled
    val deviceId = ready.deviceId ?: return SoloistPlayResult.NotReady
    var lastError: String? = null
    for (attempt in 0 until attempts) {
        if (!state.value.enabled) return SoloistPlayResult.Disabled
        if (remoteDeviceId()?.let { it != deviceId } == true) return SoloistPlayResult.Superseded
        try {
            if (playOnDevice(deviceId)) return SoloistPlayResult.Played
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            lastError = error.message
        }
        delay(750L * (attempt + 1))
    }
    return SoloistPlayResult.Failed(lastError)
}

/** Appends [uris] to the queue of [deviceId] in order; stops at the first one Spotify refuses. */
internal fun addAllToQueue(
    deviceId: String,
    uris: List<String>,
    add: (deviceId: String, uri: String) -> Boolean,
): Boolean = uris.isNotEmpty() && uris.all { runCatching { add(deviceId, it) }.getOrDefault(false) }
