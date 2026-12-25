package cc.tomko.outify.core.connect

import cc.tomko.outify.core.spirc.QueueTrackDto
import cc.tomko.outify.data.repository.CollectionSession
import kotlinx.serialization.Serializable

@Serializable
data class ConnectTarget(
    val session: CollectionSession,
    val runtime: Long,
    val connection: Long,
    val ownership: Long,
    val deviceId: String,
    val trackKey: String,
)

/** Catalog metadata survives playback/queue UID changes, unlike a seek command. */
internal fun ConnectTarget.metadataScope(): ConnectTarget = copy(trackKey = "")

internal data class ConnectMetadataKey(val scope: ConnectTarget, val uri: String)

internal fun ConnectPlayback.metadataKey(): ConnectMetadataKey =
    ConnectMetadataKey(target.metadataScope(), uri)

@Serializable
data class ConnectPlayback(
    val target: ConnectTarget,
    val localDeviceId: String,
    val deviceName: String,
    val uri: String,
    val durationMs: Long,
    val positionMs: Long,
    val sampledAtMs: Long,
    val speed: Double,
    val playing: Boolean,
    val buffering: Boolean,
    val shuffle: Boolean,
    val repeatContext: Boolean,
    val repeatTrack: Boolean,
    val volume: Int? = null,
    val allowed: List<String> = emptyList(),
    val queueRevision: String = "",
    val currentTrack: QueueTrackDto? = null,
    val previousTracks: List<QueueTrackDto> = emptyList(),
    val nextTracks: List<QueueTrackDto> = emptyList(),
) {
    val isLocal: Boolean get() = target.deviceId.isNotBlank() && target.deviceId == localDeviceId
    val isRemote: Boolean get() = target.deviceId.isNotBlank() && !isLocal

    val canShuffle: Boolean get() = ConnectAction.SET_SHUFFLING_CONTEXT in allowed
    val canRepeat: Boolean get() = ConnectAction.SET_REPEATING_CONTEXT in allowed &&
            ConnectAction.SET_REPEATING_TRACK in allowed
    val canAddToQueue: Boolean get() = ConnectAction.ADD_TO_QUEUE in allowed
    val canSetQueue: Boolean get() = ConnectAction.SET_QUEUE in allowed
}

@Serializable
data class ConnectPlay(
    val contextUri: String,
    val trackUri: String? = null,
    val shuffle: Boolean? = null
)

@Serializable
data class ConnectProvidedTrack(
    val uri: String,
    val uid: String = "",
    val metadata: Map<String, String> = emptyMap(),
    val provider: String = "",
    val albumUri: String = "",
    val artistUri: String = "",
)

@Serializable
data class ConnectQueue(
    val previousTracks: List<ConnectProvidedTrack> = emptyList(),
    val nextTracks: List<ConnectProvidedTrack> = emptyList(),
    val queueRevision: String,
)

internal fun isQueueTrackUri(uri: String): Boolean =
    (uri.startsWith("spotify:track:") || uri.startsWith("spotify:episode:")) &&
            uri.substringAfterLast(':').isNotBlank()

internal const val MAX_CONNECT_QUEUE_TRACKS = 200

/** Queued tracks are identified by metadata as well as provider on the receiving device. */
fun queuedConnectTrack(uri: String): ConnectProvidedTrack = ConnectProvidedTrack(
    uri = uri,
    metadata = mapOf("is_queued" to "true"),
    provider = "queue",
)

fun QueueTrackDto.toConnectProvidedTrack(): ConnectProvidedTrack {
    val mergedMetadata = metadata.toMutableMap()
    val queued = isQueue || provider == "queue" || mergedMetadata["is_queued"] == "true"
    val resolvedProvider = if (queued) {
        mergedMetadata["is_queued"] = "true"
        "queue"
    } else {
        provider.ifBlank { "context" }
    }
    return ConnectProvidedTrack(
        uri = uri,
        uid = uid,
        metadata = mergedMetadata,
        provider = resolvedProvider,
        albumUri = albumUri,
        artistUri = artistUri,
    )
}

