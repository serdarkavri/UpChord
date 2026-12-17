package com.serdarkavri.upchord

import com.serdarkavri.upchord.playback.audio.RustDsp
import com.serdarkavri.upchord.playback.room.ListenRoomManager
import com.serdarkavri.upchord.playback.room.MAX_ROOM_MEMBERS
import com.serdarkavri.upchord.playback.room.RoomCodeCodec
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
}
