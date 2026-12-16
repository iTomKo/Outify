package cc.tomko.outify.core.spirc

import cc.tomko.outify.soloist.SoloistManager.State
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SoloistPlayTest {
    private val ready = State(enabled = true, running = true, loggedIn = true, deviceId = "dev")
    private val starting = State(enabled = true)

    @Test fun playsWhenReady() = runTest {
        val result = playOnSoloist(MutableStateFlow(ready), { null }, { true })
        assertEquals(SoloistPlayResult.Played, result)
    }

    @Test fun startTakingLongerThan15sIsNotReady() = runTest {
        val result = playOnSoloist(MutableStateFlow(starting), { null }, { true })
        assertEquals(SoloistPlayResult.NotReady, result)
        assertEquals(15_000L, testScheduler.currentTime)
    }

    @Test fun startFinishingJustInTimePlays() = runTest {
        val state = MutableStateFlow(starting)
        var result: SoloistPlayResult? = null
        backgroundScope.launch { result = playOnSoloist(state, { null }, { true }) }
        advanceTimeBy(14_000); runCurrent()
        state.value = ready
        runCurrent()
        assertEquals(SoloistPlayResult.Played, result)
    }

    @Test fun crashDuringPlaybackFailsAfterRetries() = runTest {
        var calls = 0
        val result = playOnSoloist(MutableStateFlow(ready), { null }, { calls++; error("Soloist died") })
        assertEquals(SoloistPlayResult.Failed("Soloist died"), result)
        assertEquals(6, calls)
    }

    @Test fun disabledWhilePendingLoad() = runTest {
        val state = MutableStateFlow(starting)
        var result: SoloistPlayResult? = null
        backgroundScope.launch { result = playOnSoloist(state, { null }, { true }) }
        runCurrent()
        state.value = State(enabled = false)
        runCurrent()
        assertEquals(SoloistPlayResult.Disabled, result)
    }

    @Test fun disabledBetweenRetriesStopsRetrying() = runTest {
        val state = MutableStateFlow(ready)
        var calls = 0
        val result = playOnSoloist(state, { null }, { calls++; state.value = State(enabled = false); false })
        assertEquals(SoloistPlayResult.Disabled, result)
        assertEquals(1, calls)
    }

    @Test fun switchingToAnotherDeviceDropsTheLoad() = runTest {
        var remote: String? = null
        var calls = 0
        val result = playOnSoloist(MutableStateFlow(ready), { remote }, { calls++; remote = "tv"; false })
        assertEquals(SoloistPlayResult.Superseded, result)
        assertEquals(1, calls)
    }

    @Test fun networkChangeIsRetriedUntilItWorks() = runTest {
        var calls = 0
        val result = playOnSoloist(MutableStateFlow(ready), { null }, {
            if (++calls < 3) throw java.io.IOException("network changed") else true
        })
        assertEquals(SoloistPlayResult.Played, result)
        assertEquals(3, calls)
    }

    @Test fun queueAddsEveryTrackInOrder() {
        val added = mutableListOf<String>()
        assertEquals(true, addAllToQueue("dev", listOf("a", "b", "c")) { d, u -> added += "$d:$u"; true })
        assertEquals(listOf("dev:a", "dev:b", "dev:c"), added)
    }

    @Test fun queueStopsAtTheFirstRefusalOrFailure() {
        val added = mutableListOf<String>()
        assertEquals(false, addAllToQueue("dev", listOf("a", "b", "c")) { _, u ->
            added += u
            if (u == "b") error("no active device") else true
        })
        assertEquals(listOf("a", "b"), added)
    }

    @Test fun emptyQueueRequestIsNotASuccess() {
        assertEquals(false, addAllToQueue("dev", emptyList()) { _, _ -> true })
    }
}