object ConnectAction {
    const val SET_SHUFFLING_CONTEXT = "set_shuffling_context"
    const val SET_REPEATING_CONTEXT = "set_repeating_context"
    const val SET_REPEATING_TRACK = "set_repeating_track"
    const val ADD_TO_QUEUE = "add_to_queue"
    const val SET_QUEUE = "set_queue"

    fun isOption(action: String): Boolean = action == SET_SHUFFLING_CONTEXT ||
            action == SET_REPEATING_CONTEXT || action == SET_REPEATING_TRACK
}

@Serializable
data class ConnectCommand(
    val target: ConnectTarget,
    val action: String,
    val value: Long? = null,
    val play: ConnectPlay? = null,
    val track: ConnectProvidedTrack? = null,
    val queue: ConnectQueue? = null,
)

sealed interface PlaybackRoute {
    data object Local : PlaybackRoute
    data object Unavailable : PlaybackRoute
    data class Remote(val command: ConnectCommand) : PlaybackRoute
}

fun playbackRoute(
    localAllowed: Boolean,
    snapshot: ConnectPlayback?,
    action: String,
    value: Long? = null
): PlaybackRoute {
    if (localAllowed && snapshot?.isLocal == true) return PlaybackRoute.Local
    if (localAllowed) return PlaybackRoute.Unavailable
    return remoteCommand(snapshot, action, value)?.let { PlaybackRoute.Remote(it) }
        ?: PlaybackRoute.Unavailable
}

/** Capture the target at the gesture, before any dispatcher/debounce delay. */
fun remoteCommand(
    snapshot: ConnectPlayback?,
    action: String,
    value: Long? = null,
    track: ConnectProvidedTrack? = null,
    queue: ConnectQueue? = null,
): ConnectCommand? {
    if (snapshot?.isRemote != true || action !in snapshot.allowed) return null
    return when (action) {
        "play" -> null // Requires a validated context, not a transport-only command.
        ConnectAction.ADD_TO_QUEUE -> {
            val queuedTrack = track ?: return null
            if (value != null || queue != null || !isQueueTrackUri(queuedTrack.uri)) return null
            ConnectCommand(snapshot.target, action, track = queuedTrack)
        }
        ConnectAction.SET_QUEUE -> {
            val payload = queue ?: return null
            if (value != null || track != null) return null
            if (payload.queueRevision.isBlank()
                || payload.queueRevision != snapshot.queueRevision
            ) return null
            if (payload.previousTracks.size > MAX_CONNECT_QUEUE_TRACKS
                || payload.nextTracks.size > MAX_CONNECT_QUEUE_TRACKS
            ) return null
            if (payload.previousTracks.any { !isQueueTrackUri(it.uri) }
                || payload.nextTracks.any { !isQueueTrackUri(it.uri) }
            ) return null
            ConnectCommand(snapshot.target, action, queue = payload)
        }
        else -> {
            if (track != null || queue != null) return null
            if (action == "volume" && (value == null || value !in 0L..65535L)) return null
            if (action == "seek_to" && (value == null || value !in 0L..snapshot.durationMs)) return null
            if (ConnectAction.isOption(action) && value != 0L && value != 1L) return null
            ConnectCommand(snapshot.target, action, value)
        }
    }
}

/** Track/context selection follows known ownership; it is never an implicit transfer. */
fun playbackLoadRoute(snapshot: ConnectPlayback?, play: ConnectPlay): PlaybackRoute {
    if (snapshot == null) return PlaybackRoute.Unavailable
    if (snapshot.isLocal || snapshot.target.deviceId.isBlank()) return PlaybackRoute.Local
    if ("play" !in snapshot.allowed || play.contextUri.isBlank()) return PlaybackRoute.Unavailable
    return PlaybackRoute.Remote(ConnectCommand(snapshot.target, "play", play = play))
}

fun dispatchPlaybackLoad(
    snapshot: ConnectPlayback?,
    play: ConnectPlay,
    submitRemote: (ConnectCommand) -> Boolean,
    loadLocal: () -> Boolean,
): Boolean = when (val route = playbackLoadRoute(snapshot, play)) {
    PlaybackRoute.Local -> loadLocal()
    PlaybackRoute.Unavailable -> false
    is PlaybackRoute.Remote -> submitRemote(route.command) // Failure is final, never local fallback.
}
