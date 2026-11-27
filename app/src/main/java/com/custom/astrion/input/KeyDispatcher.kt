package com.custom.astrion.input

import android.view.KeyEvent

/** Delayed callbacks, so the timing below runs on a Handler on device and a fake clock in tests. */
interface KeyTimers {
    fun postDelayed(r: Runnable, delayMs: Long)
    fun remove(r: Runnable)
}

/**
 * Tap vs hold vs double-tap for the bound hardware keys, in one place that a
 * unit test can drive with a fake clock. It used to live inline in
 * MainActivity.dispatchKeyEvent, untested, and only knew tap and hold.
 *
 *  - keys with a long-press binding fire their SHORT action on release (if
 *    released before [longPressMs]) or their LONG action once held past it;
 *  - keys with a double-tap binding hold their SHORT action back for
 *    [doubleTapMs] after release, in case a second tap is coming;
 *  - keys with only a short binding fire on DOWN, and again on repeats when
 *    [HardwareKeyRouter.repeatsWhileHeld] says so (volume, channel).
 *
 * Both input paths feed it: Android's KeyEvents, and the input bridge's DOWN
 * and UP edges for a press that began on a dark screen (PhoneWindowManager eats
 * that DOWN to wake the display). Sharing one dispatcher is what lets a dark
 * press be a hold or a double too, instead of always a tap on DOWN.
 *
 * Ported from upstream baes-cloud/astrion-dashboard (8143ff9, 6e51232), keyed
 * by [HardwareKey] rather than keycode so the bridge's scancodes route through
 * it unchanged, and keeping our per-page repeat rule.
 */
