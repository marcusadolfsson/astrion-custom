package com.custom.astrion.cards.impl

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import com.custom.astrion.cards.CardConfig
import com.custom.astrion.cards.CardContext
import com.custom.astrion.cards.CardRenderer
import com.custom.astrion.input.HardwareKey
import com.custom.astrion.ui.ackColor
import com.custom.astrion.ui.pressFeedback
import com.custom.astrion.ui.rememberPressFeedback
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The HA100's physical keys drawn on screen -- the "remote deck" from the
 * iPhone app (astrion-ios iOS/RemoteDeck.swift), ported for the Pixel Tablet.
 *
 * Like [DpadCard] it fires LOGICAL hardware keys through the app's own router
 * (`ctx.onHardwareKey`) instead of calling services, so every key does exactly
 * what the layout's `hotkeys:` say -- page-scoped overrides included -- and the
 * deck drives whichever room is on screen. Voice works the same way: VOICE is
 * bound to `action: voice`.
 *
 * What it adds over [DpadCard]:
 *  - The pad is a TOUCH SURFACE as well as buttons: a flick sends that
 *    direction, and a long drag keeps stepping every [STEP_DP], like the Apple
 *    TV remote's clickpad. Arrows and OK still work as plain taps.
 *  - Volume repeats while held (400 ms, then every 200 ms), like the real key,
 *    and shows the level between the buttons.
 *  - Channel left / volume right of the pad, transport + voice + mute below.
 *
 *   - type: remote_deck
 *     options:
 *       volume_entity: input_number.lr_sonos_volume_cache   # level readout
 *       mute_entity: media_player.living_room               # is_volume_muted
 *       key_size: 64                                        # round keys, dp
 *       transport:                                          # default below
 *         - {key: LIGHT, icon: rewind}
 *         - {key: CURTAIN, icon: play_pause}
 *         - {key: AC, icon: forward}
 */
class RemoteDeckCard : CardRenderer {
    override val type = "remote_deck"

    private val PAD = Color(0xFF16303A)
    private val KEY = Color(0xFF1E3841)
    private val ACCENT = Color(0xFF2E7D95)
    private val TINT = Color(0xFF9FD4E3)
    private val SECONDARY = Color(0xFF93AFB6)
    private val DANGER = Color(0xFFE06C6C)

    /** First swipe step fires early so a short flick still counts. */
    private val FIRST_STEP_DP = 28f
    private val STEP_DP = 80f

    private data class TBtn(val key: HardwareKey, val icon: ImageVector)

    private val TRANSPORT_ICONS = mapOf(
        "rewind" to Icons.Filled.FastRewind,
        "forward" to Icons.Filled.FastForward,
        "play_pause" to Icons.Filled.PlayArrow,
        "play" to Icons.Filled.PlayArrow,
        "pause" to Icons.Filled.Pause,
        "stop" to Icons.Filled.Stop,
        "prev" to Icons.Filled.SkipPrevious,
        "next" to Icons.Filled.SkipNext,
    )

    private fun transport(config: CardConfig): List<TBtn> {
        val raw = config.options["transport"] as? List<*>
            ?: return listOf(
                TBtn(HardwareKey.LIGHT, Icons.Filled.FastRewind),
                TBtn(HardwareKey.CURTAIN, Icons.Filled.PlayArrow),
                TBtn(HardwareKey.AC, Icons.Filled.FastForward),
            )
        return raw.mapNotNull { b ->
            val m = b as? Map<*, *> ?: return@mapNotNull null
            val key = runCatching {
                HardwareKey.valueOf((m["key"] as? String).orEmpty().uppercase())
            }.getOrNull() ?: return@mapNotNull null
            TBtn(key, TRANSPORT_ICONS[(m["icon"] as? String).orEmpty().lowercase()] ?: Icons.Filled.PlayArrow)
        }
    }

