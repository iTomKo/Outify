package cc.tomko.outify.ui.viewmodel.bottomsheet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cc.tomko.outify.core.model.PlayableAudio
import cc.tomko.outify.core.model.Track
import cc.tomko.outify.core.spirc.SpircWrapper
import cc.tomko.outify.data.repository.PlayerRepository
import cc.tomko.outify.data.repository.SettingsRepository
import cc.tomko.outify.lyrics.Lyrics as ProviderLyrics
import cc.tomko.outify.lyrics.LyricsSource
import cc.tomko.outify.playback.PlaybackStateHolder
import cc.tomko.outify.ui.viewmodel.player.positionTicks
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.time.DurationUnit
import kotlin.time.toDuration

@HiltViewModel
class LyricsViewModel @Inject constructor(
    private val playerRepository: PlayerRepository,
    private val playbackStateHolder: PlaybackStateHolder,
    private val spirc: SpircWrapper,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    private val _sourceStates =
        MutableStateFlow<Map<LyricsSource, LyricsSourceState>>(emptyMap())
    val sourceStates: StateFlow<Map<LyricsSource, LyricsSourceState>> = _sourceStates.asStateFlow()

    private val preferredSource: StateFlow<LyricsSource?> =
        settingsRepository.preferredLyricsSource
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The user's pick when it is available, otherwise the best source for this track. */
    val selectedSource: StateFlow<LyricsSource?> =
        combine(_sourceStates, preferredSource, ::selectBestSource)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val lyrics: StateFlow<ProviderLyrics?> =
        combine(_sourceStates, preferredSource) { states, preferred ->
            val selected = selectBestSource(states, preferred)
            selected?.let { (states[it] as? LyricsSourceState.Ready)?.lyrics }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val positionMs: StateFlow<Long> = playbackStateHolder.positionTicks()
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            playbackStateHolder.estimatePosition().inWholeMilliseconds
        )

    private val _isCurrentTrack = MutableStateFlow(false)
    val isCurrentTrack: StateFlow<Boolean> = _isCurrentTrack.asStateFlow()

    private val _displayedTrack = MutableStateFlow<Track?>(null)
    val displayedTrack: StateFlow<Track?> = _displayedTrack.asStateFlow()

    private val _isEpisode = MutableStateFlow(false)
    val isEpisode: StateFlow<Boolean> = _isEpisode.asStateFlow()

    val hasSyncedContent: StateFlow<Boolean> = lyrics
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val shouldRomanize = settingsRepository.romanizeLyrics
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val lyricsCache =
        mutableMapOf<String, Map<LyricsSource, ProviderLyrics?>>()
    private var followCurrentTrack = false
    private var currentAudioObserver: Job? = null
    private var loadJob: Job? = null

    val currentAudio: StateFlow<PlayableAudio?> = playbackStateHolder.state
        .map { it.currentAudio }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val isPlaying: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.isPlaying }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val durationMs: StateFlow<Long> = playbackStateHolder.state
        .map { it.currentAudio?.duration ?: 0L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    fun loadLyrics(track: Track, followCurrentTrack: Boolean = false) {
        this.followCurrentTrack = followCurrentTrack
        _displayedTrack.value = track
        _isEpisode.value = false

        _isCurrentTrack.value = playbackStateHolder.state.value.currentAudio?.id == track.id

        fetchLyrics(track)

        currentAudioObserver?.cancel()
        currentAudioObserver = viewModelScope.launch {
            currentAudio.collect { audio ->
                if (audio == null) return@collect

                val currentId = audio.id
                val displayedId = _displayedTrack.value?.id
                val matchesDisplayed = currentId == displayedId

                if (matchesDisplayed) {
                    _isCurrentTrack.value = true
                    return@collect
                }

                if (!this@LyricsViewModel.followCurrentTrack) {
                    _isCurrentTrack.value = false
                    return@collect
                }

                // following new audio track
                if (audio.isTrack()) {
                    val sourceTrack = audio.sourceTrack
                    if (sourceTrack != null) {
                        _displayedTrack.value = sourceTrack
                        _isEpisode.value = false
                        fetchLyrics(sourceTrack)
                        _isCurrentTrack.value = true
                    } else {
                        _isCurrentTrack.value = false
                    }
                } else {
                    _isEpisode.value = true
                    clearLyrics()
                    _isCurrentTrack.value = false
                }
            }
        }
    }

    fun selectSource(source: LyricsSource) {
        viewModelScope.launch {
            settingsRepository.setPreferredLyricsSource(source)
        }
    }

    private fun fetchLyrics(track: Track) {
        loadJob?.cancel()
        val trackId = track.id

        lyricsCache[trackId]?.let { cached ->
            _sourceStates.value = sourceStatesFrom(cached)
            return
        }

        _sourceStates.value = LyricsSource.entries.associateWith { LyricsSourceState.Loading }
        loadJob = viewModelScope.launch {
            coroutineScope {
                LyricsSource.entries.forEach { source ->
                    launch {
                        val result = try {
                            playerRepository.getLyricsFrom(source, track)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            e.printStackTrace()
                            null
                        }

                        coroutineContext.ensureActive()
                        val newState = result?.let { LyricsSourceState.Ready(it) }
                            ?: LyricsSourceState.Unavailable
                        _sourceStates.update { states -> states + (source to newState) }
                    }
                }
            }

            lyricsCache[trackId] = _sourceStates.value.mapValues { (_, state) ->
                (state as? LyricsSourceState.Ready)?.lyrics
            }
        }
    }

    private fun clearLyrics() {
        loadJob?.cancel()
        _sourceStates.value = emptyMap()
    }

    fun seekTo(timestampMs: Long) {
        viewModelScope.launch {
            spirc.seekTo(timestampMs)
            playbackStateHolder.seekTo(timestampMs.toDuration(DurationUnit.MILLISECONDS))
        }
    }

    fun playPause() {
        viewModelScope.launch {
            spirc.playerPlayPause()
        }
    }

    fun skipPrevious() {
        viewModelScope.launch {
            spirc.playerPrevious()
        }
    }

    fun skipNext() {
        viewModelScope.launch {
            spirc.playerNext()
        }
    }

    fun setRomanize(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setRomanizeLyrics(enabled)
        }
    }
}

sealed interface LyricsSourceState {
    data object Loading : LyricsSourceState
    data object Unavailable : LyricsSourceState
    data class Ready(val lyrics: ProviderLyrics) : LyricsSourceState
}

private fun selectBestSource(
    states: Map<LyricsSource, LyricsSourceState>,
    preferred: LyricsSource?,
): LyricsSource? =
    preferred?.takeIf { states[it] is LyricsSourceState.Ready }
        ?: LyricsSource.entries.firstOrNull { states[it] is LyricsSourceState.Ready }

private fun sourceStatesFrom(
    cached: Map<LyricsSource, ProviderLyrics?>,
): Map<LyricsSource, LyricsSourceState> =
    LyricsSource.entries.associateWith { source ->
        cached[source]?.let { LyricsSourceState.Ready(it) }
            ?: LyricsSourceState.Unavailable
    }
