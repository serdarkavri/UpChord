package com.serdarkavri.upchord.playback.room

import android.content.Context
import android.os.Build
import android.util.Log
import com.serdarkavri.upchord.R
import com.serdarkavri.upchord.data.DebugLog
import com.serdarkavri.upchord.data.settings.AppSettings
import com.serdarkavri.upchord.playback.audio.RustDsp
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.SecureRandom
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Serverless Social Manager (Phase 2):
 * - Follow requests, accepted friends, ECDH-encrypted Direct Messages, and 1-tap Listen Room invites.
 * - Uses Rust (`room.rs` kind 4424 ECDH + ChaCha20/HMAC-SHA256 + BIP-340 Schnorr).
 * - Smart Hybrid Push: live WebSocket while app/playback is active + 15-min WorkManager background poller.
 * - Local JSON persistence (`upchord_social_v1.json`) in app internal storage.
 */
object SocialManager {
    private const val TAG = "SocialManager"
    private const val STORE_FILENAME = "upchord_social_v1.json"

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
                    pingInterval(25, TimeUnit.SECONDS)
                    retryOnConnectionFailure(true)
                }
            }
        }
    }

    private val _uiState = MutableStateFlow(SocialUiState())
    val uiState: StateFlow<SocialUiState> = _uiState.asStateFlow()

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var initialized: Boolean = false
    private val activeSessions = ConcurrentHashMap<String, DefaultClientWebSocketSession>()
    private var liveJob: Job? = null

    private var myPrivKeyHex: String = ""
    private var myPubKeyHex: String = ""
    private var lastSyncSec: Long = 0L

    private val friendsMap = ConcurrentHashMap<String, SocialFriend>()
    private val messagesMap = ConcurrentHashMap<String, MutableList<DirectMessage>>()
    private val seenMsgIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    fun initialize(context: Context) {
        appContext = context.applicationContext
        val firstInit = !initialized
        if (firstInit) {
            initialized = true
            loadStore(context.applicationContext)
        }
        refreshIdentity()
        val bgEnabled = runCatching { AppSettings.socialBackgroundPush.value }.getOrDefault(true)
        _uiState.update { it.copy(backgroundPushEnabled = bgEnabled) }
        if (bgEnabled) {
            SocialPushWorker.schedule(context.applicationContext)
        } else {
            SocialPushWorker.cancel(context.applicationContext)
        }
        if (RustDsp.available && liveJob?.isActive != true && myPubKeyHex.length == 64) {
            startLiveListener()
        }
    }

    fun setBackgroundPushEnabled(context: Context, enabled: Boolean) {
        AppSettings.setSocialBackgroundPush(enabled)
        _uiState.update { it.copy(backgroundPushEnabled = enabled) }
        if (enabled) {
            SocialPushWorker.schedule(context.applicationContext)
        } else {
            SocialPushWorker.cancel(context.applicationContext)
        }
    }

    fun openConversation(peerPubkey: String?) {
        if (peerPubkey != null) {
            friendsMap[peerPubkey]?.let { f ->
                if (f.unreadCount > 0) {
                    friendsMap[peerPubkey] = f.copy(unreadCount = 0)
                    persistStoreAsync()
                }
            }
        }
        _uiState.update {
            it.copy(
                activeChatPeer = peerPubkey,
                friends = friendsMap.values.toList(),
            )
        }
    }

    fun friendStatusOf(pubkey: String): FriendStatus? = friendsMap[pubkey]?.status

    fun sendFollowRequest(peerPubkey: String, peerName: String, peerHandle: String = ""): Boolean {
        val cleanPub = peerPubkey.trim().lowercase()
        if (!SocialFriendCodeCodec.isValidPubkey(cleanPub) || cleanPub == myPubKeyHex) return false
        refreshIdentity()
        if (myPrivKeyHex.length != 64) return false

        val cleanName = RoomHandleCodec.sanitizeUsername(peerName).ifBlank { cleanPub.take(8) }
        val cleanHandle = peerHandle.ifBlank { RoomHandleCodec.formatHandle(cleanName, cleanPub) }
        val existing = friendsMap[cleanPub]
        if (existing?.status == FriendStatus.PENDING_INCOMING) {
            return acceptFollowRequest(cleanPub)
        }
        if (existing?.status != FriendStatus.ACCEPTED) {
            friendsMap[cleanPub] = SocialFriend(
                pubkey = cleanPub,
                name = cleanName,
                handle = cleanHandle,
                status = FriendStatus.PENDING_OUTGOING,
                addedAtMs = System.currentTimeMillis(),
            )
            publishUiAndSave()
        }
        val myName = currentUsername()
        val myHandle = RoomHandleCodec.formatHandle(myName, myPubKeyHex)
        val wire = SocialWireMessage(
            type = "follow_req",
            name = myName,
            handle = myHandle,
            msgId = newMsgId(),
            sentAtMs = System.currentTimeMillis(),
        )
        scope.launch { sendSocialEvent(cleanPub, wire) }
        return true
    }

    fun addFriendByCode(rawCode: String): Boolean {
        val parsed = SocialFriendCodeCodec.parse(rawCode) ?: return false
        return sendFollowRequest(parsed.pubkey, parsed.name)
    }

    fun acceptFollowRequest(peerPubkey: String): Boolean {
        val cleanPub = peerPubkey.trim().lowercase()
        val existing = friendsMap[cleanPub] ?: return false
        refreshIdentity()
        if (myPrivKeyHex.length != 64) return false

        friendsMap[cleanPub] = existing.copy(
            status = FriendStatus.ACCEPTED,
            addedAtMs = System.currentTimeMillis(),
        )
        publishUiAndSave()

        val myName = currentUsername()
        val myHandle = RoomHandleCodec.formatHandle(myName, myPubKeyHex)
        val wire = SocialWireMessage(
            type = "follow_acc",
            name = myName,
            handle = myHandle,
            msgId = newMsgId(),
            sentAtMs = System.currentTimeMillis(),
        )
        scope.launch { sendSocialEvent(cleanPub, wire) }
        return true
    }

    fun removeFriend(peerPubkey: String) {
        val cleanPub = peerPubkey.trim().lowercase()
        friendsMap.remove(cleanPub)
        messagesMap.remove(cleanPub)
        if (_uiState.value.activeChatPeer == cleanPub) {
            _uiState.update { it.copy(activeChatPeer = null) }
        }
        publishUiAndSave()
    }

    fun sendDirectMessage(peerPubkey: String, rawText: String): Boolean {
        val cleanPub = peerPubkey.trim().lowercase()
        val cleanText = rawText.trim().replace(Regex("[\\r\\n]+"), " ").take(MAX_DM_LENGTH)
        if (!SocialFriendCodeCodec.isValidPubkey(cleanPub) || cleanText.isBlank()) return false
        refreshIdentity()
        if (myPrivKeyHex.length != 64) return false

        val now = System.currentTimeMillis()
        val msgId = newMsgId()
        val dm = DirectMessage(
            id = msgId,
            peerPubkey = cleanPub,
            senderPubkey = myPubKeyHex,
            text = cleanText,
            sentAtMs = now,
            isSelf = true,
        )
        appendMessage(dm, notify = false)

        val myName = currentUsername()
        val myHandle = RoomHandleCodec.formatHandle(myName, myPubKeyHex)
        val wire = SocialWireMessage(
            type = "dm",
            name = myName,
            handle = myHandle,
            msgId = msgId,
            text = cleanText,
            sentAtMs = now,
        )
        scope.launch { sendSocialEvent(cleanPub, wire) }
        return true
    }

    fun sendRoomInvite(peerPubkey: String, roomCode: String): Boolean {
        val cleanPub = peerPubkey.trim().lowercase()
        if (!SocialFriendCodeCodec.isValidPubkey(cleanPub) || !RoomCodeCodec.isValid(roomCode)) return false
        refreshIdentity()
        if (myPrivKeyHex.length != 64) return false

        val formatted = RoomCodeCodec.formatDisplay(roomCode)
        val now = System.currentTimeMillis()
        val msgId = newMsgId()
        val dm = DirectMessage(
            id = msgId,
            peerPubkey = cleanPub,
            senderPubkey = myPubKeyHex,
            text = formatted,
            roomInviteCode = formatted,
            sentAtMs = now,
            isSelf = true,
        )
        appendMessage(dm, notify = false)

        val myName = currentUsername()
        val myHandle = RoomHandleCodec.formatHandle(myName, myPubKeyHex)
        val wire = SocialWireMessage(
            type = "room_invite",
            name = myName,
            handle = myHandle,
            msgId = msgId,
            roomCode = formatted,
            text = formatted,
            sentAtMs = now,
        )
        scope.launch { sendSocialEvent(cleanPub, wire) }
        return true
    }

    /**
     * One-shot background poll invoked by [SocialPushWorker] when the app is closed.
     */
    suspend fun pollOnce(context: Context) {
        appContext = context.applicationContext
        if (!initialized) {
            initialized = true
            loadStore(context.applicationContext)
        }
        refreshIdentity()
        if (!RustDsp.available || myPrivKeyHex.length != 64 || myPubKeyHex.length != 64) return

        val since = if (lastSyncSec > 0L) (lastSyncSec - 180L).coerceAtLeast(0L) else (System.currentTimeMillis() / 1000L) - 86_400L * 7L
        for (relayUrl in DEFAULT_RELAYS.take(3)) {
            val gotEose = withTimeoutOrNull(5_000L) {
                runCatching {
                    val session = httpClient.webSocketSession(relayUrl)
                    val subId = "uc_poll_${myPubKeyHex.take(6)}"
                    val req = """["REQ","$subId",{"kinds":[$SOCIAL_NOSTR_KIND],"#p":["$myPubKeyHex"],"since":$since,"limit":40}]"""
                    session.send(Frame.Text(req))
                    for (frame in session.incoming) {
                        if (frame is Frame.Text) {
                            val txt = frame.readText()
                            if (txt.startsWith("[\"EOSE\"")) break
                            handleIncomingRelayFrame(txt, allowNotification = true)
                        }
                    }
                    runCatching { session.send(Frame.Text("""["CLOSE","$subId"]""")) }
                    true
                }.getOrDefault(false)
            } == true
            if (gotEose) break
        }
    }

    private fun startLiveListener() {
        liveJob?.cancel()
        liveJob = scope.launch {
            // Listen on top 3 relays simultaneously so sender & recipient never miss each other across relays
            DEFAULT_RELAYS.take(3).forEach { relayUrl ->
                launch {
                    var backoffMs = 2_000L
                    while (isActive && myPubKeyHex.length == 64) {
                        try {
                            val session = httpClient.webSocketSession(relayUrl)
                            activeSessions[relayUrl] = session
                            backoffMs = 2_000L
                            _uiState.update { it.copy(liveConnected = activeSessions.isNotEmpty()) }

                            val subId = "uc_soc_${myPubKeyHex.take(8)}"
                            val since = if (lastSyncSec > 0L) (lastSyncSec - 300L).coerceAtLeast(0L) else (System.currentTimeMillis() / 1000L) - 86_400L * 7L
                            val req = """["REQ","$subId",{"kinds":[$SOCIAL_NOSTR_KIND],"#p":["$myPubKeyHex"],"since":$since,"limit":60}]"""
                            session.send(Frame.Text(req))
                            DebugLog.d(TAG, "Social listener connected: $relayUrl")

                            for (frame in session.incoming) {
                                if (frame is Frame.Text) {
                                    handleIncomingRelayFrame(frame.readText(), allowNotification = true)
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.w(TAG, "Social relay $relayUrl dropped: ${t.message}")
                        } finally {
                            activeSessions.remove(relayUrl)
                            _uiState.update { it.copy(liveConnected = activeSessions.isNotEmpty()) }
                        }
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
                    }
                }
            }
        }
    }

    private fun handleIncomingRelayFrame(rawText: String, allowNotification: Boolean) {
        val array = runCatching { json.parseToJsonElement(rawText).jsonArray }.getOrNull() ?: return
        if (array.size < 3) return
        if (array[0].jsonPrimitive.content != "EVENT") return

        val eventObj = runCatching { array[2].jsonObject.toString() }.getOrNull() ?: return
        val opened = RustDsp.socialOpenEvent(myPrivKeyHex, eventObj) ?: return
        val senderPub = opened.pubkey.lowercase()
        if (senderPub == myPubKeyHex) return

        if (opened.createdAtSec > lastSyncSec) {
            lastSyncSec = opened.createdAtSec
        }
        val wire = runCatching {
            json.decodeFromString(SocialWireMessage.serializer(), opened.plaintext)
        }.getOrNull() ?: return

        val senderName = RoomHandleCodec.sanitizeUsername(wire.name).ifBlank { senderPub.take(8) }
        val senderHandle = wire.handle.ifBlank { RoomHandleCodec.formatHandle(senderName, senderPub) }
        val now = wire.sentAtMs.takeIf { it > 0L } ?: (opened.createdAtSec * 1000L)
        val ctx = appContext

        when (wire.type) {
            "follow_req" -> {
                val existing = friendsMap[senderPub]
                if (existing?.status == FriendStatus.ACCEPTED) return
                val newStatus = if (existing?.status == FriendStatus.PENDING_OUTGOING) {
                    FriendStatus.ACCEPTED
                } else {
                    FriendStatus.PENDING_INCOMING
                }
                friendsMap[senderPub] = SocialFriend(
                    pubkey = senderPub,
                    name = senderName,
                    handle = senderHandle,
                    status = newStatus,
                    addedAtMs = now,
                )
                publishUiAndSave()
                if (allowNotification && ctx != null && newStatus == FriendStatus.PENDING_INCOMING) {
                    SocialNotifications.showNotification(
                        context = ctx,
                        title = ctx.getString(R.string.social_notif_follow_title),
                        body = ctx.getString(R.string.social_notif_follow_body, senderHandle),
                        notificationId = senderPub.hashCode(),
                    )
                }
            }

            "follow_acc" -> {
                val existing = friendsMap[senderPub]
                friendsMap[senderPub] = SocialFriend(
                    pubkey = senderPub,
                    name = senderName,
                    handle = senderHandle,
                    status = FriendStatus.ACCEPTED,
                    addedAtMs = existing?.addedAtMs ?: now,
                    lastMessageAtMs = existing?.lastMessageAtMs ?: now,
                    unreadCount = existing?.unreadCount ?: 0,
                )
                publishUiAndSave()
                if (allowNotification && ctx != null && existing?.status != FriendStatus.ACCEPTED) {
                    SocialNotifications.showNotification(
                        context = ctx,
                        title = ctx.getString(R.string.social_notif_accepted_title),
                        body = ctx.getString(R.string.social_notif_accepted_body, senderHandle),
                        notificationId = senderPub.hashCode() + 1,
                    )
                }
            }

            "dm", "room_invite" -> {
                val isInvite = wire.type == "room_invite" && RoomCodeCodec.isValid(wire.roomCode)
                val cleanText = if (isInvite) {
                    RoomCodeCodec.formatDisplay(wire.roomCode)
                } else {
                    wire.text.trim().take(MAX_DM_LENGTH)
                }
                if (cleanText.isBlank()) return

                // Ensure sender appears in friends list
                val existing = friendsMap[senderPub]
                if (existing == null) {
                    friendsMap[senderPub] = SocialFriend(
                        pubkey = senderPub,
                        name = senderName,
                        handle = senderHandle,
                        status = FriendStatus.ACCEPTED,
                        addedAtMs = now,
                        lastMessageAtMs = now,
                    )
                }
                val msgId = wire.msgId.ifBlank { "${senderPub.take(8)}_${now}_${cleanText.hashCode()}" }
                val dm = DirectMessage(
                    id = msgId,
                    peerPubkey = senderPub,
                    senderPubkey = senderPub,
                    text = cleanText,
                    roomInviteCode = if (isInvite) cleanText else "",
                    sentAtMs = now,
                    isSelf = false,
                )
                val added = appendMessage(dm, notify = allowNotification)
                if (added && allowNotification && ctx != null && _uiState.value.activeChatPeer != senderPub) {
                    val body = if (isInvite) {
                        ctx.getString(R.string.social_notif_invite_body, senderName, cleanText)
                    } else {
                        cleanText
                    }
                    SocialNotifications.showNotification(
                        context = ctx,
                        title = senderHandle,
                        body = body,
                        notificationId = msgId.hashCode(),
                    )
                }
            }
        }
    }

    private fun appendMessage(dm: DirectMessage, notify: Boolean): Boolean {
        if (!seenMsgIds.add(dm.id)) return false
        val list = messagesMap.getOrPut(dm.peerPubkey) { Collections.synchronizedList(mutableListOf()) }
        synchronized(list) {
            list.add(dm)
            list.sortBy { it.sentAtMs }
            if (list.size > MAX_DM_PER_PEER) {
                val excess = list.size - MAX_DM_PER_PEER
                repeat(excess) { list.removeAt(0) }
            }
        }
        friendsMap[dm.peerPubkey]?.let { f ->
            val incrementUnread = !dm.isSelf && notify && _uiState.value.activeChatPeer != dm.peerPubkey
            friendsMap[dm.peerPubkey] = f.copy(
                lastMessageAtMs = maxOf(f.lastMessageAtMs, dm.sentAtMs),
                unreadCount = if (incrementUnread) (f.unreadCount + 1).coerceAtMost(99) else f.unreadCount,
            )
        }
        publishUiAndSave()
        return true
    }

    private suspend fun sendSocialEvent(recipientPubHex: String, wire: SocialWireMessage) {
        val payload = json.encodeToString(SocialWireMessage.serializer(), wire)
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val createdAtSec = System.currentTimeMillis() / 1000L
        val frame = RustDsp.socialBuildEvent(
            privKeyHex = myPrivKeyHex,
            recipientPubHex = recipientPubHex,
            plaintext = payload,
            createdAtSec = createdAtSec,
            nonce = nonce,
        ) ?: return

        // Fan-out to all relays in parallel so any relay the recipient listens on receives the event
        DEFAULT_RELAYS.forEach { relayUrl ->
            scope.launch {
                val existing = activeSessions[relayUrl]
                if (existing != null) {
                    val sent = runCatching { existing.send(Frame.Text(frame)) }.isSuccess
                    if (sent) return@launch
                }
                withTimeoutOrNull(6_000L) {
                    runCatching {
                        val s = httpClient.webSocketSession(relayUrl)
                        s.send(Frame.Text(frame))
                        delay(350L)
                    }
                }
            }
        }
    }

    private fun publishUiAndSave() {
        val snapshotMsgs = messagesMap.mapValues { (_, list) ->
            synchronized(list) { list.toList() }
        }
        _uiState.update {
            it.copy(
                friends = friendsMap.values.toList(),
                messagesByPeer = snapshotMsgs,
                myPubkey = myPubKeyHex,
                myFriendCode = SocialFriendCodeCodec.encode(myPubKeyHex, currentUsername()),
            )
        }
        persistStoreAsync()
    }

    private fun loadStore(context: Context) {
        val file = File(context.filesDir, STORE_FILENAME)
        if (!file.exists()) return
        val snap = runCatching {
            json.decodeFromString(SocialSnapshot.serializer(), file.readText())
        }.getOrNull() ?: return

        lastSyncSec = snap.lastSyncSec
        friendsMap.clear()
        snap.friends.forEach { friendsMap[it.pubkey] = it }
        messagesMap.clear()
        seenMsgIds.clear()
        snap.messages.forEach { m ->
            seenMsgIds.add(m.id)
            messagesMap.getOrPut(m.peerPubkey) { Collections.synchronizedList(mutableListOf()) }.add(m)
        }
        publishUiOnly()
    }

    private fun publishUiOnly() {
        val snapshotMsgs = messagesMap.mapValues { (_, list) ->
            synchronized(list) { list.toList() }
        }
        _uiState.update {
            it.copy(
                friends = friendsMap.values.toList(),
                messagesByPeer = snapshotMsgs,
                myPubkey = myPubKeyHex,
                myFriendCode = SocialFriendCodeCodec.encode(myPubKeyHex, currentUsername()),
            )
        }
    }

    private fun persistStoreAsync() {
        val ctx = appContext ?: return
        val friendsCopy = friendsMap.values.toList()
        val msgsCopy = messagesMap.values.flatMap { list -> synchronized(list) { list.toList() } }
        val syncSec = lastSyncSec
        scope.launch {
            runCatching {
                val snap = SocialSnapshot(
                    friends = friendsCopy,
                    messages = msgsCopy,
                    lastSyncSec = syncSec,
                )
                val tmp = File(ctx.filesDir, "$STORE_FILENAME.tmp")
                val target = File(ctx.filesDir, STORE_FILENAME)
                tmp.writeText(json.encodeToString(SocialSnapshot.serializer(), snap))
                tmp.renameTo(target)
            }
        }
    }

    private fun refreshIdentity() {
        val savedKey = runCatching { AppSettings.roomIdentityKey.value }.getOrNull().orEmpty()
        val priv = if (savedKey.length == 64 && savedKey.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            savedKey.lowercase()
        } else {
            val bytes = ByteArray(32).also { rng.nextBytes(it) }
            val gen = bytes.joinToString("") { "%02x".format(it) }
            AppSettings.setRoomIdentityKey(gen)
            gen
        }
        myPrivKeyHex = priv
        if (RustDsp.available) {
            myPubKeyHex = RustDsp.roomPublicKey(priv).orEmpty()
        }
        _uiState.update {
            it.copy(
                myPubkey = myPubKeyHex,
                myFriendCode = SocialFriendCodeCodec.encode(myPubKeyHex, currentUsername()),
            )
        }
    }

    private fun currentUsername(): String {
        val saved = runCatching { AppSettings.roomUsername.value }.getOrNull().orEmpty()
        val fallback = runCatching { Build.MODEL }.getOrNull().orEmpty()
        return RoomHandleCodec.sanitizeUsername(saved.ifBlank { fallback }).ifBlank { "upchord" }
    }

    private fun newMsgId(): String = UUID.randomUUID().toString().replace("-", "").take(12)
}
