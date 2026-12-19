package com.serdarkavri.upchord

import com.serdarkavri.upchord.playback.audio.RustDsp
import com.serdarkavri.upchord.playback.room.ListenRoomManager
import com.serdarkavri.upchord.playback.room.MAX_CHAT_MESSAGE_LENGTH
import com.serdarkavri.upchord.playback.room.MAX_ROOM_MEMBERS
import com.serdarkavri.upchord.playback.room.RoomCodeCodec
import com.serdarkavri.upchord.playback.room.RoomHandleCodec
import com.serdarkavri.upchord.playback.room.SocialFriendCodeCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenRoomTest {

    @Test
    fun roomCodeGenerationAndNormalizationWork() {
        val code = RoomCodeCodec.generate()
        assertTrue(code.startsWith("UC-"))
        assertTrue(RoomCodeCodec.isValid(code))
        assertEquals(RoomCodeCodec.normalize(code), RoomCodeCodec.normalize(code.lowercase().replace("-", " ")))
        assertEquals(code, RoomCodeCodec.formatDisplay(code.lowercase().replace("-", "")))
        // Changing any single character must fail checksum validation
        val tampered = code.dropLast(1) + if (code.last() == 'A') 'B' else 'A'
        assertFalse(RoomCodeCodec.isValid(tampered))
        assertFalse(RoomCodeCodec.isValid("ABC"))
    }

    @Test
    fun memberCapEnforcesMaximumOfFiveParticipants() {
        assertEquals(5, MAX_ROOM_MEMBERS)
        assertTrue(ListenRoomManager.canAcceptNewMember(currentCount = 1, alreadyPresent = false))
        assertTrue(ListenRoomManager.canAcceptNewMember(currentCount = 4, alreadyPresent = false))
        assertFalse(ListenRoomManager.canAcceptNewMember(currentCount = 5, alreadyPresent = false))
        assertTrue(ListenRoomManager.canAcceptNewMember(currentCount = 5, alreadyPresent = true))
    }

    @Test
    fun handleCodecNormalizesUsernameAndFormatsDiscriminator() {
        assertEquals("serdar_tr", RoomHandleCodec.sanitizeUsername("  @serdar  tr!! "))
        assertEquals("4A9F", RoomHandleCodec.shortTag("0123456789abcdef4a9f"))
        assertEquals("@serdar#4A9F", RoomHandleCodec.formatHandle("@serdar", "0123456789abcdef4a9f"))
        assertEquals("@upchord", RoomHandleCodec.formatHandle("   ", ""))
    }

    @Test
    fun chatTextSanitizationTrimsNewlinesAndCapsLength() {
        assertEquals("selam nasılsın", RoomHandleCodec.sanitizeChatText("  selam\n\nnasılsın  "))
        val oversized = "a".repeat(MAX_CHAT_MESSAGE_LENGTH + 50)
        assertEquals(MAX_CHAT_MESSAGE_LENGTH, RoomHandleCodec.sanitizeChatText(oversized).length)
    }

    @Test
    fun syncPositionFallbackCompensatesTransitWhenPlaying() {
        val playingPos = RustDsp.roomComputeSyncPos(
            hostPosMs = 30_000L,
            isPlaying = true,
            hostSentMs = 1_000_000L,
            localNowMs = 1_000_600L,
            clockOffsetMs = 100L,
        )
        assertEquals(30_500L, playingPos)

        val pausedPos = RustDsp.roomComputeSyncPos(
            hostPosMs = 30_000L,
            isPlaying = false,
            hostSentMs = 1_000_000L,
            localNowMs = 1_005_000L,
            clockOffsetMs = 0L,
        )
        assertEquals(30_000L, pausedPos)
    }

    @Test
    fun socialFriendCodeRoundtripsAndRejectsInvalidInput() {
        val pub = "a".repeat(64)
        val encoded = SocialFriendCodeCodec.encode(pub, "@serdar")
        assertEquals("upchord:friend:$pub:serdar", encoded)
        val parsed = SocialFriendCodeCodec.parse(encoded)
        assertEquals(pub, parsed?.pubkey)
        assertEquals("serdar", parsed?.name)
        assertEquals(pub, SocialFriendCodeCodec.parse(pub)?.pubkey)
        assertEquals(null, SocialFriendCodeCodec.parse("invalid-code"))
    }
}
