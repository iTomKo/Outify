package cc.tomko.outify.ui.viewmodel.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cc.tomko.outify.core.model.PlayableAudio
import cc.tomko.outify.core.model.toPlayableAudio
import cc.tomko.outify.core.spirc.QueueTrackDto
import cc.tomko.outify.core.spirc.SpircWrapper
import cc.tomko.outify.data.dao.LikedDao
import cc.tomko.outify.data.metadata.Metadata
import cc.tomko.outify.data.queue.SavedQueue
import cc.tomko.outify.data.repository.SavedQueueRepository
import cc.tomko.outify.data.repository.SettingsRepository
import cc.tomko.outify.playback.PlaybackStateHolder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.math.max
import kotlin.math.min

/**
 * @param isQueue whether this entry was inserted by user manually (true) or if it's from context (false)
 */
data class QueueEntry(
    val id: Long,
    val audio: PlayableAudio,
    val isQueue: Boolean,
    /** The song playing now; the same song can be in the queue again. */
    val isCurrent: Boolean = false,
)

@HiltViewModel
class QueueViewModel @Inject constructor(
    val metadata: Metadata,
    val json: Json,
    private val playbackStateHolder: PlaybackStateHolder,
    val spirc: SpircWrapper,
    private val likedDao: LikedDao,
    private val savedQueueRepository: SavedQueueRepository,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    val currentAudio: StateFlow<PlayableAudio?> = playbackStateHolder.state
        .map { it.currentAudio }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    val flipQueueGestures: StateFlow<Boolean> = settingsRepository.interfaceSettings
        .map { it.flipQueueGestures }
        .stateIn(viewModelScope, SharingStarted.Lazily, false)

    val isPlaying: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.isPlaying }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false
        )

    val isShuffling: StateFlow<Boolean> = playbackStateHolder.state
        .map { it.shuffleEnabled }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val likedTrackIds: StateFlow<Set<String>> =
        likedDao.observeLikedIds()
            .map { it.toHashSet() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptySet()
            )

    companion object {
        private const val INITIAL_LOAD_SIZE = 20
        private const val PAGE_SIZE = 15
        private const val PREFETCH_THRESHOLD = 5
        private const val SETTLE_MS = 2_000L

        private val uidCounter = AtomicLong(0L)
        private fun nextId(): Long = uidCounter.incrementAndGet()
    }

    private val _queueState = MutableStateFlow(QueueState())
    val queueState: StateFlow<QueueState> = _queueState.asStateFlow()

    // 2. Updated to hold QueueTrackDto instead of plain String URIs
    private var allPreviousUris: List<QueueTrackDto> = emptyList()
    private var allNextUris: List<QueueTrackDto> = emptyList()

    private val edits = MutableStateFlow(0)

    private var previousLoadJob: Job? = null
    private var nextLoadJob: Job? = null

    fun toggleShuffle() {
        val newValue = !isShuffling.value
        viewModelScope.launch(Dispatchers.IO) {
            spirc.shuffle(newValue)
            edits.update { it + 1 }
        }
    }

    /**
     * Keeps the list in step with the player while the sheet is open: another track, shuffle, an
     * edit from elsewhere. After an edit here the player gets [SETTLE_MS] to report the new order;
     * if it refused the edit, the real queue comes back.
     */
    suspend fun followQueue(isDragging: Flow<Boolean>) {
        _queueState.value = QueueState(isLoading = true) // not the list from the last time
        var seenEdits = edits.value
        combine(
            playbackStateHolder.state.map { it.currentAudio }.distinctUntilChangedBy { it?.uri },
            spirc.connectPlayback.snapshot.map { it?.previousTracks to it?.nextTracks }.distinctUntilChanged(),
            edits,
            isDragging,
        ) { audio, _, edit, dragging -> Triple(audio, edit, dragging) }
            .collectLatest { (audio, edit, dragging) ->
                if (dragging) return@collectLatest
                if (edit != seenEdits) delay(SETTLE_MS)
                seenEdits = edit
                loadQueue(audio)
            }
    }

    val currentTrackEntry: QueueEntry?
        get() = _queueState.value.tracks.getOrNull(_queueState.value.currentIndex)

    private suspend fun loadQueue(currentAudio: PlayableAudio?) = withContext(Dispatchers.IO) {
        val previous = loadPreviousUris()
        val next = loadNextUris()
        val shown = _queueState.value
        if (shown.tracks.isNotEmpty() && currentTrackEntry?.audio?.uri == currentAudio?.uri
            && previous == allPreviousUris && next == allNextUris
        ) return@withContext

        previousLoadJob?.cancel()
        nextLoadJob?.cancel()
        try {
            _queueState.update { it.copy(isLoading = it.tracks.isEmpty(), error = null) }

            val currentIndex = previous.size
            val total = previous.size + (if (currentAudio != null) 1 else 0) + next.size

            // At least as much as was shown, so a reload does not cut a list that was scrolled.
            val half = INITIAL_LOAD_SIZE / 2
            val startIndex = max(0, currentIndex - max(half, shown.currentIndex))
            val endIndex = min(total, currentIndex + 1 + max(half, shown.tracks.size - shown.currentIndex - 1))

            val entries = loadAudioInRange(startIndex, endIndex, previous, currentAudio, next)
            allPreviousUris = previous
            allNextUris = next
            _queueState.value = QueueState(
                tracks = entries,
                currentIndex = entries.indexOfFirst { it.isCurrent }.coerceAtLeast(0),
                totalSize = total,
                loadedRange = startIndex until endIndex,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _queueState.update { it.copy(isLoading = false, error = e.message) }
        }
    }

    fun onScrollPositionChanged(firstVisibleIndex: Int, lastVisibleIndex: Int) {
        val state = _queueState.value
        if (state.isLoading || state.tracks.isEmpty()) return
        if (state.isLoadingPrevious || state.isLoadingNext) return

        val loadedRange = state.loadedRange
        val canonicalFirst = loadedRange.first + firstVisibleIndex
        val canonicalLast = loadedRange.first + lastVisibleIndex

        if (canonicalFirst < loadedRange.first + PREFETCH_THRESHOLD && loadedRange.first > 0) {
            loadPreviousPage()
        } else if (canonicalLast > loadedRange.last - PREFETCH_THRESHOLD && loadedRange.last + 1 < state.totalSize) {
            loadNextPage()
        }
    }

    private fun loadPreviousPage() {
        if (previousLoadJob?.isActive == true) return
        previousLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val state = _queueState.value
                val currentRange = state.loadedRange
                val newStartIndex = max(0, currentRange.first - PAGE_SIZE)
                if (newStartIndex >= currentRange.first) return@launch

                _queueState.update { it.copy(isLoadingPrevious = true, error = null) }

                val newEntries = loadAudioInRange(newStartIndex, currentRange.first)

                _queueState.update { current ->
                    current.copy(
                        tracks = newEntries + current.tracks,
                        currentIndex = current.currentIndex + newEntries.size,
                        loadedRange = newStartIndex..current.loadedRange.last,
                        isLoadingPrevious = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _queueState.update { it.copy(isLoadingPrevious = false, error = e.message) }
            }
        }
    }

    private fun loadNextPage() {
        if (nextLoadJob?.isActive == true) return
        nextLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val state = _queueState.value
                val currentRange = state.loadedRange
                val newEndIndex = min(state.totalSize, currentRange.last + 1 + PAGE_SIZE)
                if (newEndIndex <= currentRange.last + 1) return@launch

                _queueState.update { it.copy(isLoadingNext = true, error = null) }

                val newEntries = loadAudioInRange(currentRange.last + 1, newEndIndex)

                _queueState.update { current ->
                    current.copy(
                        tracks = current.tracks + newEntries,
                        loadedRange = current.loadedRange.first until newEndIndex,
                        isLoadingNext = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _queueState.update { it.copy(isLoadingNext = false, error = e.message) }
            }
        }
    }

    /** The entries at [startIndex] until [endIndex] of previous + current + next. */
    private suspend fun loadAudioInRange(
        startIndex: Int,
        endIndex: Int,
        previous: List<QueueTrackDto> = allPreviousUris,
        currentAudio: PlayableAudio? = null,
        next: List<QueueTrackDto> = allNextUris,
    ): List<QueueEntry> = withContext(Dispatchers.IO) {
        val slots = (startIndex until endIndex).map { i ->
            if (i < previous.size) previous[i] else next.getOrNull(i - previous.size - 1)
        }
        // A failed lookup throws: a page with holes would lose those songs at the next edit.
        val (trackUris, episodeUris) = slots.mapNotNull { it?.uri }.distinct()
            .partition { it.startsWith("spotify:track:") }
        val byUri = metadata.getTrackMetadata(trackUris).associate { it.uri to it.toPlayableAudio() } +
            metadata.getEpisodeMetadata(episodeUris).associate { it.uri to it.toPlayableAudio() }

        slots.mapIndexedNotNull { offset, dto ->
            if (startIndex + offset == previous.size) currentAudio?.let { QueueEntry(nextId(), it, false, isCurrent = true) }
            else dto?.let { d -> byUri[d.uri]?.let { QueueEntry(nextId(), it, d.isQueue) } }
        }
    }

    /** Takes over the list as the user arranged it; [entries] are the loaded ones. */
    fun setQueueEntries(entries: List<QueueEntry>) {
        val state = _queueState.value
        val playing = playbackStateHolder.state.value.currentAudio?.uri
        val was = entries.indexOfFirst { it.isCurrent }
        // The song may have ended during the drag: then the next one of that name is current.
        val index = (maxOf(was, 0)..entries.lastIndex).firstOrNull { entries[it].audio.uri == playing }
        if (index == null) {
            edits.update { it + 1 }
            return
        }
        previousLoadJob?.cancel()
        nextLoadJob?.cancel()
        val head = allPreviousUris.take(state.loadedRange.first)
        val tail = allNextUris.drop((state.loadedRange.last - allPreviousUris.size).coerceAtLeast(0))
        val arranged = entries.mapIndexed { i, entry -> entry.copy(isCurrent = i == index) }
        val dtos = arranged.map { QueueTrackDto(it.audio.uri, it.isQueue) }
        allPreviousUris = head + dtos.take(index)
        allNextUris = dtos.drop(index + 1) + tail
        val upcoming = allNextUris.map { it.uri }

        _queueState.value = QueueState(
            tracks = arranged,
            currentIndex = index,
            totalSize = head.size + entries.size + tail.size,
            loadedRange = head.size until (head.size + entries.size)
        )
        savedQueueRepository.debouncedSaveQueue(
            SavedQueue(
                id = "current",
                name = "Current Queue",
                trackUris = allPreviousUris.map { it.uri } + playing!! + upcoming,
                currentIndex = allPreviousUris.size,
            )
        )
        viewModelScope.launch(Dispatchers.IO) {
            spirc.setQueue(upcoming.toTypedArray(), playing)
            edits.update { it + 1 }
        }
    }

    private suspend fun loadPreviousUris(): List<QueueTrackDto> = withContext(Dispatchers.IO) {
        try {
            spirc.previousTracks()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun loadNextUris(): List<QueueTrackDto> = withContext(Dispatchers.IO) {
        try {
            spirc.nextTracks()
        } catch (e: Exception) {
            emptyList()
        }
    }

    override fun onCleared() {
        super.onCleared()
        previousLoadJob?.cancel()
        nextLoadJob?.cancel()
    }
}

data class QueueState(
    val tracks: List<QueueEntry> = emptyList(),
    val currentIndex: Int = 0,
    val totalSize: Int = 0,
    val loadedRange: IntRange = 0 until 0,
    val isLoading: Boolean = false,
    val isLoadingPrevious: Boolean = false,
    val isLoadingNext: Boolean = false,
    val error: String? = null
)