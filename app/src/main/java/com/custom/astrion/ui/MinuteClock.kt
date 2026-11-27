package com.custom.astrion.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.stateIn

/**
 * One shared minute clock for everything that shows the time.
 *
 * The clock card and the status bar each ran their own 10 s loop for as long
 * as they were composed, and the screensaver a third, minute-aligned one. This
 * follows Android's own ACTION_TIME_TICK instead: sent once a minute, on the
 * minute, only while the device is awake, so it costs no wake-ups and nothing
 * runs between ticks. SCREEN_ON is in the filter because a coroutine delay does
 * not count time spent suspended, so the old loops could show a stale time for
 * most of a minute after a wake; the tick gets it right at once. Upstream
 * 0256357 (one shared minute clock).
 *
 * Shared while anything is watching, and stopped five seconds after the last
 * watcher goes.
 */
object MinuteClock {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var flow: StateFlow<Long>? = null

    fun now(context: Context): StateFlow<Long> = flow ?: synchronized(this) {
        flow ?: build(context.applicationContext).also { flow = it }
    }

    private fun build(app: Context): StateFlow<Long> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                trySend(System.currentTimeMillis())
            }
        }
        ContextCompat.registerReceiver(
            app,
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        trySend(System.currentTimeMillis())
        awaitClose { runCatching { app.unregisterReceiver(receiver) } }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), System.currentTimeMillis())
}

/** The current time in ms, updated on the minute. */
@Composable
fun rememberMinuteClock(): State<Long> = MinuteClock.now(LocalContext.current).collectAsState()
