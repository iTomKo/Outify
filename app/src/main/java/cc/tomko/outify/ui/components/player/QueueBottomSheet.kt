package cc.tomko.outify.ui.components.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.MoveUp
import androidx.compose.material.icons.filled.RemoveCircle
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cc.tomko.outify.MyIcons
import cc.tomko.outify.R
import cc.tomko.outify.core.model.Artist
import cc.tomko.outify.core.model.Track
import cc.tomko.outify.ui.components.rows.SwipeGesture
import cc.tomko.outify.ui.components.rows.SwipeableEpisodeRowConfigured
import cc.tomko.outify.ui.components.rows.SwipeableTrackRowConfigured
import cc.tomko.outify.ui.viewmodel.player.MultiQueueViewModel
import cc.tomko.outify.ui.viewmodel.player.QueueViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SharedTransitionScope.QueueBottomSheet(
    sheetState: SheetState,
    viewModel: QueueViewModel,
    multiQueueViewModel: MultiQueueViewModel,
    onDismissRequest: () -> Unit,
    onArtistClick: (Artist) -> Unit,
    onArtworkClick: (Track) -> Unit,
) {
    val hapticFeedback = LocalHapticFeedback.current
    val queueState by viewModel.queueState.collectAsState()

    val isPlaybackPlaying by viewModel.isPlaying.collectAsState(initial = false)
    val isShuffling by viewModel.isShuffling.collectAsState(initial = false)
    val currentTrack by viewModel.currentAudio.collectAsState(initial = null)
    val likedTracksId by viewModel.likedTrackIds.collectAsState()

    val flipQueueGestures by viewModel.flipQueueGestures.collectAsState()

    val activeQueueId by multiQueueViewModel.activeQueueId.collectAsState()
    val savedQueues by multiQueueViewModel.queues.collectAsState()
    val activeQueueName = remember(activeQueueId, savedQueues) {
        savedQueues.find { it.id == activeQueueId }?.name
    }

    var showSwitcher by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }

    LaunchedEffect(viewModel, activeQueueId) {
        viewModel.loadQueue(currentTrack)
    }

    var localTracks by remember { mutableStateOf(queueState.tracks) }
    var isDragging by remember { mutableStateOf(false) }

    LaunchedEffect(queueState.tracks) {
        if (!isDragging) localTracks = queueState.tracks
    }

    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(
        onMove = { from, to ->
            val fromIndex = from.index - 1
            val toIndex = to.index - 1
            if (fromIndex >= 0 && toIndex >= 0 &&
                fromIndex in localTracks.indices &&
                toIndex in localTracks.indices
            ) {
                localTracks = localTracks.toMutableList().apply {
                    add(toIndex, removeAt(fromIndex))
                }
                isDragging = true
            }
        },
        lazyListState = listState
    )

    LaunchedEffect(listState, isDragging) {
        snapshotFlow {
            if (isDragging) null
            else {
                val info = listState.layoutInfo
                val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
                val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                first to last
            }
        }
            .distinctUntilChanged()
            .collect { indices ->
                indices?.let { (first, last) ->
                    viewModel.onScrollPositionChanged(
                        maxOf(0, first - 1),
                        maxOf(0, last - 1),
                        currentTrack
                    )
                }
            }
    }

    var hasInitialScrolled by remember { mutableStateOf(false) }

    LaunchedEffect(queueState.isLoading, queueState.tracks) {
        if (
            !hasInitialScrolled &&
            !queueState.isLoading &&
            queueState.tracks.isNotEmpty()
        ) {
            val index = queueState.currentIndex
                .coerceIn(queueState.tracks.indices)

            listState.scrollToItem(index + 1)
            hasInitialScrolled = true
        }
    }

    val currentTrackIndex = remember(localTracks, currentTrack) {
        localTracks.indexOfFirst { it.audio.uri == currentTrack?.uri }
    }

    val coroutineScope = rememberCoroutineScope()
    val showScrollToCurrent = remember(listState, currentTrackIndex) {
        derivedStateOf {
            if (currentTrackIndex == -1 || localTracks.isEmpty()) return@derivedStateOf false

            val targetIndex = currentTrackIndex + 1 // Offset by 1 due to the header spacer
            val visibleItems = listState.layoutInfo.visibleItemsInfo
            val firstVisible = visibleItems.firstOrNull()?.index ?: 0
            val lastVisible = visibleItems.lastOrNull()?.index ?: 0

            targetIndex !in firstVisible..lastVisible
        }
    }.value

    // Up is true, down is false
    val scrollDirectionToCurrent = remember(listState, currentTrackIndex) {
        derivedStateOf {
            if (currentTrackIndex == -1 || localTracks.isEmpty()) return@derivedStateOf null

            val targetIndex = currentTrackIndex + 1 // Offset by 1 for your header spacer
            val visibleItems = listState.layoutInfo.visibleItemsInfo
            val firstVisible = visibleItems.firstOrNull()?.index ?: 0
            val lastVisible = visibleItems.lastOrNull()?.index ?: 0

            when {
                targetIndex !in firstVisible..lastVisible -> {
                    targetIndex < firstVisible
                }

                else -> null
            }
        }
    }.value

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        modifier = Modifier
            .fillMaxWidth(),
        tonalElevation = 3.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxSize()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxSize()
                    .padding(horizontal = 20.dp)
                    .padding(top = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Header
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.QueueMusic,
                        contentDescription = stringResource(R.string.common_queue),
                        modifier = Modifier
                            .clip(MaterialShapes.Cookie9Sided.toShape())
                            .background(MaterialTheme.colorScheme.secondaryContainer)
                            .padding(12.dp)
                            .size(20.dp)
                    )

                    Spacer(modifier = Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.common_queue),
                            style = MaterialTheme.typography.headlineMediumEmphasized,
                            fontWeight = FontWeight.Black,
                        )
                        if (!queueState.isLoading && queueState.totalSize > 0) {
                            Text(
                                text = stringResource(R.string.count_songs, queueState.totalSize),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        activeQueueName?.let { name ->
                            Text(
                                text = name,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }

                    IconButton(onClick = { viewModel.toggleShuffle() }) {
                        Icon(
                            if (isShuffling) MyIcons.Shuffle else MyIcons.NoShuffle,
                            contentDescription = stringResource(R.string.cd_shuffle_queue),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    IconButton(onClick = { showSaveDialog = true }) {
                        Icon(
                            Icons.AutoMirrored.Filled.PlaylistAdd,
                            contentDescription = stringResource(R.string.common_save_queue),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    IconButton(onClick = { showSwitcher = true }) {
                        Icon(
                            Icons.Default.LibraryMusic,
                            contentDescription = stringResource(R.string.common_saved_queues),
                            tint = if (activeQueueId != null)
                                MaterialTheme.colorScheme.primary
                            else
                                MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                if (queueState.isLoadingPrevious) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                when {
                    queueState.isLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(260.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                CircularProgressIndicator()
                                Text(
                                    text = stringResource(R.string.player_loading_queue),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    queueState.tracks.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(260.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    Icons.Default.SearchOff,
                                    contentDescription = null,
                                    modifier = Modifier.size(56.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = stringResource(R.string.player_queue_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            // Spacer item to preserve index offset for reorder
                            item { Spacer(modifier = Modifier.height(0.dp)) }

                            itemsIndexed(
                                items = localTracks,
                                key = { _, item -> item.id },
                                contentType = { _, _ -> "track" },
                            ) { index, item ->

                                val isCurrentTrack =
                                    currentTrackIndex != -1 && index == currentTrackIndex
                                val isPrevious =
                                    currentTrackIndex != -1 && index < currentTrackIndex
                                val isNext = currentTrackIndex == -1 || index > currentTrackIndex

                                val prevItem = localTracks.getOrNull(index - 1)
                                val prevIsNext =
                                    currentTrackIndex == -1 || (index - 1) > currentTrackIndex

                                var rawHeaderText: String? = null
                                var rawHeaderColor: Color = Color.Unspecified

                                val showPreviousHeader =
                                    isPrevious && index == currentTrackIndex - 1

                                if (isCurrentTrack) {
                                    rawHeaderText = stringResource(R.string.queue_now_playing)
                                    rawHeaderColor = MaterialTheme.colorScheme.primary
                                } else if (isNext) {
                                    if (item.isQueue) {
                                        if (!prevIsNext || prevItem?.isQueue != true) {
                                            rawHeaderText =
                                                stringResource(R.string.queue_next_in_queue)
                                            rawHeaderColor = MaterialTheme.colorScheme.secondary
                                        }
                                    } else {
                                        if (!prevIsNext || prevItem?.isQueue == true) {
                                            rawHeaderText = "Up next"
                                            rawHeaderColor =
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    }
                                }

                                ReorderableItem(reorderState, key = item.id) { isDraggingItem ->
                                    val elevation by animateDpAsState(
                                        targetValue = if (isDraggingItem) 4.dp else 0.dp,
                                        label = "elevation"
                                    )

                                    // This prevents the item from dynamically snapping its height
                                    var frozenHeaderText by remember { mutableStateOf(rawHeaderText) }
                                    var frozenHeaderColor by remember {
                                        mutableStateOf(
                                            rawHeaderColor
                                        )
                                    }

                                    LaunchedEffect(rawHeaderText, rawHeaderColor, isDraggingItem) {
                                        if (!isDraggingItem) {
                                            frozenHeaderText = rawHeaderText
                                            frozenHeaderColor = rawHeaderColor
                                        }
                                    }

                                    val displayHeaderText =
                                        if (isDraggingItem) frozenHeaderText else rawHeaderText
                                    val displayHeaderColor =
                                        if (isDraggingItem) frozenHeaderColor else rawHeaderColor

                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .animateItem()
                                    ) {
                                        AnimatedVisibility(
                                            visible = displayHeaderText != null,
                                            enter = expandVertically() + fadeIn(),
                                            exit = shrinkVertically() + fadeOut()
                                        ) {
                                            Text(
                                                text = displayHeaderText.orEmpty(),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = displayHeaderColor,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(
                                                    start = 48.dp,
                                                    top = 12.dp,
                                                    bottom = 4.dp
                                                )
                                            )
                                        }

                                        Surface(
                                            shadowElevation = elevation,
                                            shape = RoundedCornerShape(8.dp),
                                            color = when {
                                                isDraggingItem -> MaterialTheme.colorScheme.surfaceVariant
                                                isCurrentTrack -> MaterialTheme.colorScheme.primaryContainer.copy(
                                                    alpha = 0.5f
                                                )

                                                item.isQueue -> MaterialTheme.colorScheme.secondaryContainer.copy(
                                                    alpha = 0.5f
                                                )

                                                else -> Color.Transparent
                                            },
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                IconButton(
                                                    modifier = Modifier.draggableHandle(
                                                        onDragStarted = {
                                                            hapticFeedback.performHapticFeedback(
                                                                HapticFeedbackType.LongPress
                                                            )
                                                            isDragging = true
                                                        },
                                                        onDragStopped = {
                                                            hapticFeedback.performHapticFeedback(
                                                                HapticFeedbackType.LongPress
                                                            )
                                                            isDragging = false

                                                            viewModel.setQueueEntries(localTracks)
                                                            viewModel.debouncedSaveToRepository(
                                                                localTracks
                                                            )
                                                        }
                                                    ),
                                                    onClick = {}
                                                ) {
                                                    Icon(
                                                        Icons.Default.DragIndicator,
                                                        contentDescription = stringResource(R.string.cd_reorder),
                                                        tint = if (isCurrentTrack)
                                                            MaterialTheme.colorScheme.primary
                                                        else
                                                            MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }

                                                val playNextGesture = listOf(
                                                    SwipeGesture(
                                                        thresholdFraction = 0.25f,
                                                        icon = {
                                                            Icon(
                                                                Icons.Default.MoveUp,
                                                                contentDescription = null
                                                            )
                                                        },
                                                        onTrigger = {
                                                            val currentUri = currentTrack?.uri
                                                            val mutable =
                                                                localTracks.toMutableList()
                                                            mutable.remove(item)
                                                            val currentIdx =
                                                                mutable.indexOfFirst { it.audio.uri == currentUri }
                                                            val insertAt =
                                                                (currentIdx + 1).coerceIn(
                                                                    0,
                                                                    mutable.size
                                                                )
                                                            mutable.add(insertAt, item)
                                                            val newCurrentIdx =
                                                                mutable.indexOfFirst { it.audio.uri == currentUri }
                                                                    .coerceAtLeast(0)
                                                            viewModel.setQueueEntries(
                                                                mutable,
                                                                newCurrentIdx
                                                            )
                                                            viewModel.debouncedSaveToRepository(
                                                                mutable
                                                            )
                                                        }
                                                    ),
                                                )
                                                val removeFromQueueGesture = listOf(
                                                    SwipeGesture(
                                                        thresholdFraction = 0.25f,
                                                        icon = {
                                                            Icon(
                                                                Icons.Default.RemoveCircle,
                                                                contentDescription = null
                                                            )
                                                        },
                                                        onTrigger = {
                                                            val currentUri = currentTrack?.uri
                                                            val mutable =
                                                                localTracks.toMutableList()
                                                            mutable.remove(item)
                                                            val newCurrentIdx =
                                                                mutable.indexOfFirst { it.audio.uri == currentUri }
                                                                    .coerceAtLeast(0)
                                                            viewModel.setQueueEntries(
                                                                mutable,
                                                                newCurrentIdx
                                                            )
                                                            viewModel.debouncedSaveToRepository(
                                                                mutable
                                                            )
                                                        }
                                                    )
                                                )

                                                val startGestures = if (isCurrentTrack) emptyList()
                                                else if (flipQueueGestures) removeFromQueueGesture else playNextGesture

                                                val endGestures = if (isCurrentTrack) emptyList()
                                                else if (flipQueueGestures) playNextGesture else removeFromQueueGesture

                                                if (item.audio.isEpisode()) {
                                                    SwipeableEpisodeRowConfigured(
                                                        episode = item.audio.sourceEpisode,
                                                        isPlaybackPlaying = isPlaybackPlaying,
                                                        onRowClick = {
//                                                        spirc.load(episode.toOutifyUri())
                                                        },
                                                        startGestures = startGestures,
                                                        endGestures = endGestures,
                                                    )
                                                } else {
                                                    SwipeableTrackRowConfigured(
                                                        startGestures = startGestures,
                                                        endGestures = endGestures,
                                                        track = item.audio.sourceTrack,
                                                        currentAudio = currentTrack,
                                                        isPlaybackPlaying = isPlaybackPlaying,
                                                        onRowClick = remember(item.audio.uri) {
                                                            {
//                                                            spirc.load(album.uri, item.track.uri)
                                                            }
                                                        },
                                                        isLiked = item.audio.id in likedTracksId,
                                                        onArtistClick = { onArtistClick(it) },
                                                        onArtworkClick = { onArtworkClick(item.audio.sourceTrack!!) }
                                                    )
                                                }
                                            }
                                        }

                                        if (showPreviousHeader) {
                                            Text(
                                                text = stringResource(R.string.player_previous_tracks),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(
                                                    start = 48.dp,
                                                    top = 12.dp,
                                                    bottom = 4.dp
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (queueState.isLoadingNext) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                queueState.error?.let { error ->
                    Text(
                        text = stringResource(R.string.error_format, error),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            this@ModalBottomSheet.AnimatedVisibility(
                modifier = Modifier.align(Alignment.BottomEnd),
                visible = showScrollToCurrent,
                enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
                exit = fadeOut() + slideOutVertically(targetOffsetY = { it })
            ) {
                FloatingActionButton(
                    onClick = {
                        coroutineScope.launch {
                            if (currentTrackIndex >= 0) {
                                listState.animateScrollToItem(currentTrackIndex + 1)
                            }
                        }
                    },
                    shape = CircleShape,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .padding(16.dp)
                        .size(40.dp)
                ) {
                    Icon(
                        if (scrollDirectionToCurrent
                                ?: true
                        ) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.cd_scroll_to_current)
                    )
                }
            }
        }
    }

    if (showSwitcher) {
        QueueSwitcherBottomSheet(
            viewModel = multiQueueViewModel,
            currentAudio = currentTrack,
            onDismiss = { showSwitcher = false },
        )
    }

    if (showSaveDialog) {
        QueueNameDialog(
            title = stringResource(R.string.common_save_queue),
            confirmLabel = stringResource(R.string.common_save),
            onConfirm = { name ->
                multiQueueViewModel.saveCurrentQueue(name, currentTrack)
                showSaveDialog = false
            },
            onDismiss = { showSaveDialog = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberQueueBottomSheetState(): QueueBottomSheetController {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val visible = remember { mutableStateOf(false) }
    return remember { QueueBottomSheetController(sheetState, visible) }
}

class QueueBottomSheetController @OptIn(ExperimentalMaterial3Api::class) constructor(
    val sheetState: SheetState,
    val visible: MutableState<Boolean>,
) {
    fun show() {
        visible.value = true
    }

    fun hide() {
        visible.value = false
    }
}