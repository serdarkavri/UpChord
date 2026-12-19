package com.serdarkavri.upchord.playback.room

import android.os.Build
import android.util.Log
import com.serdarkavri.upchord.data.DebugLog
import com.serdarkavri.upchord.data.model.Song
import com.serdarkavri.upchord.data.settings.AppSettings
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
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Serverless, end-to-end encrypted Listen Room manager (2-5 participants) with
 * persistent decentralized `@username#XXXX` identity and ephemeral in-room live chat.
 *
 * - Cryptography & Nostr NIP-01 BIP-340 Schnorr signing run in Rust (`libupchord_dsp.so`, `room.rs`).
 * - Transport uses Ktor OkHttp WebSockets over public Nostr ephemeral relays (kind 24242).
 * - Only the room Host can publish authoritative playback state; all members (up to 5) can
 *   exchange encrypted live chat messages and quick reactions during the session.
 */
object ListenRoomManager {
    private const val TAG = "ListenRoom"
    private const val MEMBER_TTL_MS = 35_000L
    private const val HOST_HEARTBEAT_MS = 5_000L
    private const val LISTENER_PING_MS = 14_000L

    private val DEFAULT_RELAYS = listOf(
        "wss://nos.lol",
        "wss://relay.damus.io",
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
            localDisplayName = initialUsername(),
            localHandle = RoomHandleCodec.formatHandle(initialUsername(), ""),
            rustCryptoActive = RustDsp.available,
        ),
    )
    val uiState: StateFlow<ListenRoomUiState> = _uiState.asStateFlow()

    private val _syncCommands = MutableSharedFlow<RoomSyncCommand>(extraBufferCapacity = 8)
    val syncCommands: SharedFlow<RoomSyncCommand> = _syncCommands.asSharedFlow()

    private val _sheetVisible = MutableStateFlow(false)
    val sheetVisible: StateFlow<Boolean> = _sheetVisible.asStateFlow()

    @Volatile
    private var chatTabVisible: Boolean = false

    fun openSheet() {
        syncSavedIdentityToUi()
        _sheetVisible.value = true
    }

    fun closeSheet() {
        chatTabVisible = false
        _sheetVisible.value = false
    }

    fun setChatTabVisible(visible: Boolean) {
        chatTabVisible = visible
        if (visible && _uiState.value.unreadChatCount > 0) {
            _uiState.update { it.copy(unreadChatCount = 0) }
        }
    }

    fun updateUsername(rawUsername: String) {
        val clean = RoomHandleCodec.sanitizeUsername(rawUsername).ifBlank { defaultDeviceName() }
        AppSettings.setRoomUsername(clean)
        val pk = sessionPubKeyHex.ifBlank { ensurePersistentPubKeyOrEmpty() }
        val handle = RoomHandleCodec.formatHandle(clean, pk)

        if (_uiState.value.role == RoomRole.HOST && pk.isNotBlank()) {
            hostMembers[pk]?.let { existing ->
                hostMembers[pk] = existing.copy(name = clean, handle = handle)
            }
        }
        _uiState.update { state ->
            val updatedMembers = if (state.isActive && pk.isNotBlank()) {
                state.members.map { m ->
                    if (m.pubkey == pk) m.copy(name = clean, handle = handle) else m
                }
            } else {
                state.members
            }
            state.copy(
                localDisplayName = clean,
                localHandle = handle,
                members = updatedMembers,
            )
        }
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
    private val seenChatIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    @Volatile
    private var latestHostTrack: RoomTrackState? = null

    fun createRoom(displayName: String = initialUsername()): Boolean {
        if (!RustDsp.available) {
            _uiState.update { it.copy(errorKey = "rust_unavailable", connectionState = RoomConnectionState.ERROR) }
            return false
        }
        leaveRoom(sendNotice = false)

        val cleanName = RoomHandleCodec.sanitizeUsername(displayName).ifBlank { defaultDeviceName() }
        AppSettings.setRoomUsername(cleanName)
        val code = RoomCodeCodec.generate()
        if (!initSessionKeys(code)) {
            _uiState.update { it.copy(errorKey = "crypto_error", connectionState = RoomConnectionState.ERROR) }
            return false
        }

        val handle = RoomHandleCodec.formatHandle(cleanName, sessionPubKeyHex)
        hostPubKeyHex = sessionPubKeyHex
        stateSeq = 0L
        hostMembers.clear()
        seenChatIds.clear()
        val now = System.currentTimeMillis()
        hostMembers[sessionPubKeyHex] = RoomMember(
            pubkey = sessionPubKeyHex,
            name = cleanName,
            handle = handle,
            isHost = true,
            lastSeenMs = now,
        )

        _uiState.value = ListenRoomUiState(
            role = RoomRole.HOST,
            connectionState = RoomConnectionState.CONNECTING,
            roomCode = code,
            members = sortedMembers(),
            localDisplayName = cleanName,
            localHandle = handle,
            rustCryptoActive = true,
            isHostVerified = true,
        )
        DebugLog.d(TAG, "Creating room $code as $handle (max=$MAX_ROOM_MEMBERS)")
        startRelayLoop(code)
        startHostHeartbeat()
        return true
    }

    fun joinRoom(rawCode: String, displayName: String = initialUsername()): Boolean {
        if (!RustDsp.available) {
            _uiState.update { it.copy(errorKey = "rust_unavailable", connectionState = RoomConnectionState.ERROR) }
            return false
        }
        if (!RoomCodeCodec.isValid(rawCode)) {
            _uiState.update { it.copy(errorKey = "invalid_code", connectionState = RoomConnectionState.ERROR) }
            return false
        }
        leaveRoom(sendNotice = false)

        val cleanName = RoomHandleCodec.sanitizeUsername(displayName).ifBlank { defaultDeviceName() }
        AppSettings.setRoomUsername(cleanName)
        val formattedCode = RoomCodeCodec.formatDisplay(rawCode)
        if (!initSessionKeys(formattedCode)) {
            _uiState.update { it.copy(errorKey = "crypto_error", connectionState = RoomConnectionState.ERROR) }
            return false
        }

        val handle = RoomHandleCodec.formatHandle(cleanName, sessionPubKeyHex)
        hostPubKeyHex = null
        lastAppliedHostSeq = -1L
        hostMembers.clear()
        seenChatIds.clear()

        _uiState.value = ListenRoomUiState(
            role = RoomRole.LISTENER,
            connectionState = RoomConnectionState.CONNECTING,
            roomCode = formattedCode,
            members = listOf(
                RoomMember(
                    pubkey = sessionPubKeyHex,
                    name = cleanName,
                    handle = handle,
                    isHost = false,
                    lastSeenMs = System.currentTimeMillis(),
                ),
            ),
            localDisplayName = cleanName,
            localHandle = handle,
            rustCryptoActive = true,
        )
        DebugLog.d(TAG, "Joining room $formattedCode as $handle")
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
        seenChatIds.clear()
        hostPubKeyHex = null
        latestHostTrack = null
        lastAppliedHostSeq = -1L
        lastHostBroadcastVideoId = ""
        lastHostBroadcastPosMs = -1L
        chatTabVisible = false

        val savedName = current.localDisplayName.ifBlank { initialUsername() }
        val savedHandle = current.localHandle.ifBlank { RoomHandleCodec.formatHandle(savedName, sessionPubKeyHex) }
        _uiState.value = ListenRoomUiState(
            localDisplayName = savedName,
            localHandle = savedHandle,
            rustCryptoActive = RustDsp.available,
        )
    }

    fun clearError() {
        _uiState.update { it.copy(errorKey = null) }
    }

    /**
     * Broadcasts an encrypted ephemeral chat message or quick reaction to all room members.
     */
    fun sendChatMessage(rawText: String, isReaction: Boolean = false): Boolean {
        val state = _uiState.value
        if (!state.isActive || state.roomCode.isBlank()) return false
        val session = activeSession ?: return false
        val cleanText = RoomHandleCodec.sanitizeChatText(rawText)
        if (cleanText.isBlank()) return false

        val msgId = UUID.randomUUID().toString().replace("-", "").take(12)
        val now = System.currentTimeMillis()
        val senderName = state.localDisplayName.ifBlank { initialUsername() }
        val senderHandle = state.localHandle.ifBlank { RoomHandleCodec.formatHandle(senderName, sessionPubKeyHex) }

        val chatMsg = RoomChatMessage(
            id = msgId,
            senderPubkey = sessionPubKeyHex,
            senderName = senderName,
            senderHandle = senderHandle,
            text = cleanText,
            sentAtMs = now,
            isSelf = true,
            isHost = state.role == RoomRole.HOST,
            isReaction = isReaction,
        )
        appendChatMessage(chatMsg, countUnread = false)

        val wire = RoomWireMessage(
            type = "chat",
            name = senderName,
            handle = senderHandle,
            msgId = msgId,
            text = cleanText,
            sentAtMs = now,
            reaction = isReaction,
        )
        val roomCode = state.roomCode
        scope.launch {
            sendSignedMessage(session, roomCode, wire)
        }
        return true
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
        val wireMembers = sortedMembers().map { WireMember(it.pubkey, it.name, it.handle, it.isHost) }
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
                        val wireMembers = sortedMembers().map { WireMember(it.pubkey, it.name, it.handle, it.isHost) }
                        sendSignedMessage(session, code, RoomWireMessage(type = "roster", members = wireMembers))
                    }
                }
            }
        }
    }

    private fun startListenerPing() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            // Host discovery phase: re-send join every 1.5s up to 5s; never enter active room until host replies
            var waitedMs = 0L
            while (isActive && _uiState.value.role == RoomRole.LISTENER && hostPubKeyHex == null) {
                delay(1_500L)
                val state = _uiState.value
                waitedMs += 1_500L
                if (waitedMs >= 5_000L && hostPubKeyHex == null) {
                    DebugLog.d(TAG, "No host responded for ${state.roomCode} within 5s")
                        leaveRoom(sendNotice = false)
                        _uiState.update {
                            it.copy(
                                errorKey = "room_not_found",
                                connectionState = RoomConnectionState.ERROR,
                            )
                        }
                    return@launch
                }
                if (state.connectionState == RoomConnectionState.CONNECTED) {
                    activeSession?.let { session ->
                        if (state.roomCode.isNotBlank()) {
                            sendSignedMessage(
                                session,
                                state.roomCode,
                                RoomWireMessage(
                                    type = "join",
                                    name = state.localDisplayName,
                                    handle = state.localHandle,
                                ),
                            )
                        }
                    }
                }
            }
            while (isActive && _uiState.value.role == RoomRole.LISTENER) {
                delay(LISTENER_PING_MS)
                val session = activeSession ?: continue
                val state = _uiState.value
                if (state.roomCode.isNotBlank()) {
                    sendSignedMessage(
                        session,
                        state.roomCode,
                        RoomWireMessage(
                            type = "ping",
                            name = state.localDisplayName,
                            handle = state.localHandle,
                        ),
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
                    val state = _uiState.value
                    if (state.role == RoomRole.LISTENER) {
                        sendSignedMessage(
                            session,
                            roomCode,
                            RoomWireMessage(
                                type = "join",
                                name = state.localDisplayName,
                                handle = state.localHandle,
                            ),
                        )
                    } else if (state.role == RoomRole.HOST) {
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

        if (msg.type == "chat") {
            handleIncomingChat(opened.pubkey, msg)
            return
        }

        when (role) {
            RoomRole.HOST -> handleMessageAsHost(roomCode, opened.pubkey, msg)
            RoomRole.LISTENER -> handleMessageAsListener(opened.pubkey, msg)
            RoomRole.NONE -> Unit
        }
    }

    private fun handleIncomingChat(senderPubkey: String, msg: RoomWireMessage) {
        val cleanText = RoomHandleCodec.sanitizeChatText(msg.text)
        if (cleanText.isBlank()) return

        val state = _uiState.value
        if (!state.isActive) return
        // Host only accepts chat from admitted members (prevents 6th+ rejected user spam)
        if (state.role == RoomRole.HOST && !hostMembers.containsKey(senderPubkey)) return

        val knownMember = state.members.firstOrNull { it.pubkey == senderPubkey }
        val senderName = msg.name.trim().ifBlank { knownMember?.name ?: senderPubkey.take(6) }.take(24)
        val senderHandle = msg.handle.trim().ifBlank {
            knownMember?.handle?.ifBlank { null } ?: RoomHandleCodec.formatHandle(senderName, senderPubkey)
        }
        val msgId = msg.msgId.ifBlank { "${senderPubkey.take(8)}_${msg.sentAtMs}_${cleanText.hashCode()}" }

        val chatMsg = RoomChatMessage(
            id = msgId,
            senderPubkey = senderPubkey,
            senderName = senderName,
            senderHandle = senderHandle,
            text = cleanText,
            sentAtMs = msg.sentAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            isSelf = false,
            isHost = senderPubkey == hostPubKeyHex || knownMember?.isHost == true,
            isReaction = msg.reaction,
        )
        appendChatMessage(chatMsg, countUnread = !(_sheetVisible.value && chatTabVisible))
    }

    private fun appendChatMessage(msg: RoomChatMessage, countUnread: Boolean) {
        if (!seenChatIds.add(msg.id)) return
        _uiState.update { state ->
            val updated = (state.chatMessages + msg).takeLast(MAX_ROOM_CHAT_MESSAGES)
            state.copy(
                chatMessages = updated,
                unreadChatCount = if (countUnread) (state.unreadChatCount + 1).coerceAtMost(99) else state.unreadChatCount,
            )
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
                val memberHandle = msg.handle.trim().ifBlank { RoomHandleCodec.formatHandle(memberName, senderPubkey) }
                hostMembers[senderPubkey] = RoomMember(
                    pubkey = senderPubkey,
                    name = memberName,
                    handle = memberHandle,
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
                        val wireMembers = sortedMembers().map { WireMember(it.pubkey, it.name, it.handle, it.isHost) }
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
                    val wireMembers = sortedMembers().map { WireMember(it.pubkey, it.name, it.handle, it.isHost) }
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
                _uiState.update { it.copy(isHostVerified = true, errorKey = null) }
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
                _uiState.update { it.copy(isHostVerified = true, errorKey = null) }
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
                _uiState.update { it.copy(currentTrack = track, isHostVerified = true, errorKey = null) }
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
                handle = it.handle.ifBlank { RoomHandleCodec.formatHandle(it.name, it.pubkey) },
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
        val privHex = ensurePersistentPrivKeyHex()
        val pubHex = RustDsp.roomPublicKey(privHex) ?: return false
        val tagHex = RustDsp.roomTag(roomCode) ?: return false
        sessionPrivKeyHex = privHex
        sessionPubKeyHex = pubHex
        roomTagHex = tagHex
        return true
    }

    private fun ensurePersistentPrivKeyHex(): String {
        val saved = AppSettings.roomIdentityKey.value
        if (saved.length == 64 && saved.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return saved.lowercase()
        }
        val privBytes = ByteArray(32).also { rng.nextBytes(it) }
        val generated = privBytes.joinToString("") { "%02x".format(it) }
        AppSettings.setRoomIdentityKey(generated)
        return generated
    }

    private fun ensurePersistentPubKeyOrEmpty(): String {
        if (!RustDsp.available) return ""
        val privHex = ensurePersistentPrivKeyHex()
        return RustDsp.roomPublicKey(privHex).orEmpty()
    }

    private fun syncSavedIdentityToUi() {
        val current = _uiState.value
        val name = AppSettings.roomUsername.value.ifBlank { current.localDisplayName.ifBlank { defaultDeviceName() } }
        val pk = sessionPubKeyHex.ifBlank { ensurePersistentPubKeyOrEmpty() }
        val handle = RoomHandleCodec.formatHandle(name, pk)
        if (name != current.localDisplayName || handle != current.localHandle) {
            _uiState.update { it.copy(localDisplayName = name, localHandle = handle) }
        }
    }

    private fun initialUsername(): String {
        val saved = runCatching { AppSettings.roomUsername.value }.getOrNull().orEmpty()
        return RoomHandleCodec.sanitizeUsername(saved).ifBlank { defaultDeviceName() }
    }

    private fun defaultDeviceName(): String {
        val model = runCatching { Build.MODEL }.getOrNull().orEmpty().trim()
        return RoomHandleCodec.sanitizeUsername(model).ifBlank { "upchord" }.take(20)
    }

    /** Pure policy helper tested in JVM unit tests. */
    internal fun canAcceptNewMember(currentCount: Int, alreadyPresent: Boolean): Boolean =
        alreadyPresent || currentCount < MAX_ROOM_MEMBERS
}
