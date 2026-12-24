package cc.tomko.outify.ui.components.rows

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cc.tomko.outify.R
import cc.tomko.outify.playback.LocalOfflineDownloadManager
import cc.tomko.outify.playback.OfflineDownloadState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

/** Sits on top of the artwork: wavy ring while downloading, a short check when done. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ArtworkDownloadOverlay(state: OfflineDownloadState?, modifier: Modifier = Modifier) {
    val downloading = state?.downloading == true
    val downloaded = state?.downloaded == true

    // Celebrate only a download that finished while on screen, not old ones
    var wasDownloading by remember { mutableStateOf(downloading) }
    var justFinished by remember { mutableStateOf(false) }
    LaunchedEffect(downloading, downloaded) {
        val finished = wasDownloading && downloaded && !downloading
        wasDownloading = downloading
        justFinished = finished
        if (finished) {
            delay(900.milliseconds)
            justFinished = false
        }
    }

    val progress by animateFloatAsState(
        targetValue = state?.progress ?: 0f,
        animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
        label = "downloadProgress",
    )

    AnimatedVisibility(
        visible = downloading || justFinished,
        modifier = modifier,
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = justFinished,
                transitionSpec = {
                    (scaleIn(spring(dampingRatio = Spring.DampingRatioMediumBouncy)) + fadeIn())
                        .togetherWith(scaleOut() + fadeOut())
                },
                label = "downloadDone",
            ) { done ->
                val size = Modifier.fillMaxSize(0.7f)
                when {
                    done -> Icon(Icons.Rounded.Check, null, size, tint = Color.White)
                    (state?.progress ?: 0f) <= 0f -> CircularWavyProgressIndicator(
                        modifier = size,
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.25f),
                    )
                    else -> CircularWavyProgressIndicator(
                        progress = { progress },
                        modifier = size,
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.25f),
                    )
                }
            }
        }
    }
}

/** Quiet persistent marker shown before the subtitle. */
@Composable
fun DownloadedBadge(state: OfflineDownloadState?) {
    AnimatedVisibility(
        visible = state?.downloaded == true && !state.downloading,
        enter = expandHorizontally() + scaleIn(),
        exit = shrinkHorizontally() + scaleOut(),
    ) {
        Icon(
            imageVector = Icons.Rounded.DownloadForOffline,
            contentDescription = stringResource(R.string.downloaded),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(end = 4.dp).size(14.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DownloadButton(
    downloading: Boolean,
    downloaded: Boolean,
    progress: Float,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val animated by animateFloatAsState(
        targetValue = progress,
        animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
        label = "buttonProgress",
    )

    FilledTonalIconButton(
        onClick = onClick,
        modifier = modifier.size(48.dp),
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            disabledContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            disabledContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (downloading) {
                if (progress <= 0f) {
                    CircularWavyProgressIndicator(Modifier.size(40.dp))
                } else {
                    CircularWavyProgressIndicator(progress = { animated }, modifier = Modifier.size(40.dp))
                }
            }
            AnimatedContent(
                targetState = downloaded && !downloading,
                transitionSpec = { scaleIn() togetherWith scaleOut() },
                label = "buttonIcon",
            ) { done ->
                Icon(
                    imageVector = if (done) Icons.Rounded.Check else Icons.Rounded.Download,
                    contentDescription = label,
                    modifier = Modifier.size(if (downloading) 18.dp else 24.dp),
                )
            }
        }
    }
}

@Composable
fun CollectionDownloadButton(uris: List<String>) {
    if (uris.isEmpty()) return

    val manager = LocalOfflineDownloadManager.current
    val states by manager.states.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmRemove by remember { mutableStateOf(false) }

    // Picks up tracks downloaded in earlier sessions
    LaunchedEffect(uris) { uris.forEach(manager::refresh) }

    val items = uris.map { states[it] ?: OfflineDownloadState() }
    val downloading = items.any { it.downloading }
    val downloaded = items.all { it.downloaded }
    val progress = items.sumOf {
        if (it.downloaded) 1.0 else it.progress.toDouble()
    }.toFloat() / items.size

    DownloadButton(
        downloading = downloading,
        downloaded = downloaded,
        progress = progress,
        label = when {
            downloading -> "Downloading"
            downloaded -> "Remove download"
            else -> "Download"
        },
        onClick = {
            when {
                downloading -> manager.cancel(uris)
                downloaded -> confirmRemove = true
                else -> manager.downloadAll(uris)
            }
        },
    )

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove this collection's downloads?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    scope.launch { uris.forEach { manager.remove(it) } }
                }) { Text("Remove") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) { Text("Cancel") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LikedDownloadButton(uris: List<String>) {
    if (uris.isEmpty()) return

    val manager = LocalOfflineDownloadManager.current
    val states by manager.states.collectAsState()
    val batch by manager.likedBatch.collectAsState()
    val scope = rememberCoroutineScope()
    var showSheet by remember { mutableStateOf(false) }

    val items = batch.map { states[it] ?: OfflineDownloadState() }
    val downloading = items.any { it.downloading }
    val progress = items.sumOf { if (it.downloaded) 1.0 else it.progress.toDouble() }
        .toFloat() / items.size.coerceAtLeast(1)

    DownloadButton(
        downloading = downloading,
        downloaded = uris.all { states[it]?.downloaded == true },
        progress = progress,
        label = if (downloading) "Cancel download" else "Download liked songs",
        onClick = { if (downloading) manager.cancel(batch) else showSheet = true },
    )

    if (!showSheet) return

    LaunchedEffect(uris) { uris.forEach(manager::refresh) }

    // Wait until every track has been checked, or saved ones would be counted as missing
    val ready = uris.all { it in states }
    val remaining = uris.filter { states[it]?.downloaded != true }
    val saved = uris.filter { states[it]?.downloaded == true }

    var chosen by remember { mutableIntStateOf(50) }
    val count = chosen.coerceAtMost(remaining.size)

    ModalBottomSheet(onDismissRequest = { showSheet = false }) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                when {
                    !ready -> "Checking downloads"
                    remaining.isEmpty() -> "All liked songs are downloaded"
                    else -> "Download next $count"
                },
                style = MaterialTheme.typography.headlineSmall,
            )
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())

            if (ready && remaining.isNotEmpty()) {
                Text(
                    "${saved.size} saved, ${remaining.size} left",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (remaining.size > 1) {
                    Slider(
                        value = count.toFloat(),
                        onValueChange = { chosen = it.roundToInt() },
                        valueRange = 1f..remaining.size.toFloat(),
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(25, 50, 100).filter { it < remaining.size }.forEach { n ->
                        FilterChip(selected = count == n, onClick = { chosen = n }, label = { Text("$n") })
                    }
                    FilterChip(
                        selected = count == remaining.size,
                        onClick = { chosen = remaining.size },
                        label = { Text("All ${remaining.size}") },
                    )
                }
            }

            Button(
                onClick = {
                    manager.downloadLiked(remaining.take(count))
                    showSheet = false
                },
                enabled = ready && remaining.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Download") }

            if (saved.isNotEmpty()) {
                TextButton(
                    onClick = {
                        scope.launch { saved.forEach { manager.remove(it) } }
                        showSheet = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Remove ${saved.size} downloaded") }
            }
        }
    }
}