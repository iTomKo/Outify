package cc.tomko.outify.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cc.tomko.outify.playback.LocalOfflineDownloadManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*

private data class Summary(
    val done: Int = 0,
    val active: Int = 0,
    val failed: Int = 0,
    val fraction: Float = 0f,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DownloadBanner(uris: List<String>, modifier: Modifier = Modifier) {
    val manager = LocalOfflineDownloadManager.current
    // Summarise off the main thread; liked libraries can be large
    val flow = remember(uris) {
        manager.states.map { states ->
            var done = 0
            var active = 0
            var failed = 0
            var partial = 0f
            uris.forEach { uri ->
                val s = states[uri] ?: return@forEach
                when {
                    s.downloaded -> done++
                    s.downloading -> { active++; partial += s.progress }
                    s.error != null -> failed++
                }
            }
            Summary(done, active, failed, (done + partial) / uris.size.coerceAtLeast(1))
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }
    val summary by flow.collectAsState(Summary())
    val limited by manager.limited.collectAsState()
    val running = summary.active > 0
    val waiting = running && limited
    val fraction by animateFloatAsState(
        summary.fraction, ProgressIndicatorDefaults.ProgressAnimationSpec, label = "banner"
    )

    AnimatedVisibility(
        visible = running || summary.failed > 0,
        modifier = modifier,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        val colors = MaterialTheme.colorScheme
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = if (running) colors.secondaryContainer else colors.errorContainer,
            modifier = Modifier.fillMaxWidth().animateContentSize(),
        ) {
            Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${summary.done} of ${uris.size}",
                            style = MaterialTheme.typography.headlineSmallEmphasized,
                        )
                        Text(
                            when {
                                waiting -> "Paused by Spotify, retrying soon"
                                running -> "Downloading liked songs"
                                else -> "${summary.failed} couldn't be downloaded"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    FilledTonalIconButton(
                        onClick = {
                            if (running) manager.cancel(uris) else manager.downloadAll(uris)
                        },
                    ) {
                        Icon(
                            if (running) Icons.Rounded.Close else Icons.Rounded.Refresh,
                            contentDescription = if (running) "Cancel download" else "Retry",
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                LinearWavyProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                    // Flat while paused, so it doesn't look busy
                    amplitude = { if (running && !waiting) 1f else 0f },
                )
            }
        }
    }
}