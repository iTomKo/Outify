package cc.tomko.outify.ui.components.bottomsheet.playback

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cc.tomko.outify.R
import cc.tomko.outify.lyrics.LyricsSource
import cc.tomko.outify.ui.viewmodel.bottomsheet.LyricsSourceState

@Composable
internal fun LyricsSourceMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    states: Map<LyricsSource, LyricsSourceState>,
    selected: LyricsSource?,
    onSelect: (LyricsSource) -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
    ) {
        LyricsSource.entries.forEach { source ->
            val state = states[source]
            DropdownMenuItem(
                text = {
                    Column {
                        Text(
                            text = stringResource(source.labelRes()),
                            fontWeight = if (source == selected) {
                                FontWeight.Bold
                            } else {
                                FontWeight.Normal
                            },
                        )
                        Text(
                            text = when (state) {
                                null,
                                LyricsSourceState.Loading -> {
                                    stringResource(R.string.lyrics_source_loading)
                                }

                                LyricsSourceState.Unavailable -> {
                                    stringResource(R.string.lyrics_source_unavailable)
                                }

                                else -> source.providerLabel()
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                leadingIcon = {
                    if (source == selected) {
                        Icon(Icons.Default.Check, contentDescription = null)
                    } else {
                        Spacer(Modifier.size(24.dp))
                    }
                },
                trailingIcon = {
                    if (state == null || state == LyricsSourceState.Loading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                },
                enabled = state is LyricsSourceState.Ready,
                onClick = { onSelect(source) },
            )
        }
    }
}

@StringRes
private fun LyricsSource.labelRes(): Int = when (this) {
    LyricsSource.TTML -> R.string.lyrics_source_syllable
    LyricsSource.LRC -> R.string.lyrics_source_line
    LyricsSource.SPOTIFY, LyricsSource.LRCLIB -> R.string.lyrics_source_line
}

private fun LyricsSource.providerLabel(): String = when (this) {
    LyricsSource.TTML -> "TTML"
    LyricsSource.LRC -> "LRC"
    LyricsSource.SPOTIFY -> "Spotify"
    LyricsSource.LRCLIB -> "LRCLIB"
}
