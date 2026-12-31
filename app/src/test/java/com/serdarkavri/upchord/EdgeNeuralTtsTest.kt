package com.serdarkavri.upchord

import com.serdarkavri.upchord.playback.smart.EdgeNeuralTts
import org.junit.Assert.assertEquals
import org.junit.Test

/** Verifies Sec-MS-GEC v2 token generation matches Microsoft Edge Read Aloud v2 vectors. */
class EdgeNeuralTtsTest {

    @Test
    fun `sec ms gec v2 matches reference vectors`() {
        assertEquals(
            "52BC7A17B50DFEC9-28C4394775C8751CD2F6859C030C06DB1489ACAB3B3A7651831FC26895177ED6",
            EdgeNeuralTts.generateSecMsGecV2(0L),
        )
        assertEquals(
            "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
            EdgeNeuralTts.generateSecMsGecV2(1_700_000_000L),
        )
        assertEquals(
            "6D50DDDB91812C33-DD68EFB01898B0750C9797D51A5FF93471DFDAE6888A1039D532CBDCCE54545D",
            EdgeNeuralTts.generateSecMsGecV2(1_760_000_000L),
        )
        assertEquals(
            "3214606D85CFE277-76B11B4FB136A1D04BBE43F741F5ECA8156F775D977CF852CFE356EA36FA7859",
            EdgeNeuralTts.generateSecMsGecV2(1_798_700_000L),
        )
    }
}
