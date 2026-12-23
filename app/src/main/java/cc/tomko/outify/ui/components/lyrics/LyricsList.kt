package cc.tomko.outify.ui.components.lyrics

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.tomko.outify.core.model.LyricLine
import cc.tomko.outify.ui.components.bottomsheet.playback.CenterActiveLineEffect
import cc.tomko.outify.utils.RomanizationUtil

@Composable
internal fun LyricsList(
    lyrics: List<LyricLine>,
    currentPositionMs: Long,
    isSynced: Boolean,
    activeLineColor: Color,
    inactiveTextColor: Color,
    onLineClick: (Long) -> Unit,
    romanize: Boolean,
) {
    val listState = rememberLazyListState()
    val focus = rememberLyricsFocus(listState, enabled = isSynced)

    val activeIndex = if (isSynced) {
        lyrics.indexOfLast { it.timestampMs <= currentPositionMs }.coerceAtLeast(0)
    } else {
        -1
    }

    CenterActiveLineEffect(
        listState = listState,
        activeIndex = activeIndex,
        enabled = isSynced && lyrics.isNotEmpty() && !focus.browsing
    )

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(bottom = 160.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            itemsIndexed(lyrics) { index, line ->
                val isActive = !isSynced || index == activeIndex

                val textColor by animateColorAsState(
                    targetValue = when {
                        isActive -> activeLineColor
                        index < activeIndex -> inactiveTextColor.copy(alpha = 0.4f)
                        else -> inactiveTextColor.copy(alpha = 0.6f)
                    },
                    animationSpec = tween(200),
                    label = "textColor"
                )

                val scale = animateFloatAsState(
                    targetValue = if (isActive) 1f else 20f / 22f,
                    animationSpec = tween(250),
                    label = "lineScale"
                )

                val romanizedText = remember(line.text, romanize) {
                    if (romanize) RomanizationUtil.romanize(line.text) else null
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            focus.sync()
                            onLineClick(line.timestampMs)
                        }
                        .graphicsLayer {
                            scaleX = scale.value
                            scaleY = scale.value
                            transformOrigin = TransformOrigin(0f, 0.5f)
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                            with(focus) { frost(index, isActive) }
                        }
                        // Inside the layer, so the blur has room and is not cut off.
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = line.text,
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 22.sp,
                            lineHeight = 27.sp
                        ),
                        color = textColor,
                        modifier = Modifier.fillMaxWidth()
                    )

                    AnimatedVisibility(
                        visible = romanizedText != null && romanizedText != line.text,
                        enter = fadeIn(tween(250)) + expandVertically(tween(250)),
                        exit = fadeOut(tween(200)) + shrinkVertically(tween(200))
                    ) {
                        Text(
                            text = romanizedText ?: "",
                            style = MaterialTheme.typography.headlineSmall.copy(
                                fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                                fontSize = 17.sp
                            ),
                            color = textColor
                        )
                    }
                }
            }
        }

        LyricsSyncButton(
            focus = focus,
            // Sits above the playback controls overlay.
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 176.dp)
        )
    }
}