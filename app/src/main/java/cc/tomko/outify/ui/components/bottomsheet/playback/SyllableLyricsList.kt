package cc.tomko.outify.ui.components.bottomsheet.playback

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.tomko.outify.ui.components.lyrics.LyricsSyncButton
import cc.tomko.outify.ui.components.lyrics.rememberLyricsFocus
import cc.tomko.outify.lyrics.Lyrics as ProviderLyrics
import cc.tomko.outify.lyrics.LyricLine as ProviderLyricLine
import cc.tomko.outify.lyrics.LyricSegment as ProviderLyricSegment
import cc.tomko.outify.utils.RomanizationUtil

/** Shared centering behavior for line-level and timed-segment lyrics. */
@Composable
internal fun CenterActiveLineEffect(
    listState: LazyListState,
    activeIndex: Int,
    enabled: Boolean,
) {
    LaunchedEffect(activeIndex, enabled) {
        if (!enabled) return@LaunchedEffect

        // Distance from the line's center to the viewport's center, null if off screen.
        fun distanceToCenter(): Float? {
            val info = listState.layoutInfo
            val item = info.visibleItemsInfo.find { it.index == activeIndex } ?: return null
            val viewportHeight = info.viewportEndOffset - info.viewportStartOffset
            return (item.offset + item.size / 2 - viewportHeight / 2).toFloat()
        }

        if (distanceToCenter() == null) {
            val info = listState.layoutInfo
            val viewportHeight = info.viewportEndOffset - info.viewportStartOffset
            listState.animateScrollToItem(
                index = activeIndex,
                scrollOffset = -(viewportHeight / 2)
            )
        }

        // Also corrects the half-line error left after a long jump.
        distanceToCenter()?.let {
            listState.animateScrollBy(
                value = it,
                animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing)
            )
        }
    }
}

/** Frame-driven position, re-anchored when the real playback position updates. */
@Composable
private fun rememberSmoothPositionMs(positionMs: Long, isPlaying: Boolean): MutableLongState {
    val smooth = remember { mutableLongStateOf(positionMs) }
    LaunchedEffect(positionMs, isPlaying) {
        smooth.longValue = positionMs
        if (!isPlaying) return@LaunchedEffect

        val anchor = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                smooth.longValue = positionMs + (now - anchor) / 1_000_000
            }
        }
    }
    return smooth
}

