package com.serdarkavri.upchord.playback.room

import kotlinx.serialization.Serializable
import java.security.SecureRandom

/** Hard cap on simultaneous room participants (1 Host + up to 4 Listeners). */
const val MAX_ROOM_MEMBERS = 5

/** Ephemeral Nostr event kind (20000..29999: relays forward without persisting). */
const val ROOM_NOSTR_KIND = 24242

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
    val isHost: Boolean,
    val lastSeenMs: Long,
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
    val errorKey: String? = null,
    val localDisplayName: String = "",
    val rustCryptoActive: Boolean = false,
) {
    val isActive: Boolean get() = role != RoomRole.NONE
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
)

@Serializable
internal data class WireMember(
    val pubkey: String,
    val name: String,
    val isHost: Boolean = false,
)

object RoomCodeCodec {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val rng = SecureRandom()

    fun generate(): String {
        val sb = StringBuilder(11)
        sb.append("UC-")
        repeat(4) { sb.append(ALPHABET[rng.nextInt(ALPHABET.length)]) }
        sb.append('-')
        repeat(4) { sb.append(ALPHABET[rng.nextInt(ALPHABET.length)]) }
        return sb.toString()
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

    fun isValid(raw: String): Boolean = normalize(raw).length >= 6
}
