package com.custom.astrion.ha

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal, dependency-light Home Assistant WebSocket client.
 *
 * This speaks the *standard* HA websocket API — exactly the same handshake and
 * commands the stock HaRemote app uses (confirmed by decompiling it):
 *
 *   1. Server sends   { type: "auth_required" }
 *   2. We send        { type: "auth", access_token: "<long-lived token>" }
 *   3. Server sends   { type: "auth_ok" }  (or "auth_invalid")
 *   4. We call        get_states  to seed the entity cache
 *   5. We             subscribe_events (state_changed) for live updates
 *   6. Heartbeat via  WebSocket ping frames (OkHttp's pingInterval)
 *
 * Because it's the stock protocol, this app needs nothing from Sanytron's
 * cloud or their custom integration to function — only a reachable HA instance
 * and a long-lived access token.
 *
 * Deliberately small: one socket, a StateFlow of the entity map, a StateFlow of
 * connection status, and callService(). No Sanytron `astrion/...` events are used
 * here (those are only needed if you later want the local IR-blaster path).
 */
class HaClient(
    private val baseUrl: String,   // e.g. "http://10.0.1.10:8123" or "https://ha.example.com"
    private val token: String,     // long-lived access token
) {
    companion object {
        private const val TAG = "HaClient"
        private const val PUBLISH_INTERVAL_MS = 120L

        /** Cap on service calls held while not connected -- see callService(). */
        private const val MAX_QUEUED = 20

        /**
         * A call made while offline is still sent on reconnect if it is younger
         * than this -- and only if it [ServiceCall.replaysSafely]. The queue used
         * to have no age limit at all, so a press made during a long outage fired
         * minutes or hours later. Upstream 9789288.
         */
        internal const val SAFE_MAX_AGE_MS = 30_000L

        /**
         * The same for calls that step or flip something (scripts, remote
         * commands, toggles). Long enough to cover the re-handshake after the
         * screen comes on, which is when nearly all of these are raised; short
         * enough that a backlog never replays.
         */
        internal const val UNSAFE_MAX_AGE_MS = 5_000L

        /** How long a request (browse, forecast) waits for the socket to authenticate. */
        private const val CONNECT_WAIT_MS = 15_000L

        // Reconnect backoff: 3 s, 6 s, 12 s ... capped at a minute. It used to be
        // a flat 3 s forever, i.e. ~1,200 connection attempts an hour all night
        // whenever HA was down, each one waking the radio. Upstream 539b9b7.
        internal const val RECONNECT_MIN_MS = 3_000L
        internal const val RECONNECT_MAX_MS = 60_000L
        private const val AUTH_FAILED_RETRY_MS = 60_000L

        private const val WATCHDOG_TICK_MS = 10_000L
        /** Longer than this opening or authenticating means the attempt is dead. */
        internal const val STUCK_HANDSHAKE_MS = 45_000L
        /** Authenticated but no seed for this long: HA is wedged or the reply was lost. */
        internal const val STUCK_SEED_MS = 90_000L
        /** In ERROR past the longest backoff: the retry itself went missing. */
        internal const val STUCK_ERROR_MS = RECONNECT_MAX_MS + 30_000L

        internal fun backoffMs(attempts: Int): Long =
            (RECONNECT_MIN_MS shl attempts.coerceIn(0, 5)).coerceAtMost(RECONNECT_MAX_MS)

        /**
         * Whether a connection that has sat in [state] for [forMs] needs a fresh
         * connect. DISCONNECTED is on purpose; AUTH_FAILED has its own slow retry.
         * Upstream 3fb4bb4 / 326397f.
         */
        internal fun isStuck(state: ConnectionState, awaitingSeed: Boolean, forMs: Long): Boolean = when (state) {
            ConnectionState.CONNECTING, ConnectionState.AUTHENTICATING -> forMs >= STUCK_HANDSHAKE_MS
            ConnectionState.CONNECTED -> awaitingSeed && forMs >= STUCK_SEED_MS
            ConnectionState.ERROR -> forMs >= STUCK_ERROR_MS
            ConnectionState.DISCONNECTED, ConnectionState.AUTH_FAILED -> false
        }

        /** Whether a queued call raised [ageMs] ago is still worth sending. */
        internal fun stillWanted(call: ServiceCall, ageMs: Long): Boolean =
            ageMs <= if (call.replaysSafely) SAFE_MAX_AGE_MS else UNSAFE_MAX_AGE_MS

        private val PLAYHEAD_ATTRS = setOf("media_position", "media_position_updated_at")

        /**
         * A diff that only moves the playhead of a player that isn't playing.
         * Upstream saw a paused Cast/Plex session send one about four times a
         * second, all day: nothing on screen changes for them, but each one
         * republished the whole entity map. Kept in the store, not published.
         * Upstream 261b280.
         */
        internal fun isPlayheadNoise(plus: JsonObject?, minus: JsonObject?, state: String): Boolean {
            if (state == "playing" || plus == null) return false
            if ((minus?.get("a") as? JsonArray)?.isNotEmpty() == true) return false
            // "lu" (last_updated) and "c" (context) come with every diff.
            if (plus.keys.any { it != "a" && it != "lu" && it != "c" }) return false
            val attrs = plus["a"] as? JsonObject ?: return false
            return attrs.keys.all { it in PLAYHEAD_ATTRS }
        }
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idCounter = AtomicInteger(1)

    // The only heartbeat. There was a second, app-level HA `ping` every 30 s on
    // top of OkHttp's 20 s one; each wakes the Wi-Fi radio, and only this one
    // actually notices a dead socket (a missing pong fails the connection).
    // Upstream 64b6830.
    private val http = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    // Separate, sanely-timed client for one-shot HTTP GETs (album art).
    private val imageHttp = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null

    /**
     * Bumped on every (re)connect. Each socket's listener carries the epoch it
     * was made for and ignores everything once a newer one exists. There used
     * to be ONE listener for every socket and connect() never closed the old
     * one, so a late failure from a dead socket could mark a live connection
     * ERROR and stack a second socket on top of it. Upstream 3fb4bb4.
     */
    @Volatile private var epoch = 0
    private val connectLock = Any()
    private var reconnectJob: Job? = null
    /** Consecutive failed connects, for backoff; reset on auth_ok. */
    @Volatile private var reconnectAttempts = 0

    /** Outstanding request/response commands (e.g. browse_media), keyed by id. */
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()

    /** True only between auth_ok and the socket closing -- see send(). */
    @Volatile private var authed = false

    private class Queued(val at: Long, val call: ServiceCall)
    /** Service calls raised while not connected; flushed on auth_ok. */
    private val outbox = ArrayDeque<Queued>()

    private val _connection = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    // Entities the current layout references. When set, we use HA's
    // subscribe_entities (server-side filtered, compressed deltas) instead of
    // pulling and tracking the whole instance. Empty = legacy whole-instance mode.
    @Volatile private var subscribedEntities: Set<String> = emptySet()
    /**
     * While non-null, the live subscription is narrowed to these instead of
     * [subscribedEntities] -- see [setDarkEntities].
     */
    @Volatile private var darkEntities: Set<String>? = null
    /** The set the live subscription was actually made with. */
    @Volatile private var subscribedWith: Set<String>? = null
    @Volatile private var subId: Int? = null
    /** Request id of the legacy subscribe_events, when that path is used. */
    @Volatile private var legacySubId: Int? = null
    /** True from subscribing until its first (seed) event. */
    @Volatile private var awaitingSeed = false

    private val _entities = MutableStateFlow<EntityMap>(emptyMap())
    /** Live map of every entity's current state. Cards observe this. */
    val entities: StateFlow<EntityMap> = _entities.asStateFlow()

    // Working store updated on every event; published to _entities at most once
    // per PUBLISH_INTERVAL_MS so a chatty sensor (e.g. mmWave radar at several
    // Hz) can't force the whole UI to repaint faster than the SoC can handle.
    //
    // Scheduled by the event itself rather than by a loop polling a dirty flag
    // every 120 ms for the app's whole life: nothing runs at all while HA is
    // quiet. Upstream 64b6830.
    private val entityStore = ConcurrentHashMap<String, EntityState>()
    private val publishScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        scope.launch { watchConnection() }
    }

    // ---- public API ---------------------------------------------------------

    fun connect() {
        if (!baseUrl.startsWith("http")) {
            Log.w(TAG, "connect() skipped: no HA URL configured")
            _connection.value = ConnectionState.DISCONNECTED
            return
        }
        synchronized(connectLock) {
            val conn = ++epoch
            reconnectJob?.cancel()
            // Retire any previous socket first. Its listener belongs to an older
            // epoch and ignores what it hears, so this cannot loop.
            socket?.cancel()
            authed = false
            failPending()
            _connection.value = ConnectionState.CONNECTING
            val wsUrl = toWebSocketUrl(baseUrl)
            Log.i(TAG, "Connecting to $wsUrl")
            val req = Request.Builder().url(wsUrl).build()
            // With no network, onFailure can fire before newWebSocket returns, so
            // callbacks are matched by epoch, not by comparing with `socket`.
            socket = http.newWebSocket(req, listener(conn))
        }
    }

    /**
     * Limit the live subscription to these entities (from the loaded layout).
     * Safe to call any time; re-subscribes in place if already connected.
     */
    fun setSubscribedEntities(ids: Collection<String>) {
        val next = ids.toSet()
        if (next == subscribedEntities) return
        subscribedEntities = next
        entityStore.keys.retainAll(next + darkEntities.orEmpty())
        resubscribeIfChanged()
    }

    /**
     * Narrow the live subscription while the screen is dark (null: back to the
     * layout's full set).
     *
     * With the screen off nothing is drawn, but the layout's subscription still
     * carries every change to every card's entities, and each packet wakes the
     * Wi-Fi radio and the CPU. MainActivity narrows it to what the activity
     * itself reads with the screen off (hotkeys, overlays, page and day
     * entities) a little after the screen goes dark, and widens it again on
     * wake. The seed that re-subscribing brings refreshes everything that was
     * missed meanwhile. Upstream 64b6830.
     */
    fun setDarkEntities(ids: Set<String>?) {
        if (ids == darkEntities) return
        darkEntities = ids
        resubscribeIfChanged()
    }

    private fun effectiveEntities(): Set<String> = darkEntities ?: subscribedEntities

    private fun resubscribeIfChanged() {
        if (_connection.value != ConnectionState.CONNECTED) return
        if (effectiveEntities() == subscribedWith) return
        unsubscribeCurrent()
        subscribe()
    }

    private fun unsubscribeCurrent() {
        listOfNotNull(subId, legacySubId).forEach { old ->
            send(buildJsonObject {
                put("id", idCounter.getAndIncrement())
                put("type", "unsubscribe_events")
                put("subscription", old)
            })
        }
        subId = null
        legacySubId = null
    }

    fun disconnect() {
        synchronized(connectLock) {
            epoch++
            reconnectJob?.cancel()
            authed = false
            _connection.value = ConnectionState.DISCONNECTED
            socket?.close(1000, "client closing")
            socket = null
            failPending()
        }
    }

    /** Stop everything for good; for a client being replaced by a new one. */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    /**
     * The network went away: on this Wi-Fi-only remote the socket is dead, but
     * nothing would notice until the next ping failed -- up to 30 s of taps into
     * a live-looking screen. Fail it now; the backoff and [onNetworkAvailable]
     * bring it back. Upstream 326397f.
     */
    fun onNetworkLost() {
        when (_connection.value) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING, ConnectionState.AUTHENTICATING -> {
                Log.w(TAG, "Network lost, dropping the socket")
                socket?.cancel()
            }
            else -> {}
        }
    }

    /** The network came (back) up: skip whatever is left of the backoff. */
    fun onNetworkAvailable() {
        when (_connection.value) {
            ConnectionState.ERROR, ConnectionState.AUTH_FAILED -> {
                reconnectAttempts = 0
                connect()
            }
            else -> {}
        }
    }

    /**
     * Answer every waiting request now, as a failure, rather than leave each
     * caller to sit out its own 8 s timeout on a socket that is gone.
     */
    private fun failPending() {
        if (pending.isEmpty()) return
        pending.keys.toList().forEach { id -> pending.remove(id)?.complete(SOCKET_LOST) }
    }

    private val SOCKET_LOST = buildJsonObject {
        put("success", false)
        put("error", buildJsonObject { put("code", "socket_lost") })
    }

    /** Fire a HA service call, e.g. light.toggle on light.kitchen. */
    fun callService(call: ServiceCall) {
        if (!authed) {
            synchronized(outbox) {
                outbox.addLast(Queued(SystemClock.elapsedRealtime(), call))
                // Dropping the oldest keeps the most recent intent.
                while (outbox.size > MAX_QUEUED) outbox.removeFirst()
            }
            return
        }
        val target = buildJsonObject {
            call.entityId?.let { put("entity_id", it) }
        }
        val msg = buildJsonObject {
            put("id", idCounter.getAndIncrement())
            put("type", "call_service")
            put("domain", call.domain)
            put("service", call.service)
            if (call.data.isNotEmpty()) {
                put("service_data", JsonObject(call.data))
            }
            put("target", target)
        }
        send(msg)
    }

    /** Convenience helper mirroring the common toggle pattern. */
    fun toggle(entityId: String) {
        val domain = entityId.substringBefore('.')
        callService(ServiceCall(domain = domain, service = "toggle", entityId = entityId))
    }

    /**
     * Fetch an image (e.g. a media_player `entity_picture`) as an ImageBitmap.
     * `path` may be absolute or an HA-relative path like /api/media_player_proxy/…;
     * the bearer token is attached so proxied/authenticated art loads too.
     */
    /**
     * Fetch a text resource over HTTP (e.g. the dashboard JSON served at
     * /local/astrion/dashboard.json). Async, fire-and-forget; `onResult` runs on
     * an OkHttp background thread with the body, or null on any failure.
     */
    fun fetchText(path: String, onResult: (String?) -> Unit) {
        // A blank baseUrl (no credentials configured yet) would make OkHttp throw
        // on a scheme-less URL — fail soft instead.
        if (!path.startsWith("http") && !baseUrl.startsWith("http")) {
            onResult(null); return
        }
        val url = if (path.startsWith("http")) path else baseUrl.trimEnd('/') + path
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        http.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                Log.w(TAG, "fetchText failed for $path: ${e.message}")
                onResult(null)
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                response.use { onResult(if (it.isSuccessful) it.body?.string() else null) }
            }
        })
    }

    /**
     * POST a JSON body, fire-and-forget. Used to publish a state back to Home
     * Assistant (`/api/states/<entity>`), which the WebSocket API cannot do --
     * it calls services, and setting a state is not a service.
     */
    fun postJson(path: String, json: String) {
        if (!baseUrl.startsWith("http")) return
        val url = baseUrl.trimEnd('/') + path
        val body = json.toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        http.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                Log.w(TAG, "postJson failed for $path: ${e.message}")
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) Log.w(TAG, "postJson $path -> HTTP ${it.code}")
                }
            }
        })
    }

    /**
     * @param maxPx if > 0, decode downscaled so the longest edge is about this
     *   many pixels. A grid of 40 logos decoded at full size is ~10 MB of
     *   bitmaps, against a ~6 MB heap on the HA100 -- the tiles are ~120dp, so
     *   full-resolution decoding buys nothing and costs the app.
     *
     * NOTE the Authorization header goes to whatever host `path` names. That is
     * fine for HA's own URLs and a token leak for anything else, which is why
     * card artwork is mirrored under /local rather than hot-linked.
     */
    suspend fun fetchBitmap(path: String, maxPx: Int = 0): ImageBitmap? = withContext(Dispatchers.IO) {
        try {
            val url = if (path.startsWith("http")) path else baseUrl.trimEnd('/') + path
            val req = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
            imageHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val bytes = resp.body?.bytes() ?: return@withContext null
                val opts = BitmapFactory.Options()
                if (maxPx > 0) {
                    opts.inJustDecodeBounds = true
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    var sample = 1
                    var longest = maxOf(opts.outWidth, opts.outHeight)
                    while (longest / 2 >= maxPx) { sample *= 2; longest /= 2 }
                    opts.inSampleSize = sample
                    opts.inJustDecodeBounds = false
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchBitmap failed for $path", e)
            null
        }
    }

    /**
     * Browse a media_player's library via the standard `media_player/browse_media`
     * command. Returns the `result` object (title + children), or null on timeout.
     * Pass a null contentId/type to browse the root.
     */
    suspend fun browseMedia(
        entityId: String,
        contentId: String? = null,
        contentType: String? = null,
    ): JsonObject? {
        if (!awaitConnected()) return null
        val id = idCounter.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        val msg = buildJsonObject {
            put("id", id)
            put("type", "media_player/browse_media")
            put("entity_id", entityId)
            contentId?.let { put("media_content_id", it) }
            contentType?.let { put("media_content_type", it) }
        }
        send(msg)
        val reply = withTimeoutOrNull(8_000) { deferred.await() }
        pending.remove(id)
        return reply?.get("result") as? JsonObject
    }

    /**
     * Fetch a weather forecast via `weather.get_forecasts` (modern HA no longer
     * exposes `forecast` as an attribute). Returns the forecast array
     * (each item: datetime, condition, temperature, templow), or null.
     */
    suspend fun getForecast(entityId: String, forecastType: String = "daily"): JsonArray? {
        if (!awaitConnected()) return null
        val id = idCounter.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        val msg = buildJsonObject {
            put("id", id)
            put("type", "call_service")
            put("domain", "weather")
            put("service", "get_forecasts")
            put("service_data", buildJsonObject { put("type", forecastType) })
            put("target", buildJsonObject { put("entity_id", entityId) })
            put("return_response", true)
        }
        send(msg)
        val reply = withTimeoutOrNull(8_000) { deferred.await() }
        pending.remove(id)
        val response = reply?.get("result")?.jsonObject?.get("response")?.jsonObject ?: return null
        return response[entityId]?.jsonObject?.get("forecast") as? JsonArray
    }

    /** Play a specific media item on a player. */
    fun playMedia(entityId: String, contentId: String, contentType: String) {
        callService(
            ServiceCall.of(
                "media_player", "play_media", entityId,
                "media_content_id" to contentId,
                "media_content_type" to contentType,
            )
        )
    }

    // ---- internals ----------------------------------------------------------

    /**
     * Wait (bounded) until the socket is authenticated. Anything sent before
     * auth_ok poisons the handshake (see send()), so a request made while
     * (re)connecting -- a card loading at startup -- waits rather than going out
     * early. It used to be queued with its id, which worked until the queue
     * stopped holding anything but service calls.
     */
    private suspend fun awaitConnected(): Boolean =
        _connection.value == ConnectionState.CONNECTED ||
            withTimeoutOrNull(CONNECT_WAIT_MS) {
                connection.first { it == ConnectionState.CONNECTED }
            } != null

    /** Callbacks for connection [conn]; anything from an older one is ignored. */
    private fun listener(conn: Int) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (conn != epoch) return
            Log.i(TAG, "Socket open, waiting for auth_required")
            authed = false
            _connection.value = ConnectionState.AUTHENTICATING
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (conn != epoch) return
            try {
                // One message, or several in an array once coalesce_messages is on.
                when (val el = json.parseToJsonElement(text)) {
                    is JsonArray -> el.forEach { m ->
                        // One bad message must not take the rest of its frame with it.
                        try {
                            (m as? JsonObject)?.let { handleMessage(webSocket, it) }
                        } catch (e: Exception) {
                            Log.e(TAG, "onMessage handler error", e)
                        }
                    }
                    is JsonObject -> handleMessage(webSocket, el)
                    else -> {}
                }
            } catch (e: Exception) {
                Log.e(TAG, "onMessage parse error", e)
            }
        }

        private fun handleMessage(webSocket: WebSocket, obj: JsonObject) {
            when (obj["type"]?.jsonPrimitive?.content) {
                "auth_required" -> sendAuth(webSocket)
                "auth_ok" -> onAuthOk()
                "auth_invalid" -> _connection.value = ConnectionState.AUTH_FAILED
                "result" -> {
                    // Route replies to an awaiting command if one matches this
                    // id; otherwise treat it as the get_states seed.
                    val id = obj["id"]?.jsonPrimitive?.intOrNull
                    val waiter = id?.let { pending.remove(it) }
                    if (waiter != null) waiter.complete(obj) else onResult(obj)
                }
                "event" -> onEvent(obj)
                "pong" -> { /* heartbeat ok */ }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (conn != epoch) return
            Log.e(TAG, "Socket failure", t)
            authed = false
            failPending()
            // Keep AUTH_FAILED if that is why it hung up; it has its own slow retry.
            if (_connection.value != ConnectionState.AUTH_FAILED) _connection.value = ConnectionState.ERROR
            scheduleReconnect()
        }

        /**
         * HA is closing the socket (a restart). OkHttp only reports onClosed once
         * our side has closed too, so without this the connection sat half-closed,
         * looking CONNECTED, until a ping went unanswered. Upstream 3fb4bb4.
         */
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (conn != epoch) return
            Log.w(TAG, "Socket closed $code $reason")
            authed = false
            failPending()
            when (_connection.value) {
                ConnectionState.DISCONNECTED -> {}
                // HA refused the token and hung up: keep saying so, retry slowly.
                ConnectionState.AUTH_FAILED -> scheduleReconnect()
                // This used to leave the state as it was (usually CONNECTED), and
                // scheduleReconnect only acts on ERROR -- so after an HA restart
                // the remote looked connected and never reconnected at all.
                else -> {
                    _connection.value = ConnectionState.ERROR
                    scheduleReconnect()
                }
            }
        }
    }

    private fun sendAuth(webSocket: WebSocket) {
        val msg = buildJsonObject {
            put("type", "auth")
            put("access_token", token)
        }
        // NOTE: auth message must NOT include an id (HA rejects it otherwise).
        webSocket.send(msg.toString())
    }

    private fun onAuthOk() {
        Log.i(TAG, "Authenticated")
        authed = true
        reconnectAttempts = 0
        _connection.value = ConnectionState.CONNECTED
        // Lets HA put several messages in one frame (a JSON array) when they are
        // ready together: fewer radio wake-ups and fewer reads. An HA too old to
        // know the command answers with an error and carries on. Upstream 326397f.
        send(buildJsonObject {
            put("id", idCounter.getAndIncrement())
            put("type", "supported_features")
            put("features", buildJsonObject { put("coalesce_messages", 1) })
        })
        subscribe()
        // After subscribe(), so the queued calls follow the subscription rather
        // than racing it for the connection's first result ids.
        flushOutbox()
    }

    /** Coalesce entity updates: publish the store at most every PUBLISH_INTERVAL_MS. */
    private fun schedulePublish() {
        if (publishScheduled.getAndSet(true)) return
        scope.launch {
            kotlinx.coroutines.delay(PUBLISH_INTERVAL_MS)
            publishScheduled.set(false)
            _entities.value = HashMap(entityStore)
        }
    }

    /**
     * Preferred path: subscribe_entities with an entity_ids filter — HA sends one
     * compact "add" payload for just those entities, then deltas. Falls back to
     * the whole-instance get_states + subscribe_events only if the layout hasn't
     * been parsed yet (so the app still works before the first config load).
     */
    private fun subscribe() {
        val ids = effectiveEntities()
        subscribedWith = ids
        awaitingSeed = true
        if (ids.isEmpty()) {
            requestStates()
            subscribeStateChanges()
            return
        }
        val id = idCounter.getAndIncrement()
        subId = id
        send(buildJsonObject {
            put("id", id)
            put("type", "subscribe_entities")
            put("entity_ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
        })
        Log.i(TAG, "subscribed to ${ids.size} entities (filtered)")
    }

    private fun requestStates() {
        val msg = buildJsonObject {
            put("id", idCounter.getAndIncrement())
            put("type", "get_states")
        }
        send(msg)
    }

    private fun subscribeStateChanges() {
        val id = idCounter.getAndIncrement()
        legacySubId = id
        val msg = buildJsonObject {
            put("id", id)
            put("type", "subscribe_events")
            put("event_type", "state_changed")
        }
        send(msg)
    }

    /** Result of get_states arrives as an array in the `result` field. */
    private fun onResult(obj: JsonObject) {
        val result = obj["result"] as? JsonArray ?: return
        for (el in result) {
            val e = el.jsonObject
            val entityId = e["entity_id"]?.jsonPrimitive?.content ?: continue
            entityStore[entityId] = EntityState(
                entityId = entityId,
                state = e["state"]?.jsonPrimitive?.content ?: "unknown",
                attributes = e["attributes"] as? JsonObject ?: JsonObject(emptyMap()),
                lastChanged = e["last_changed"]?.jsonPrimitive?.content,
                lastUpdated = e["last_updated"]?.jsonPrimitive?.content,
            )
        }
        awaitingSeed = false
        // Seed is important — publish immediately so the first frame has data.
        _entities.value = HashMap(entityStore)
    }

    /**
     * Handles BOTH subscription formats:
     *  - subscribe_entities (compressed): event = { a: {...}, c: {...}, r: [...] }
     *    where a=added (the initial seed + new entities), c=changed, r=removed.
     *    Per entity: s=state, a=attributes, lc=last_changed, lu=last_updated; a
     *    change is { "+": {partial}, "-": {a: [attrs to drop]} } and MERGES onto
     *    what we already hold — HA only sends the delta.
     *  - subscribe_events state_changed (legacy whole-instance): data.new_state.
     */
    private fun onEvent(obj: JsonObject) {
        // Only the live subscription's events. One retired by a re-subscribe
        // (the screen-off narrowing does this) can still deliver a late frame,
        // and its stale "a" seed would overwrite fresher state.
        val id = obj["id"]?.jsonPrimitive?.intOrNull
        if (id != null && id != subId && id != legacySubId) return
        val event = obj["event"]?.jsonObject ?: return

        // ---- compressed (filtered) format ----
        val added = event["a"] as? JsonObject
        val changed = event["c"] as? JsonObject
        val removed = event["r"] as? JsonArray
        if (added != null || changed != null || removed != null) {
            added?.forEach { (entityId, el) ->
                val o = el as? JsonObject ?: return@forEach
                entityStore[entityId] = EntityState(
                    entityId = entityId,
                    state = o["s"]?.jsonPrimitive?.contentOrNull ?: "unknown",
                    attributes = o["a"] as? JsonObject ?: JsonObject(emptyMap()),
                    lastChanged = o["lc"]?.jsonPrimitive?.contentOrNull,
                    lastUpdated = o["lu"]?.jsonPrimitive?.contentOrNull,
                )
            }
            var meaningful = added != null || removed != null
            changed?.forEach { (entityId, el) ->
                val o = el as? JsonObject ?: return@forEach
                val prev = entityStore[entityId]
                val plus = o["+"] as? JsonObject
                val minus = o["-"] as? JsonObject
                val newState = plus?.get("s")?.jsonPrimitive?.contentOrNull ?: prev?.state ?: "unknown"
                if (!isPlayheadNoise(plus, minus, newState)) meaningful = true
                // Merge attributes: start from what we have, apply +, drop -.
                val attrs = LinkedHashMap<String, JsonElement>(prev?.attributes ?: emptyMap())
                (plus?.get("a") as? JsonObject)?.forEach { (k, v) -> attrs[k] = v }
                (minus?.get("a") as? JsonArray)?.forEach { rem ->
                    (rem as? JsonPrimitive)?.contentOrNull?.let { attrs.remove(it) }
                }
                entityStore[entityId] = EntityState(
                    entityId = entityId,
                    state = newState,
                    attributes = JsonObject(attrs),
                    lastChanged = plus?.get("lc")?.jsonPrimitive?.contentOrNull ?: prev?.lastChanged,
                    lastUpdated = plus?.get("lu")?.jsonPrimitive?.contentOrNull ?: prev?.lastUpdated,
                )
            }
            removed?.forEach { el ->
                (el as? JsonPrimitive)?.contentOrNull?.let { entityStore.remove(it) }
            }
            // The first "a" batch IS the seed, so publish it straight away.
            if (added != null && (awaitingSeed || _entities.value.isEmpty())) {
                awaitingSeed = false
                _entities.value = HashMap(entityStore)
            } else if (meaningful) {
                schedulePublish()
            }
            return
        }

        // ---- legacy state_changed ----
        val data = event["data"]?.jsonObject ?: return
        val newState = data["new_state"] as? JsonObject ?: return
        val entityId = newState["entity_id"]?.jsonPrimitive?.content ?: return
        entityStore[entityId] = EntityState(
            entityId = entityId,
            state = newState["state"]?.jsonPrimitive?.content ?: "unknown",
            attributes = newState["attributes"] as? JsonObject ?: JsonObject(emptyMap()),
            lastChanged = newState["last_changed"]?.jsonPrimitive?.content,
            lastUpdated = newState["last_updated"]?.jsonPrimitive?.content,
        )
        schedulePublish()
    }

    /**
     * Queue anything raised before the handshake finishes, rather than sending it.
     *
     * Home Assistant's websocket accepts EXACTLY one kind of first message: the
     * auth frame. Anything else and it answers "Auth message incorrectly
     * formatted: extra keys not allowed @ data['domain']" and closes the socket --
     * it does not skip the stray frame and carry on. So a service call raised in
     * the window between onOpen and auth_ok does not merely arrive early, it
     * POISONS the handshake, and the app lands in AUTH_FAILED with a perfectly
     * valid token. That is exactly what happened after an HA restart: the
     * reconnect raced a card's startup write, and the remote sat on "Auth failed
     * -- check token" while curl with the same token returned 200.
     *
     * The queue is bounded because a socket that never authenticates would
     * otherwise accumulate every press forever, and then replay a minute of stale
     * commands at the thermostat the moment it came back. Dropping the oldest
     * keeps the most recent intent, which is the one the user still wants.
     */
    private fun send(msg: JsonObject) {
        if (!authed) {
            // Only service calls are queued (in callService, with their age).
            // Subscriptions are re-made on auth_ok anyway, and requests wait in
            // awaitConnected.
            Log.w(TAG, "Not connected; dropped ${msg["type"]}")
            return
        }
        socket?.send(msg.toString())
    }

    private fun flushOutbox() {
        val now = SystemClock.elapsedRealtime()
        val queued = synchronized(outbox) { outbox.toList().also { outbox.clear() } }
        queued.forEach { q ->
            if (stillWanted(q.call, now - q.at)) callService(q.call)
            else Log.i(TAG, "Dropped stale ${q.call.domain}.${q.call.service} from ${(now - q.at) / 1000} s ago")
        }
    }

    /**
     * AUTH_FAILED retries too, just slowly.
     *
     * It used to be terminal, on the reasoning that a rejected token will be
     * rejected again. But "auth failed" is also what the app reports when the
     * handshake is disturbed for reasons that have nothing to do with the token,
     * and a remote that gives up permanently has to be noticed and relaunched by
     * hand -- on a wall-mounted device, that is the worst possible failure mode.
     * A minute between attempts is slow enough not to hammer a server that really
     * is refusing us, and the banner stays up throughout either way.
     */
    /**
     * Try again NOW rather than waiting out the backoff.
     *
     * The screen coming on is the one moment we know a human is looking, and the
     * 3s retry delay is precisely the "connection error" flash they see. Doze
     * kills the socket while the screen is off (the app is whitelisted now, but
     * a dropped Wi-Fi association does the same), so on wake the state is
     * usually already ERROR and this reconnects immediately.
     *
     * Guarded against stacking a second socket on top of an in-flight attempt.
     */
    fun reconnectNow() {
        when (_connection.value) {
            ConnectionState.CONNECTED,
            ConnectionState.CONNECTING,
            ConnectionState.AUTHENTICATING -> return
            else -> {
                reconnectAttempts = 0
                connect()
            }
        }
    }

    /** Retry with backoff: 3 s, 6 s, 12 s ... up to a minute while HA is unreachable. */
    private fun scheduleReconnect() {
        synchronized(connectLock) {
            val authFailed = _connection.value == ConnectionState.AUTH_FAILED
            val wait = if (authFailed) AUTH_FAILED_RETRY_MS else backoffMs(reconnectAttempts++)
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                kotlinx.coroutines.delay(wait)
                when (_connection.value) {
                    ConnectionState.ERROR, ConnectionState.AUTH_FAILED -> connect()
                    else -> {}
                }
            }
        }
    }

    /**
     * Last line of defence after an HA outage: whatever path left the socket
     * half-open or lost the retry, reconnect rather than show a frozen screen
     * until someone reboots the remote. Measured on elapsedRealtime so time
     * spent in deep sleep still counts. The tick itself is not a wake-up: a
     * coroutine delay does not wake a suspended CPU. Upstream 3fb4bb4.
     */
    private suspend fun watchConnection() {
        var key: List<Any?>? = null
        var since = 0L
        while (true) {
            kotlinx.coroutines.delay(WATCHDOG_TICK_MS)
            val now = SystemClock.elapsedRealtime()
            val state = _connection.value
            val seedWait = awaitingSeed && state == ConnectionState.CONNECTED
            val current = listOf(state, epoch, subId, legacySubId, seedWait)
            if (current != key) {
                key = current
                since = now
                continue
            }
            if (isStuck(state, seedWait, now - since)) {
                Log.w(TAG, "Watchdog: $state for ${(now - since) / 1000} s (awaiting seed: $seedWait), reconnecting")
                key = null
                connect()
            }
        }
    }

    private fun toWebSocketUrl(base: String): String {
        val trimmed = base.trimEnd('/')
        val ws = when {
            trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
            trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
            else -> "ws://$trimmed"
        }
        return "$ws/api/websocket"
    }
}