/** Renders TTML syllables with progressive fill. */
@Composable
internal fun SyllableLyricsList(
    lyrics: ProviderLyrics,
    positionMs: Long,
    isPlaying: Boolean,
    activeLineColor: Color,
    inactiveTextColor: Color,
    onLineClick: (Long) -> Unit,
    romanize: Boolean,
) {
    val listState = rememberLazyListState()
    val focus = rememberLyricsFocus(listState, enabled = true)
    val lines = lyrics.lines
    val activeIndex = lines.indexOfLast { it.startMs <= positionMs }.coerceAtLeast(0)
    val smoothPosition = rememberSmoothPositionMs(positionMs, isPlaying)
    val primaryAgent = remember(lines) { lines.firstNotNullOfOrNull { it.agent } }

    CenterActiveLineEffect(
        listState = listState,
        activeIndex = activeIndex,
        enabled = lines.isNotEmpty() && !focus.browsing
    )

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(bottom = 160.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            itemsIndexed(lines) { index, line ->
                SyllableLyricLine(
                    line = line,
                    state = when {
                        index < activeIndex -> LineState.Sung
                        index == activeIndex -> LineState.Current
                        else -> LineState.Upcoming
                    },
                    alignEnd = line.agent != null && line.agent != primaryAgent,
                    positionProvider = { smoothPosition.longValue },
                    activeColor = activeLineColor,
                    inactiveColor = inactiveTextColor,
                    romanize = romanize,
                    frost = { with(focus) { frost(index, index == activeIndex) } },
                    onClick = {
                        focus.sync()
                        onLineClick(line.startMs)
                    }
                )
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

private enum class LineState { Sung, Current, Upcoming }

@Composable
private fun SyllableLyricLine(
    line: ProviderLyricLine,
    state: LineState,
    alignEnd: Boolean,
    positionProvider: () -> Long,
    activeColor: Color,
    inactiveColor: Color,
    romanize: Boolean,
    frost: GraphicsLayerScope.() -> Unit,
    onClick: () -> Unit,
) {
    // Not delegated with `by`: it is only read in the draw phase.
    val scale = animateFloatAsState(
        targetValue = if (state == LineState.Current) 1f else 20f / 22f,
        animationSpec = tween(250),
        label = "lineScale"
    )
    val plainColor by animateColorAsState(
        targetValue = when (state) {
            LineState.Sung -> inactiveColor.copy(alpha = 0.4f)
            LineState.Current -> activeColor
            LineState.Upcoming -> inactiveColor.copy(alpha = 0.6f)
        },
        animationSpec = tween(200),
        label = "plainColor"
    )

    val main = remember(line) { line.segments.filter { !it.isBackground } }
    val background = remember(line) { line.segments.filter { it.isBackground } }
    val align = if (alignEnd) TextAlign.End else TextAlign.Start

    // Keep the style constant so the progressive fill never reflows the line.
    val mainStyle = MaterialTheme.typography.headlineSmall.copy(
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 27.sp
    )
    val bgStyle = mainStyle.copy(
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 20.sp
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                transformOrigin = TransformOrigin(if (alignEnd) 1f else 0f, 0.5f)
                compositingStrategy = CompositingStrategy.ModulateAlpha
                frost()
            }
            // Inside the layer, so the blur has room and is not cut off.
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        @Composable
        fun TimedRow(segments: List<ProviderLyricSegment>, style: TextStyle, alpha: Float) {
            if (segments.isEmpty()) return
            val modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { this.alpha = alpha }
            if (state == LineState.Current) {
                SyllableText(
                    segments = segments,
                    style = style,
                    activeColor = activeColor,
                    inactiveColor = inactiveColor.copy(alpha = 0.45f),
                    textAlign = align,
                    positionProvider = positionProvider,
                    modifier = modifier
                )
            } else {
                Text(
                    text = segments.joinToString("") { it.text },
                    style = style,
                    color = plainColor,
                    textAlign = align,
                    modifier = modifier
                )
            }
        }

        TimedRow(main, mainStyle, alpha = 1f)
        TimedRow(background, bgStyle, alpha = 0.75f)

        if (romanize) {
            val text = main.joinToString("") { it.text }
            val romanized = remember(text) { RomanizationUtil.romanize(text) }
            if (romanized != text) {
                Text(
                    text = romanized,
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontWeight = FontWeight.Normal,
                        fontSize = 17.sp
                    ),
                    color = plainColor,
                    textAlign = align,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

/**
 * Draws the dim text once, then draws it again in the active color clipped to
 * the already-sung characters. Wrapped lines and partial words work because
 * the clip is built from per-character layout boxes.
 */
@Composable
private fun SyllableText(
    segments: List<ProviderLyricSegment>,
    style: TextStyle,
    activeColor: Color,
    inactiveColor: Color,
    textAlign: TextAlign,
    positionProvider: () -> Long,
    modifier: Modifier = Modifier,
) {
    val text = remember(segments) { segments.joinToString("") { it.text } }
    val starts = remember(segments) {
        var cursor = 0
        IntArray(segments.size) { index ->
            cursor.also { cursor += segments[index].text.length }
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    // Reused every frame to avoid allocations.
    val clip = remember { Path() }

    Box(modifier) {
        Text(
            text = text,
            style = style,
            color = inactiveColor,
            textAlign = textAlign,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = text,
            style = style,
            color = activeColor,
            textAlign = textAlign,
            onTextLayout = { layout = it },
            modifier = Modifier
                .fillMaxWidth()
                .drawWithContent {
                    val result = layout ?: return@drawWithContent
                    val position = positionProvider()
                    clip.reset()

                    segments.forEachIndexed { index, segment ->
                        val endMs = segment.endMs ?: segment.startMs
                        val duration = (endMs - segment.startMs).coerceAtLeast(1L)
                        val progress = ((position - segment.startMs).toFloat() / duration)
                            .coerceIn(0f, 1f)
                        if (progress <= 0f) return@forEachIndexed

                        val count = segment.text.length
                        for (offset in 0 until count) {
                            val charIndex = starts[index] + offset
                            if (charIndex >= result.layoutInput.text.length) break
                            val fill = (progress * count - offset).coerceIn(0f, 1f)
                            if (fill <= 0f) break

                            val box = result.getBoundingBox(charIndex)
                            val line = result.getLineForOffset(charIndex)
                            val isRtl =
                                result.getParagraphDirection(line) == ResolvedTextDirection.Rtl
                            val left = if (isRtl) box.right - box.width * fill else box.left
                            clip.addRect(Rect(left, box.top, left + box.width * fill, box.bottom))
                        }
                    }
                    clipPath(clip) { this@drawWithContent.drawContent() }
                }
        )
    }
}