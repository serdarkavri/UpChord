package com.serdarkavri.upchord.playback.room

import kotlinx.serialization.Serializable

/** Regular Nostr event kind used for persistent ECDH-encrypted social events (follow/DM/invite). */
const val SOCIAL_NOSTR_KIND = 4424
const val SOCIAL_NOSTR_TAG = "upchord-social-v1"
const val MAX_DM_PER_PEER = 200
const val MAX_DM_LENGTH = 500

@Serializable
enum class FriendStatus {
    PENDING_OUTGOING,
    PENDING_INCOMING,
    ACCEPTED,
}

@Serializable
data class SocialFriend(
    val pubkey: String,
    val name: String,
    val handle: String,
    val status: FriendStatus,
    val addedAtMs: Long = 0L,
    val lastMessageAtMs: Long = 0L,
    val unreadCount: Int = 0,
)

@Serializable
data class DirectMessage(
    val id: String,
    val peerPubkey: String,
    val senderPubkey: String,
    val text: String,
    val roomInviteCode: String = "",
    val sentAtMs: Long,
    val isSelf: Boolean,
)

@Serializable
internal data class SocialSnapshot(
    val friends: List<SocialFriend> = emptyList(),
    val messages: List<DirectMessage> = emptyList(),
    val lastSyncSec: Long = 0L,
)

@Serializable
internal data class SocialWireMessage(
    val type: String, // "follow_req", "follow_acc", "dm", "room_invite"
    val name: String = "",
    val handle: String = "",
    val msgId: String = "",
    val text: String = "",
    val roomCode: String = "",
    val sentAtMs: Long = 0L,
)

data class SocialUiState(
    val friends: List<SocialFriend> = emptyList(),
    val messagesByPeer: Map<String, List<DirectMessage>> = emptyMap(),
    val activeChatPeer: String? = null,
    val myPubkey: String = "",
    val myFriendCode: String = "",
    val liveConnected: Boolean = false,
    val backgroundPushEnabled: Boolean = true,
) {
    val incomingRequests: List<SocialFriend>
        get() = friends.filter { it.status == FriendStatus.PENDING_INCOMING }
            .sortedByDescending { it.addedAtMs }

    val acceptedFriends: List<SocialFriend>
        get() = friends.filter { it.status == FriendStatus.ACCEPTED }
            .sortedByDescending { maxOf(it.lastMessageAtMs, it.addedAtMs) }

    val outgoingRequests: List<SocialFriend>
        get() = friends.filter { it.status == FriendStatus.PENDING_OUTGOING }
            .sortedByDescending { it.addedAtMs }

    val totalBadgeCount: Int
        get() = incomingRequests.size + friends.sumOf { it.unreadCount }
}

/**
 * Encodes & parses shareable UpChord Friend Codes: `upchord:friend:<64-hex-pubkey>:<username>`
 * or a plain 64-character hex public key.
 */
object SocialFriendCodeCodec {
    private const val PREFIX = "upchord:friend:"

    data class ParsedFriendCode(
        val pubkey: String,
        val name: String,
    )

    fun encode(pubkeyHex: String, username: String): String {
        val cleanPub = pubkeyHex.trim().lowercase()
        if (cleanPub.length != 64) return ""
        val cleanName = RoomHandleCodec.sanitizeUsername(username).ifBlank { "upchord" }
        return "$PREFIX$cleanPub:$cleanName"
    }

    fun parse(raw: String): ParsedFriendCode? {
        val trimmed = raw.trim()
        if (trimmed.startsWith(PREFIX, ignoreCase = true)) {
            val rest = trimmed.substring(PREFIX.length)
            val parts = rest.split(':', limit = 2)
            val pub = parts.getOrNull(0)?.trim()?.lowercase().orEmpty()
            if (!isValidPubkey(pub)) return null
            val name = RoomHandleCodec.sanitizeUsername(parts.getOrNull(1).orEmpty())
                .ifBlank { pub.take(8) }
            return ParsedFriendCode(pubkey = pub, name = name)
        }
        val hexOnly = trimmed.lowercase()
        if (isValidPubkey(hexOnly)) {
            return ParsedFriendCode(pubkey = hexOnly, name = hexOnly.take(8))
        }
        return null
    }

    fun isValidPubkey(hex: String): Boolean =
        hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }
}
