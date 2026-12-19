package com.serdarkavri.upchord.playback.room

import kotlinx.serialization.Serializable
import java.security.SecureRandom

/** Hard cap on simultaneous room participants (1 Host + up to 4 Listeners). */
const val MAX_ROOM_MEMBERS = 5

/** Ephemeral Nostr event kind (20000..29999: relays forward without persisting). */
const val ROOM_NOSTR_KIND = 24242

/** Maximum ephemeral chat messages retained in memory per active room session. */
const val MAX_ROOM_CHAT_MESSAGES = 80

/** Maximum length of a single in-room chat message. */
const val MAX_CHAT_MESSAGE_LENGTH = 240

enum class RoomRole {
    NONE,
    HOST,
    LISTENER,
}

enum class RoomConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

data class RoomMember(
    val pubkey: String,
    val name: String,
    val handle: String = "",
    val isHost: Boolean,
    val lastSeenMs: Long,
)

data class RoomChatMessage(
    val id: String,
    val senderPubkey: String,
    val senderName: String,
    val senderHandle: String,
    val text: String,
    val sentAtMs: Long,
    val isSelf: Boolean,
    val isHost: Boolean,
    val isReaction: Boolean = false,
)

data class RoomTrackState(
    val videoId: String,
    val title: String,
    val artist: String,
    val artworkUrl: String,
    val positionMs: Long,
    val isPlaying: Boolean,
    val hostSentMs: Long,
    val seq: Long,
)

data class ListenRoomUiState(
    val role: RoomRole = RoomRole.NONE,
    val connectionState: RoomConnectionState = RoomConnectionState.DISCONNECTED,
    val roomCode: String = "",
    val activeRelay: String = "",
    val members: List<RoomMember> = emptyList(),
    val currentTrack: RoomTrackState? = null,
    val chatMessages: List<RoomChatMessage> = emptyList(),
    val unreadChatCount: Int = 0,
    val errorKey: String? = null,
    val localDisplayName: String = "",
    val localHandle: String = "",
    val rustCryptoActive: Boolean = false,
    val isHostVerified: Boolean = false,
) {
    val isActive: Boolean get() = role == RoomRole.HOST || (role == RoomRole.LISTENER && isHostVerified)
    val isSearchingRoom: Boolean get() = role == RoomRole.LISTENER && !isHostVerified
    val memberCount: Int get() = members.size
}

/** Command emitted by [ListenRoomManager] for [MainActivity] to drive the local MediaController. */
sealed interface RoomSyncCommand {
    data class SyncPlayback(
        val track: RoomTrackState,
        val targetPositionMs: Long,
    ) : RoomSyncCommand
}

@Serializable
internal data class RoomWireMessage(
    val type: String,
    val name: String = "",
    val handle: String = "",
    val videoId: String = "",
    val title: String = "",
    val artist: String = "",
    val artworkUrl: String = "",
    val positionMs: Long = 0L,
    val isPlaying: Boolean = false,
    val sentAtMs: Long = 0L,
    val seq: Long = 0L,
    val targetPubkey: String = "",
    val members: List<WireMember> = emptyList(),
    val msgId: String = "",
    val text: String = "",
    val reaction: Boolean = false,
)

@Serializable
internal data class WireMember(
    val pubkey: String,
    val name: String,
    val handle: String = "",
    val isHost: Boolean = false,
)

object RoomCodeCodec {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val WEIGHTS_1 = intArrayOf(3, 7, 11, 13, 17, 19)
    private val WEIGHTS_2 = intArrayOf(5, 13, 17, 23, 29, 31)
    private val rng = SecureRandom()

    private fun computeCheckPair(body6: String): Pair<Char, Char>? {
        var acc1 = 5
        var acc2 = 11
        for (i in 0 until 6) {
            val idx = ALPHABET.indexOf(body6[i])
            if (idx < 0) return null
            acc1 = (acc1 + (idx + 1) * WEIGHTS_1[i]) % ALPHABET.length
            acc2 = (acc2 + (idx + 3) * WEIGHTS_2[i]) % ALPHABET.length
        }
        return ALPHABET[acc1] to ALPHABET[acc2]
    }

    fun generate(): String {
        val body6 = buildString(6) {
            repeat(6) { append(ALPHABET[rng.nextInt(ALPHABET.length)]) }
        }
        val (c1, c2) = computeCheckPair(body6) ?: ('A' to 'A')
        val body8 = "$body6$c1$c2"
        return "UC-${body8.substring(0, 4)}-${body8.substring(4, 8)}"
    }

    fun normalize(raw: String): String =
        raw.filter { it.isLetterOrDigit() }.uppercase()

    fun formatDisplay(raw: String): String {
        val clean = normalize(raw)
        if (clean.length == 10 && clean.startsWith("UC")) {
            return "UC-${clean.substring(2, 6)}-${clean.substring(6, 10)}"
        }
        return raw.trim().uppercase()
    }

    fun isValid(raw: String): Boolean {
        val clean = normalize(raw)
        if (clean.length != 10 || !clean.startsWith("UC")) return false
        val body = clean.substring(2)
        if (body.any { it !in ALPHABET }) return false
        val expected = computeCheckPair(body.substring(0, 6)) ?: return false
        return body[6] == expected.first && body[7] == expected.second
    }
}

/**
 * Normalizes decentralized room usernames into `@name#XXXX` handles so two users
 * sharing a nickname are always distinguishable without a central registry server.
 */
object RoomHandleCodec {
    fun sanitizeUsername(raw: String): String {
        val stripped = raw.trim().removePrefix("@")
        val filtered = buildString(stripped.length) {
            for (ch in stripped) {
                if (ch.isLetterOrDigit() || ch == '_' || ch == '.' || ch == '-') {
                    append(ch)
                } else if (ch.isWhitespace() && isNotEmpty() && last() != '_') {
                    append('_')
                }
            }
        }.trim('_', '.', '-')
        return filtered.take(20)
    }

    fun shortTag(pubkeyHex: String): String {
        val hex = pubkeyHex.filter { it.isLetterOrDigit() }
        return if (hex.length >= 4) hex.takeLast(4).uppercase() else ""
    }

    fun formatHandle(username: String, pubkeyHex: String): String {
        val clean = sanitizeUsername(username).ifBlank { "upchord" }
        val tag = shortTag(pubkeyHex)
        return if (tag.isNotEmpty()) "@$clean#$tag" else "@$clean"
    }

    fun sanitizeChatText(raw: String): String =
        raw.trim().replace(Regex("[\\r\\n]+"), " ").take(MAX_CHAT_MESSAGE_LENGTH)
}
