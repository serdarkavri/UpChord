package com.serdarkavri.upchord.playback.room

import android.os.Build
import android.util.Log
import com.serdarkavri.upchord.data.DebugLog
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.playback.audio.RustDsp
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Serverless, end-to-end encrypted Listen Room manager (2-5 participants).
 *
 * - Cryptography & Nostr NIP-01 BIP-340 Schnorr signing run in Rust (`libupchord_dsp.so`, `room.rs`).
 * - Transport uses Ktor OkHttp WebSockets over public Nostr ephemeral relays (kind 24242).
 * - Only the room Host can publish authoritative playback state; Listeners enforce Host pubkey
 *   ownership and automatically synchronize their local player with drift compensation.
 */
object ListenRoomManager {
    private const val TAG = "ListenRoom"
    private const val MEMBER_TTL_MS = 35_000L
    private const val HOST_HEARTBEAT_MS = 5_000L
    private const val LISTENER_PING_MS = 14_000L

    private val DEFAULT_RELAYS = listOf(
        "wss://relay.damus.io",
        "wss://nos.lol",
        "wss://relay.primal.net",
        "wss://relay.snort.social",
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private val rng = SecureRandom()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient by lazy {
        HttpClient(OkHttp) {
            install(WebSockets)
            engine {
                config {
                    connectTimeout(8, TimeUnit.SECONDS)
                    readTimeout(0, TimeUnit.SECONDS)
                    pingInterval(20, TimeUnit.SECONDS)
                    retryOnConnectionFailure(true)
                }
            }
        }
    }

    private val _uiState = MutableStateFlow(
        ListenRoomUiState(
            localDisplayName = defaultDeviceName(),
            rustCryptoActive = RustDsp.available,
        ),
    )
    val uiState: StateFlow<ListenRoomUiState> = _uiState.asStateFlow()

    private val _syncCommands = MutableSharedFlow<RoomSyncCommand>(extraBufferCapacity = 8)
    val syncCommands: SharedFlow<RoomSyncCommand> = _syncCommands.asSharedFlow()

    private val _sheetVisible = MutableStateFlow(false)
    val sheetVisible: StateFlow<Boolean> = _sheetVisible.asStateFlow()

    fun openSheet() {
        _sheetVisible.value = true
    }

    fun closeSheet() {
        _sheetVisible.value = false
    }

    private var connectionJob: Job? = null
    private var heartbeatJob: Job? = null
    @Volatile
    private var activeSession: DefaultClientWebSocketSession? = null

    private var sessionPrivKeyHex: String = ""
    private var sessionPubKeyHex: String = ""
    private var roomTagHex: String = ""
    private var hostPubKeyHex: String? = null
    private var stateSeq: Long = 0L
    private var lastAppliedHostSeq: Long = -1L
    private var lastHostBroadcastPosMs: Long = -1L
    private var lastHostBroadcastVideoId: String = ""
    private var lastHostBroadcastPlaying: Boolean = false
    private var lastHostBroadcastAtMs: Long = 0L

    private val hostMembers = ConcurrentHashMap<String, RoomMember>()

    @Volatile
    private var latestHostTrack: RoomTrackState? = null

    fun createRoom(displayName: String = defaultDeviceName()): Boolean {
        if (!RustDsp.available) {
            _uiState.update { it.copy(errorKey = "rust_unavailable", connectionState = RoomConnectionState.ERROR) }
            return false
        }
        leaveRoom(sendNotice = false)

        val cleanName = displayName.trim().ifBlank { defaultDeviceName() }.take(24)
        val code = RoomCodeCodec.generate()
        if (!initSessionKeys(code)) {
            _uiState.update { it.copy(errorKey = "crypto_error", connectionState = RoomConnectionState.ERROR) }
            return false
        }

        hostPubKeyHex = sessionPubKeyHex
        stateSeq = 0L
        hostMembers.clear()
        val now = System.currentTimeMillis()
        hostMembers[sessionPubKeyHex] = RoomMember(
            pubkey = sessionPubKeyHex,
            name = cleanName,
            isHost = true,
            lastSeenMs = now,
        )

        _uiState.value = ListenRoomUiState(
            role = RoomRole.HOST,
            connectionState = RoomConnectionState.CONNECTING,
            roomCode = code,
            members = sortedMembers(),
            localDisplayName = cleanName,
            rustCryptoActive = true,
        )
        DebugLog.d(TAG, "Creating room $code (max=$MAX_ROOM_MEMBERS)")
        startRelayLoop(code)
        startHostHeartbeat()
        return true
    }

    fun joinRoom(rawCode: String, displayName: String = defaultDeviceName()): Boolean {
        if (!RustDsp.available) {
            _uiState.update { it.copy(errorKey = "rust_unavailable", connectionState = RoomConnectionState.ERROR) }
            return false
        }
        if (!RoomCodeCodec.isValid(rawCode)) {
            _uiState.update { it.copy(errorKey = "invalid_code", connectionState = RoomConnectionState.ERROR) }
            return false
        }
        leaveRoom(sendNotice = false)

        val cleanName = displayName.trim().ifBlank { defaultDeviceName() }.take(24)
        val formattedCode = RoomCodeCodec.formatDisplay(rawCode)
        if (!initSessionKeys(formattedCode)) {
            _uiState.update { it.copy(errorKey = "crypto_error", connectionState = RoomConnectionState.ERROR) }
            return false
        }

        hostPubKeyHex = null
        lastAppliedHostSeq = -1L
        hostMembers.clear()

        _uiState.value = ListenRoomUiState(
            role = RoomRole.LISTENER,
            connectionState = RoomConnectionState.CONNECTING,
            roomCode = formattedCode,
            members = listOf(
                RoomMember(
                    pubkey = sessionPubKeyHex,
                    name = cleanName,
                    isHost = false,
                    lastSeenMs = System.currentTimeMillis(),
                ),
            ),
            localDisplayName = cleanName,
            rustCryptoActive = true,
        )
        DebugLog.d(TAG, "Joining room $formattedCode")
        startRelayLoop(formattedCode)
        startListenerPing()
        return true
    }

    fun leaveRoom(sendNotice: Boolean = true) {
        val current = _uiState.value
        val sessionToClose = activeSession
        val code = current.roomCode
        val role = current.role

        if (sendNotice && sessionToClose != null && code.isNotBlank() && role != RoomRole.NONE) {
            val type = if (role == RoomRole.HOST) "close" else "leave"
            scope.launch {
                runCatching {
                    sendSignedMessage(sessionToClose, code, RoomWireMessage(type = type))
                    sessionToClose.close(CloseReason(CloseReason.Codes.NORMAL, "left room"))
                }
            }
        }

        connectionJob?.cancel()
        connectionJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        activeSession = null
        hostMembers.clear()
        hostPubKeyHex = null
        latestHostTrack = null
        lastAppliedHostSeq = -1L
        lastHostBroadcastVideoId = ""
        lastHostBroadcastPosMs = -1L

        _uiState.value = ListenRoomUiState(
            localDisplayName = current.localDisplayName.ifBlank { defaultDeviceName() },
            rustCryptoActive = RustDsp.available,
        )
    }

    fun clearError() {
        _uiState.update { it.copy(errorKey = null) }
    }

    /**
     * Called by the Host's player observer whenever playback state updates.
     * Throttles routine ticks and broadcasts immediately on track/play-state/seek changes.
     */
    fun onHostPlaybackSnapshot(
        song: Song?,
        positionMs: Long,
        isPlaying: Boolean,
        forceBroadcast: Boolean = false,
    ) {
        val state = _uiState.value
        if (state.role != RoomRole.HOST || song == null) return
        // Only shareable/resolvable tracks can be synced across devices
        val isLocalOnly = song.localUri != null && (
            song.videoId.startsWith("content://") ||
                song.videoId.startsWith("file://") ||
                song.videoId.startsWith("local:")
            )
        if (song.videoId.isBlank() || isLocalOnly) return

        val now = System.currentTimeMillis()
        val elapsedSinceLast = now - lastHostBroadcastAtMs
        val expectedPos = if (lastHostBroadcastPlaying) {
            lastHostBroadcastPosMs + elapsedSinceLast
        } else {
            lastHostBroadcastPosMs
        }
        val seekDetected = lastHostBroadcastVideoId == song.videoId && abs(positionMs - expectedPos) > 1_200L
        val trackChanged = song.videoId != lastHostBroadcastVideoId
        val playChanged = isPlaying != lastHostBroadcastPlaying

        val trackState = RoomTrackState(
            videoId = song.videoId,
            title = song.title,
            artist = song.artist,
            artworkUrl = song.thumbnailUrl.orEmpty(),
            positionMs = positionMs.coerceAtLeast(0L),
            isPlaying = isPlaying,
            hostSentMs = now,
            seq = if (trackChanged || playChanged || seekDetected || forceBroadcast) ++stateSeq else stateSeq,
        )
        latestHostTrack = trackState
        _uiState.update { it.copy(currentTrack = trackState) }

        if (trackChanged || playChanged || seekDetected || forceBroadcast) {
            lastHostBroadcastVideoId = song.videoId
            lastHostBroadcastPosMs = positionMs.coerceAtLeast(0L)
            lastHostBroadcastPlaying = isPlaying
            lastHostBroadcastAtMs = now
            broadcastHostState(trackState)
        }
    }

    private fun broadcastHostState(track: RoomTrackState) {
        val session = activeSession ?: return
        val code = _uiState.value.roomCode
        if (code.isBlank()) return
        val wireMembers = sortedMembers().map { WireMember(it.pubkey, it.name, it.isHost) }
        val msg = RoomWireMessage(
            type = "state",
            videoId = track.videoId,
            title = track.title,
            artist = track.artist,
            artworkUrl = track.artworkUrl,
            positionMs = track.positionMs,
            isPlaying = track.isPlaying,
            sentAtMs = System.currentTimeMillis(),
            seq = track.seq,
            members = wireMembers,
        )
        scope.launch {
            sendSignedMessage(session, code, msg)
        }
    }

    private fun startHostHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && _uiState.value.role == RoomRole.HOST) {
                delay(HOST_HEARTBEAT_MS)
                pruneStaleMembers()
                val track = latestHostTrack
                val session = activeSession
                val code = _uiState.value.roomCode
                if (session != null && code.isNotBlank()) {
                    if (track != null) {
                        val now = System.currentTimeMillis()
                        val estimatedPos = if (track.isPlaying) {
                            track.positionMs + (now - track.hostSentMs).coerceAtLeast(0L)
                        } else {
                            track.positionMs
                        }
                        val fresh = track.copy(
                            positionMs = estimatedPos,
                            hostSentMs = now,
                            seq = ++stateSeq,
                        )
                        latestHostTrack = fresh
                        broadcastHostState(fresh)
                    } else {
                        val wireMembers = sortedMembers().map { WireMember(it.pubkey, it.name, it.isHost) }
                        sendSignedMessage(session, code, RoomWireMessage(type = "roster", members = wireMembers))
                    }
                }
            }
        }
    }

    private fun startListenerPing() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && _uiState.value.role == RoomRole.LISTENER) {
                delay(LISTENER_PING_MS)
                val session = activeSession ?: continue
                val code = _uiState.value.roomCode
                if (code.isNotBlank()) {
                    sendSignedMessage(
                        session,
                        code,
                        RoomWireMessage(type = "ping", name = _uiState.value.localDisplayName),
                    )
                }
            }
        }
    }

    private fun startRelayLoop(roomCode: String) {
        connectionJob?.cancel()
        connectionJob = scope.launch {
            var relayIdx = 0
            var backoffMs = 1_000L
            while (isActive && _uiState.value.role != RoomRole.NONE) {
                val relayUrl = DEFAULT_RELAYS[relayIdx % DEFAULT_RELAYS.size]
                _uiState.update {
                    it.copy(
                        connectionState = if (it.activeRelay.isBlank()) RoomConnectionState.CONNECTING else RoomConnectionState.RECONNECTING,
                        activeRelay = relayUrl,
                    )
                }
                try {
                    val session = httpClient.webSocketSession(relayUrl)
                    activeSession = session
                    backoffMs = 1_000L

                    // Subscribe to room's ephemeral channel tag (kind 24242)
                    val subId = "uc_${roomTagHex.take(8)}"
                    val sinceSec = (System.currentTimeMillis() / 1000L) - 10L
                    val reqFrame = """["REQ","$subId",{"kinds":[$ROOM_NOSTR_KIND],"#t":["$roomTagHex"],"since":$sinceSec}]"""
                    session.send(Frame.Text(reqFrame))

                    _uiState.update {
                        it.copy(
                            connectionState = RoomConnectionState.CONNECTED,
                            activeRelay = relayUrl,
                            errorKey = null,
                        )
                    }
                    DebugLog.d(TAG, "Connected to $relayUrl")

                    // Announce presence immediately
                    if (_uiState.value.role == RoomRole.LISTENER) {
                        sendSignedMessage(
                            session,
                            roomCode,
                            RoomWireMessage(type = "join", name = _uiState.value.localDisplayName),
                        )
                    } else if (_uiState.value.role == RoomRole.HOST) {
                        latestHostTrack?.let { broadcastHostState(it) }
                    }

                    for (frame in session.incoming) {
                        if (frame is Frame.Text) {
                            handleIncomingRelayFrame(roomCode, frame.readText())
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Relay $relayUrl dropped: ${t.message}")
                    DebugLog.d(TAG, "Relay $relayUrl dropped: ${t.javaClass.simpleName}")
                } finally {
                    activeSession = null
                }

                if (!isActive || _uiState.value.role == RoomRole.NONE) break
                relayIdx++
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(8_000L)
            }
        }
    }

    private fun handleIncomingRelayFrame(roomCode: String, rawText: String) {
        val array = runCatching { json.parseToJsonElement(rawText).jsonArray }.getOrNull() ?: return
        if (array.size < 3) return
        val frameType = array[0].jsonPrimitive.content
        if (frameType != "EVENT") return

        val eventObj = runCatching { array[2].jsonObject.toString() }.getOrNull() ?: return
        val opened = RustDsp.roomOpenEvent(roomCode, eventObj) ?: return
        if (opened.pubkey == sessionPubKeyHex) return

        val msg = runCatching { json.decodeFromString(RoomWireMessage.serializer(), opened.plaintext) }.getOrNull() ?: return
        val role = _uiState.value.role

        when (role) {
            RoomRole.HOST -> handleMessageAsHost(roomCode, opened.pubkey, msg)
            RoomRole.LISTENER -> handleMessageAsListener(opened.pubkey, msg)
            RoomRole.NONE -> Unit
        }
    }

    private fun handleMessageAsHost(roomCode: String, senderPubkey: String, msg: RoomWireMessage) {
        val now = System.currentTimeMillis()
        when (msg.type) {
            "join", "ping" -> {
                pruneStaleMembers()
                val alreadyMember = hostMembers.containsKey(senderPubkey)
                if (!alreadyMember && hostMembers.size >= MAX_ROOM_MEMBERS) {
                    // Enforce strict 5-member cap
                    val session = activeSession ?: return
                    scope.launch {
                        sendSignedMessage(
                            session,
                            roomCode,
                            RoomWireMessage(type = "full", targetPubkey = senderPubkey),
                        )
                    }
                    return
                }
                val memberName = msg.name.trim().ifBlank { senderPubkey.take(6) }.take(24)
                hostMembers[senderPubkey] = RoomMember(
                    pubkey = senderPubkey,
                    name = memberName,
                    isHost = false,
                    lastSeenMs = now,
                )
                _uiState.update { it.copy(members = sortedMembers()) }

                if (msg.type == "join") {
                    val track = latestHostTrack
                    if (track != null) {
                        val estimated = if (track.isPlaying) {
                            track.positionMs + (now - track.hostSentMs).coerceAtLeast(0L)
                        } else {
                            track.positionMs
                        }
                        broadcastHostState(track.copy(positionMs = estimated, hostSentMs = now, seq = ++stateSeq))
                    } else {
                        val session = activeSession ?: return
                        val wireMembers = sortedMembers().map { WireMember(it.pubkey, it.name, it.isHost) }
                        scope.launch {
                            sendSignedMessage(session, roomCode, RoomWireMessage(type = "roster", members = wireMembers))
                        }
                    }
                }
            }

            "leave" -> {
                if (hostMembers.remove(senderPubkey) != null) {
                    _uiState.update { it.copy(members = sortedMembers()) }
                    val session = activeSession ?: return
                    val wireMembers = sortedMembers().map { WireMember(it.pubkey, it.name, it.isHost) }
                    scope.launch {
                        sendSignedMessage(session, roomCode, RoomWireMessage(type = "roster", members = wireMembers))
                    }
                }
            }
        }
    }

    private fun handleMessageAsListener(senderPubkey: String, msg: RoomWireMessage) {
        val now = System.currentTimeMillis()
        when (msg.type) {
            "full" -> {
                if (msg.targetPubkey == sessionPubKeyHex) {
                    leaveRoom(sendNotice = false)
                    _uiState.update { it.copy(errorKey = "room_full", connectionState = RoomConnectionState.ERROR) }
                }
            }

            "close" -> {
                if (hostPubKeyHex == null || hostPubKeyHex == senderPubkey) {
                    leaveRoom(sendNotice = false)
                    _uiState.update { it.copy(errorKey = "host_closed", connectionState = RoomConnectionState.DISCONNECTED) }
                }
            }

            "roster" -> {
                if (hostPubKeyHex == null) hostPubKeyHex = senderPubkey
                if (hostPubKeyHex != senderPubkey) return
                applyRoster(msg.members, now)
            }

            "state" -> {
                // First authoritative state locks the room's Host pubkey; ignore non-host spoilers
                if (hostPubKeyHex == null) hostPubKeyHex = senderPubkey
                if (hostPubKeyHex != senderPubkey) return
                if (msg.seq < lastAppliedHostSeq) return
                lastAppliedHostSeq = msg.seq

                if (msg.members.isNotEmpty()) {
                    applyRoster(msg.members, now)
                }
                if (msg.videoId.isBlank()) return

                val track = RoomTrackState(
                    videoId = msg.videoId,
                    title = msg.title,
                    artist = msg.artist,
                    artworkUrl = msg.artworkUrl,
                    positionMs = msg.positionMs.coerceAtLeast(0L),
                    isPlaying = msg.isPlaying,
                    hostSentMs = msg.sentAtMs.takeIf { it > 0L } ?: now,
                    seq = msg.seq,
                )
                val targetPosMs = RustDsp.roomComputeSyncPos(
                    hostPosMs = track.positionMs,
                    isPlaying = track.isPlaying,
                    hostSentMs = track.hostSentMs,
                    localNowMs = now,
                    clockOffsetMs = 0L,
                )
                _uiState.update { it.copy(currentTrack = track, errorKey = null) }
                _syncCommands.tryEmit(RoomSyncCommand.SyncPlayback(track, targetPosMs))
            }
        }
    }

    private fun applyRoster(wireMembers: List<WireMember>, now: Long) {
        if (wireMembers.isEmpty()) return
        val list = wireMembers.take(MAX_ROOM_MEMBERS).map {
            RoomMember(
                pubkey = it.pubkey,
                name = it.name,
                isHost = it.isHost,
                lastSeenMs = now,
            )
        }
        _uiState.update { it.copy(members = list) }
    }

    private fun pruneStaleMembers() {
        val now = System.currentTimeMillis()
        var changed = false
        val iter = hostMembers.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (!entry.value.isHost && now - entry.value.lastSeenMs > MEMBER_TTL_MS) {
                iter.remove()
                changed = true
            }
        }
        if (changed) {
            _uiState.update { it.copy(members = sortedMembers()) }
        }
    }

    private fun sortedMembers(): List<RoomMember> =
        hostMembers.values
            .sortedWith(compareByDescending<RoomMember> { it.isHost }.thenBy { it.name.lowercase() })
            .take(MAX_ROOM_MEMBERS)

    private suspend fun sendSignedMessage(
        session: DefaultClientWebSocketSession,
        roomCode: String,
        message: RoomWireMessage,
    ) {
        val payload = json.encodeToString(RoomWireMessage.serializer(), message)
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val createdAtSec = System.currentTimeMillis() / 1000L
        val frame = RustDsp.roomBuildEvent(
            privKeyHex = sessionPrivKeyHex,
            roomCode = roomCode,
            plaintext = payload,
            createdAtSec = createdAtSec,
            nonce = nonce,
        ) ?: return
        runCatching { session.send(Frame.Text(frame)) }
    }

    private fun initSessionKeys(roomCode: String): Boolean {
        val privBytes = ByteArray(32).also { rng.nextBytes(it) }
        val privHex = privBytes.joinToString("") { "%02x".format(it) }
        val pubHex = RustDsp.roomPublicKey(privHex) ?: return false
        val tagHex = RustDsp.roomTag(roomCode) ?: return false
        sessionPrivKeyHex = privHex
        sessionPubKeyHex = pubHex
        roomTagHex = tagHex
        return true
    }

    private fun defaultDeviceName(): String {
        val model = runCatching { Build.MODEL }.getOrNull().orEmpty().trim()
        return model.ifBlank { "UpChord" }.take(20)
    }

    /** Pure policy helper tested in JVM unit tests. */
    internal fun canAcceptNewMember(currentCount: Int, alreadyPresent: Boolean): Boolean =
        alreadyPresent || currentCount < MAX_ROOM_MEMBERS
}
