package com.custom.astrion.input

import android.view.KeyEvent.ACTION_DOWN
import android.view.KeyEvent.ACTION_UP
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class KeyDispatcherTest {
    private class FakeTimers : KeyTimers {
        var now = 0L
        private val due = mutableListOf<Pair<Long, Runnable>>()
        override fun postDelayed(r: Runnable, delayMs: Long) { due += (now + delayMs) to r }
        override fun remove(r: Runnable) { due.removeAll { it.second === r } }
        fun advance(ms: Long) {
            now += ms
            while (true) {
                val next = due.filter { it.first <= now }.minByOrNull { it.first } ?: break
                due.remove(next)
                next.second.run()
            }
        }
    }

    private lateinit var router: HardwareKeyRouter
    private lateinit var timers: FakeTimers
    private lateinit var d: KeyDispatcher
    private val fired = mutableListOf<String>()
    private var repeats = false
    private var pageJump = false

    @Before
    fun setUp() {
        router = HardwareKeyRouter()
        timers = FakeTimers()
        fired.clear()
        repeats = false
        pageJump = false
        d = KeyDispatcher(router, timers, isPageJump = { pageJump }, now = { timers.now })
    }

    private fun bindShort(k: HardwareKey) = router.on(k, repeats = { repeats }) { fired += "short"; true }
    private fun bindLong(k: HardwareKey) = router.onLong(k) { fired += "long"; true }
    private fun bindDouble(k: HardwareKey) = router.onDouble(k) { fired += "double"; true }

    private val K = HardwareKey.CENTER

    @Test fun shortOnlyFiresOnDown() {
        bindShort(K)
        d.handle(K, ACTION_DOWN, 0)
        assertEquals(listOf("short"), fired)
        d.handle(K, ACTION_UP, 0)
        assertEquals(listOf("short"), fired)
    }

    @Test fun repeatsOnlyWhenTheBindingRepeats() {
        bindShort(K)
        d.handle(K, ACTION_DOWN, 0)
        d.handle(K, ACTION_DOWN, 1)
        assertEquals(1, fired.size)
        repeats = true
        d.handle(K, ACTION_DOWN, 2)
        assertEquals(2, fired.size)
    }

    @Test fun tapOnAHoldableKeyFiresOnRelease() {
        bindShort(K); bindLong(K)
        d.handle(K, ACTION_DOWN, 0)
        assertEquals(emptyList<String>(), fired)
        timers.advance(300)
        d.handle(K, ACTION_UP, 0)
        assertEquals(listOf("short"), fired)
    }

    @Test fun holdFiresLongAndNotShort() {
        bindShort(K); bindLong(K)
        d.handle(K, ACTION_DOWN, 0)
        timers.advance(KeyDispatcher.LONG_PRESS_MS)
        d.handle(K, ACTION_UP, 0)
        assertEquals(listOf("long"), fired)
    }

    @Test fun holdThatBeganDarkStillCounts() {
        // No bridge: Android ate the first DOWN, so the first thing seen is a repeat.
        bindShort(K); bindLong(K)
        d.handle(K, ACTION_DOWN, 1)
        timers.advance(KeyDispatcher.LONG_PRESS_MS)
        d.handle(K, ACTION_UP, 0)
        assertEquals(listOf("long"), fired)
    }

    @Test fun darkPressReleasedEarlyIsNotATap() {
        bindShort(K); bindLong(K)
        d.handle(K, ACTION_DOWN, 1)
        timers.advance(200)
        d.handle(K, ACTION_UP, 0)
        assertEquals(emptyList<String>(), fired)
    }

    @Test fun doubleTapFiresDoubleOnly() {
        bindShort(K); bindDouble(K)
        d.handle(K, ACTION_DOWN, 0); d.handle(K, ACTION_UP, 0)
        timers.advance(100)
        d.handle(K, ACTION_DOWN, 0); d.handle(K, ACTION_UP, 0)
        timers.advance(1000)
        assertEquals(listOf("double"), fired)
    }

    @Test fun singleTapOnDoubleKeyWaitsForTheWindow() {
        bindShort(K); bindDouble(K)
        d.handle(K, ACTION_DOWN, 0); d.handle(K, ACTION_UP, 0)
        timers.advance(KeyDispatcher.DOUBLE_TAP_MS - 1)
        assertEquals(emptyList<String>(), fired)
        timers.advance(1)
        assertEquals(listOf("short"), fired)
    }

    @Test fun pageJumpRunsOnDownEvenWithAHold() {
        bindShort(K); bindLong(K)
        pageJump = true
        d.handle(K, ACTION_DOWN, 0)
        assertEquals(listOf("short"), fired)
        d.handle(K, ACTION_UP, 0)
        assertEquals(listOf("short"), fired)
    }

    @Test fun samePressFromBothPathsRunsOnce() {
        // The bridge and Android both report one press that woke the screen.
        bindShort(K)
        d.handle(K, ACTION_DOWN, 0)
        timers.now += 50
        d.handle(K, ACTION_DOWN, 0)
        d.handle(K, ACTION_UP, 0)
        d.handle(K, ACTION_UP, 0)
        assertEquals(listOf("short"), fired)
    }

    @Test fun lostReleaseDoesNotEatTheNextPress() {
        bindShort(K)
        d.handle(K, ACTION_DOWN, 0)
        timers.now += KeyDispatcher.SAME_PRESS_MS + 100
        d.handle(K, ACTION_DOWN, 0)
        assertEquals(listOf("short", "short"), fired)
    }
}