class KeyDispatcher(
    private val router: HardwareKeyRouter,
    private val timers: KeyTimers,
    /**
     * Whether this key's tap, right now, is a plain page jump. Those run on
     * DOWN even when the key also has a hold or double binding: a page jump is
     * harmless if the press turns out to be a hold, and waiting for the release
     * made the key feel slow. Resolved at press time because bindings are
     * page-scoped.
     */
    private val isPageJump: (HardwareKey) -> Boolean = { false },
    private val longPressMs: Long = LONG_PRESS_MS,
    private val doubleTapMs: Long = DOUBLE_TAP_MS,
    private val now: () -> Long = { android.os.SystemClock.uptimeMillis() },
) {
    private var pendingLong: Runnable? = null
    private var activeLongKey: HardwareKey? = null
    private var longFired = false

    // The deferred single tap and its key, so a second tap of a DIFFERENT key
    // does not consume it.
    private var pendingSingle: Runnable? = null
    private var pendingSingleKey: HardwareKey? = null

    /** The key whose tap already ran on its DOWN, so its UP does not run it again. */
    private var tapFiredOnDown: HardwareKey? = null

    /** The held key's press woke the screen, so its release is not a tap. */
    private var tapSuppressed = false

    /** The key whose first DOWN we saw, until its UP. */
    private var downKey: HardwareKey? = null
    private var downAt = 0L

    fun isBound(key: HardwareKey): Boolean =
        router.shortHandlerFor(key) != null || router.longHandlerFor(key) != null ||
            router.doubleHandlerFor(key) != null

    /**
     * Handle a DOWN or UP of a bound key. Returns false for any other action,
     * which the caller passes on to the system.
     */
    fun handle(key: HardwareKey, action: Int, repeatCount: Int): Boolean {
        val shortH = router.shortHandlerFor(key)
        val longH = router.longHandlerFor(key)
        val doubleH = router.doubleHandlerFor(key)

        when (action) {
            KeyEvent.ACTION_DOWN -> {
                // A repeat of a key whose first DOWN never reached us: the press
                // began on a dark screen and woke it (no bridge running).
                val wokeOnHold = repeatCount > 0 && downKey != key
                if (repeatCount == 0) {
                    // A second DOWN moments later with no UP between is the other
                    // path seeing the same press (bridge, then Android). Ignore
                    // it. Time-boxed, so a lost UP costs nothing on the next press.
                    if (downKey == key && now() - downAt < SAME_PRESS_MS) return true
                    downKey = key
                    downAt = now()
                }
                // A press while this key's single tap is still held back IS the
                // second tap: cancel the single and fire the double. Checked
                // before the hold timer so a double never also arms a hold.
                if (doubleH != null && repeatCount == 0 &&
                    pendingSingle != null && pendingSingleKey == key
                ) {
                    cancelPendingSingle()
                    cancelPendingLong()
                    longFired = true // suppress the short action on this release
                    activeLongKey = null
                    doubleH.invoke()
                    return true
                }
                tapFiredOnDown = null
                if (repeatCount == 0 && (longH != null || doubleH != null) && isPageJump(key)) {
                    shortH?.invoke()
                    tapFiredOnDown = key
                }
                if (longH != null) {
                    // Start the hold timer on the first press and ignore repeats --
                    // or on the first repeat of a hold that began dark, so the hold
                    // is not lost. That release must not run the tap: the press
                    // was the wake-up.
                    if (repeatCount == 0 || wokeOnHold) {
                        downKey = key
                        cancelPendingLong()
                        longFired = false
                        activeLongKey = key
                        tapSuppressed = wokeOnHold
                        val r = Runnable {
                            longFired = true
                            longH.invoke()
                        }
                        pendingLong = r
                        timers.postDelayed(r, longPressMs)
                    }
                } else if (doubleH != null) {
                    // Nothing can fire until the window closes on release. Arming
                    // on DOWN would let a held key auto-repeat into a double tap.
                    if (repeatCount == 0) {
                        longFired = false
                        activeLongKey = key
                    }
                } else if (repeatCount == 0 || router.repeatsWhileHeld(key)) {
                    shortH?.invoke()
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                if (key == downKey) downKey = null
                if ((longH != null || doubleH != null) && key == activeLongKey) {
                    cancelPendingLong()
                    activeLongKey = null
                    // Already ran on the DOWN (a page jump), or the press only
                    // woke the screen: do not run it.
                    val tap = if (tapFiredOnDown == key || tapSuppressed) null else shortH
                    tapFiredOnDown = null
                    tapSuppressed = false
                    if (!longFired) {
                        if (doubleH != null) {
                            // Hold the single back until the window closes. Still
                            // armed when the tap already ran, so a second tap is
                            // recognised as the double.
                            cancelPendingSingle()
                            val r = Runnable {
                                pendingSingle = null
                                pendingSingleKey = null
                                tap?.invoke()
                            }
                            pendingSingle = r
                            pendingSingleKey = key
                            timers.postDelayed(r, doubleTapMs)
                        } else {
                            tap?.invoke()
                        }
                    }
                }
                return true
            }
        }
        return false
    }

    /** Drop anything pending, e.g. before rebinding or on destroy. */
    fun cancelPending() {
        cancelPendingLong()
        cancelPendingSingle()
        activeLongKey = null
        downKey = null
    }

    private fun cancelPendingSingle() {
        pendingSingle?.let { timers.remove(it) }
        pendingSingle = null
        pendingSingleKey = null
    }

    private fun cancelPendingLong() {
        pendingLong?.let { timers.remove(it) }
        pendingLong = null
    }

    companion object {
        /**
         * Hold this long for a long-press action. Was 1.5 s: upstream found a
         * hold let go a little early ran the tap instead, so holds took a few
         * tries. Android's own is 0.5 s; 0.8 s keeps a firm tap a tap.
         */
        const val LONG_PRESS_MS = 800L

        /**
         * How long a key with a double-tap binding waits after a release for a
         * second tap. A real cost, not a tuning knob: that key's single tap
         * cannot fire until the window closes.
         */
        const val DOUBLE_TAP_MS = 280L

        /** Two DOWNs of one key closer than this, with no UP, are one press. */
        const val SAME_PRESS_MS = 400L
    }
}