    @Composable
    override fun Render(config: CardConfig, ctx: CardContext) {
        val s = config.int("key_size", 64).coerceIn(40, 120).dp
        val volume = config.string("volume_entity")?.let { ctx.entities[it]?.state?.toDoubleOrNull() }
        val muted = config.string("mute_entity")
            ?.let { ctx.entities[it]?.attrString("is_volume_muted") } == "true"
        val tbtns = remember(config) { transport(config) }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(Color(0xFF13262D))
                .padding(horizontal = 14.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top: Back / Home / Menu.
            Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                RoundKey(ctx, HardwareKey.BACK, Icons.AutoMirrored.Filled.ArrowBack, s)
                RoundKey(ctx, HardwareKey.HOME, Icons.Filled.Home, s)
                RoundKey(ctx, HardwareKey.MENU, Icons.Filled.Menu, s)
            }

            // Middle: channel | pad | volume. The pad takes what is left, square.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val d = min(maxWidth - s * 2 - 24.dp, 340.dp).coerceAtLeast(160.dp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RoundKey(ctx, HardwareKey.PAGE_UP, Icons.Filled.KeyboardArrowUp, s, label = "CH")
                        Text("CH", color = SECONDARY, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        RoundKey(ctx, HardwareKey.PAGE_DOWN, Icons.Filled.KeyboardArrowDown, s, label = "CH")
                    }
                    Pad(ctx, d)
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RepeatKey(ctx, HardwareKey.VOLUME_UP, Icons.Filled.Add, s)
                        Text(
                            volume?.let { "%.0f".format(it) } ?: "–",
                            color = if (muted) DANGER else SECONDARY,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        RepeatKey(ctx, HardwareKey.VOLUME_DOWN, Icons.Filled.Remove, s)
                    }
                }
            }

            // Bottom: voice | transport | mute.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                RoundKey(ctx, HardwareKey.VOICE, Icons.Filled.Mic, s)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    tbtns.forEachIndexed { i, b ->
                        val mid = tbtns.size == 3 && i == 1
                        RoundKey(
                            ctx, b.key, b.icon,
                            if (mid) s * 1.15f else s * 0.85f,
                            bg = if (mid) ACCENT else KEY,
                            tint = if (mid) Color.White else TINT,
                        )
                    }
                }
                RoundKey(
                    ctx, HardwareKey.MUTE,
                    if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    s,
                    tint = if (muted) DANGER else TINT,
                )
            }
        }
    }

    /**
     * The circle: four arrows and OK as tap targets, and the whole disc as a
     * swipe surface. Drag detection sits on the disc; a drag past touch slop
     * cancels the child's tap, so a swipe that starts on an arrow does not also
     * press it.
     */
    @Composable
    private fun Pad(ctx: CardContext, d: Dp) {
        val haptics = LocalHapticFeedback.current
        val density = LocalDensity.current
        val firstPx = with(density) { FIRST_STEP_DP.dp.toPx() }
        val stepPx = with(density) { STEP_DP.dp.toPx() }
        var lit by remember { mutableStateOf<HardwareKey?>(null) }
        var litTick by remember { mutableStateOf(0) }
        LaunchedEffect(litTick) {
            if (lit != null) { delay(180); lit = null }
        }
        Box(
            modifier = Modifier
                .size(d)
                .clip(CircleShape)
                .background(PAD)
                .pointerInput(Unit) {
                    var ax = 0f
                    var ay = 0f
                    var steps = 0
                    detectDragGestures(
                        onDragStart = { ax = 0f; ay = 0f; steps = 0 },
                        onDragEnd = { ax = 0f; ay = 0f; steps = 0 },
                        onDragCancel = { ax = 0f; ay = 0f; steps = 0 },
                    ) { change, drag ->
                        change.consume()
                        ax += drag.x
                        ay += drag.y
                        val need = if (steps == 0) firstPx else stepPx
                        if (maxOf(kotlin.math.abs(ax), kotlin.math.abs(ay)) >= need) {
                            val key = if (kotlin.math.abs(ax) > kotlin.math.abs(ay)) {
                                if (ax > 0) HardwareKey.RIGHT else HardwareKey.LEFT
                            } else {
                                if (ay > 0) HardwareKey.DOWN else HardwareKey.UP
                            }
                            ctx.onHardwareKey(key)
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            lit = key
                            litTick++
                            steps++
                            ax = 0f
                            ay = 0f
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val off = d * 0.33f
            Arrow(ctx, HardwareKey.UP, Icons.Filled.KeyboardArrowUp, d, lit, Modifier.offset(y = -off))
            Arrow(ctx, HardwareKey.DOWN, Icons.Filled.KeyboardArrowDown, d, lit, Modifier.offset(y = off))
            Arrow(ctx, HardwareKey.LEFT, Icons.Filled.KeyboardArrowLeft, d, lit, Modifier.offset(x = -off))
            Arrow(ctx, HardwareKey.RIGHT, Icons.Filled.KeyboardArrowRight, d, lit, Modifier.offset(x = off))
            val (state, click) = rememberPressFeedback { ctx.onHardwareKey(HardwareKey.CENTER) }
            Box(
                modifier = Modifier
                    .size(d * 0.38f)
                    .clip(CircleShape)
                    .background(ackColor(ACCENT, state))
                    .pressFeedback(state, click),
                contentAlignment = Alignment.Center,
            ) {
                Text("OK", color = Color.White, fontSize = (d.value * 0.1f).sp, fontWeight = FontWeight.Bold)
            }
        }
    }

    @Composable
    private fun Arrow(
        ctx: CardContext,
        key: HardwareKey,
        icon: ImageVector,
        d: Dp,
        lit: HardwareKey?,
        modifier: Modifier,
    ) {
        val (state, click) = rememberPressFeedback { ctx.onHardwareKey(key) }
        val on = lit == key || state.active
        Box(
            modifier = modifier
                .size(d * 0.28f)
                .clip(CircleShape)
                .pressFeedback(state, click),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = key.name,
                tint = if (on) Color.White else TINT,
                modifier = Modifier.size(d * 0.13f).scale(if (on) 1.3f else 1f),
            )
        }
    }

    @Composable
    private fun RoundKey(
        ctx: CardContext,
        key: HardwareKey,
        icon: ImageVector,
        size: Dp,
        label: String? = null,
        bg: Color = KEY,
        tint: Color = TINT,
    ) {
        val (state, click) = rememberPressFeedback { ctx.onHardwareKey(key) }
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(ackColor(bg, state))
                .pressFeedback(state, click),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = label ?: key.name, tint = tint, modifier = Modifier.size(size * 0.42f))
        }
    }

    /**
     * Fires on touch-down, then repeats while held: one step at once, a pause,
     * then every 200 ms until the finger lifts -- the physical volume key.
     */
    @Composable
    private fun RepeatKey(ctx: CardContext, key: HardwareKey, icon: ImageVector, size: Dp) {
        val scope = rememberCoroutineScope()
        val haptics = LocalHapticFeedback.current
        var pressed by remember { mutableStateOf(false) }
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(if (pressed) Color(0xFF6A8C96) else KEY)
                .pointerInput(key) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        pressed = true
                        ctx.onHardwareKey(key)
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        val job: Job = scope.launch {
                            delay(400)
                            while (true) {
                                ctx.onHardwareKey(key)
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                delay(200)
                            }
                        }
                        waitForUpOrCancellation()
                        job.cancel()
                        pressed = false
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = key.name, tint = TINT, modifier = Modifier.size(size * 0.42f))
        }
    }
}
