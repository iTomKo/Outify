package cc.tomko.outify.playback.callbacks

/**
 * Callback for all implemented PlayerEvent callbacks
 */
interface PlayerEventCallback {
    /**
     * Track or Episode
     */
    fun onTrackChange(spotify_uri: String, json: String)
    fun onPositionUpdate(spotify_uri: String, position_ms: Long, json: String)
    fun onPlayingStatus(playing: Boolean)
    fun onShuffleChanged(shuffle: Boolean)
    fun onRepeatChanged(context: Boolean, track: Boolean)

    /**
     * Spotify refused the audio key of the track being loaded, so playback cannot continue.
     */
    fun onAudioKeyRefused()
}
