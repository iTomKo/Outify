package cc.tomko.outify.ui.components.lyrics

import android.app.ActivityManager
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cc.tomko.outify.R
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private const val PIN = 0.5f // where the sung line rests (0 = top, 1 = bottom)
private const val CURVE = 0.45f // blur fallof
private const val VEIL = 0.3f // extra fade at the far edges
private const val RESUME_MS = 4_000L // idle time before auto re-sync
private val BLUR_STEPS = listOf(1.dp, 2.dp, 3.dp)

@Stable
class LyricsFocus internal constructor(private val listState: LazyListState) {
    var browsing by mutableStateOf(false)
        private set

    internal var frost: State<Float> = mutableStateOf(0f)
    internal var blurs: List<BlurEffect> = emptyList()

    fun browse() { browsing = true }
    fun sync() { browsing = false }

    /** Call from inside graphicsLayer {}: runs in the draw phase, so no recomposition. */
    fun GraphicsLayerScope.frost(index: Int, isActive: Boolean) {
        val amount = frost.value
        if (isActive || amount == 0f) return

        listState.firstVisibleItemScrollOffset // redraw on every scroll step
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == index }

        val softness = if (item == null) {
            1f
        } else {
            val height = (info.viewportEndOffset - info.viewportStartOffset).toFloat()
            val travel = item.offset + item.size / 2f - info.viewportStartOffset - height * PIN
            val reach = height * if (travel >= 0) 1f - PIN else PIN
            (abs(travel) / reach.coerceAtLeast(1f)).coerceAtMost(1f).pow(CURVE)
        } * amount

        alpha = 1f - VEIL * softness
        val step = (softness * blurs.size).roundToInt()
        if (step > 0 && blurs.isNotEmpty()) renderEffect = blurs[step - 1]
    }
}

@Composable
fun rememberLyricsFocus(listState: LazyListState, enabled: Boolean): LyricsFocus {
    val focus = remember(listState) { LyricsFocus(listState) }
    val context = LocalContext.current
    val density = LocalDensity.current

    // RenderEffect needs API 31. Weak devices only get the fade.
    val canBlur = remember(context) {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !context.getSystemService(ActivityManager::class.java).isLowRamDevice
    }
    // Built once and reused, never allocated per frame.
    focus.blurs = remember(canBlur, density) {
        if (!canBlur) emptyList()
        else BLUR_STEPS.map {
            val px = with(density) { it.toPx() }
            BlurEffect(px, px, TileMode.Decal)
        }
    }

    // One animation shared by every line.
    focus.frost = animateFloatAsState(
        targetValue = if (enabled && !focus.browsing) 1f else 0f,
        animationSpec = tween(250),
        label = "frost"
    )

    // Only finger drags count, so our own auto-scroll never triggers this.
    LaunchedEffect(focus, enabled) {
        if (!enabled) {
            focus.sync()
            return@LaunchedEffect
        }
        listState.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) focus.browse()
        }
    }

    // The timer restarts whenever the list moves again.
    val scrolling = listState.isScrollInProgress
    LaunchedEffect(focus.browsing, scrolling) {
        if (focus.browsing && !scrolling) {
            delay(RESUME_MS)
            focus.sync()
        }
    }

    return focus
}

@Composable
fun LyricsSyncButton(focus: LyricsFocus, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = focus.browsing,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        ExtendedFloatingActionButton(
            onClick = focus::sync,
            icon = { Icon(Icons.Default.Sync, contentDescription = null) },
            text = { Text(stringResource(R.string.lyrics_resync)) }
        )
    }
}