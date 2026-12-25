package cc.tomko.outify.playback

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Spaces out downloads: a little faster after each success, much slower after a refusal. */
class DownloadPacer {
    private val minGap = 100.milliseconds
    private val maxGap = 60.seconds

    private val turn = Mutex()
    private val mutableLimited = MutableStateFlow(false)
    val limited = mutableLimited.asStateFlow()

    private var gap = 2.seconds
    private var refusals = 0
    private var nextStart = TimeSource.Monotonic.markNow()
    private var blockedUntil = TimeSource.Monotonic.markNow()

    /** Suspends until the next download may start. */
    suspend fun awaitTurn() = turn.withLock {
        try {
            while (true) {
                val (blocked, spaced) = synchronized(this) {
                    -blockedUntil.elapsedNow() to -nextStart.elapsedNow()
                }
                val wait = maxOf(blocked, spaced)
                if (!wait.isPositive()) break
                mutableLimited.value = blocked.isPositive()
                delay(wait)
            }
            synchronized(this) { nextStart = TimeSource.Monotonic.markNow() + gap }
        } finally {
            mutableLimited.value = false
        }
    }

    @Synchronized
    fun succeeded() {
        refusals = 0
        gap = (gap * 0.9).coerceAtLeast(minGap)
    }

    @Synchronized
    fun refused() {
        // Parallel downloads refused together count as one incident
        if (blockedUntil.hasNotPassedNow()) return
        refusals++
        gap = (gap * 2).coerceAtMost(maxGap)
        val cooldown = (30.seconds * (1 shl (refusals - 1).coerceAtMost(4))).coerceAtMost(5.minutes)
        blockedUntil = TimeSource.Monotonic.markNow() + cooldown
    }
}