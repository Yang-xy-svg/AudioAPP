package com.example.audio_app

import com.example.audio_app.data.OpenMicProtocol
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RecordingIntegrityTest {
    private fun header(size: Long) = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt((size - 8).toInt()).put("WAVE".toByteArray()).array()

    @Test fun completeRecordingIsAccepted() {
        OpenMicProtocol.validateCompleteWav(header(1000), 1000)
    }
    @Test fun largeUnsignedSizeIsAccepted() {
        OpenMicProtocol.validateCompleteWav(header(0xf0000000L), 0xf0000000L)
    }
    @Test(expected = IOException::class) fun interruptedWifiBodyIsRejected() {
        OpenMicProtocol.validateCompleteWav(header(1000), 900)
    }
    @Test(expected = IOException::class) fun extraBytesAreRejected() {
        OpenMicProtocol.validateCompleteWav(header(1000), 1100)
    }
    @Test(expected = IOException::class) fun htmlErrorBodyIsRejected() {
        OpenMicProtocol.validateCompleteWav("<html>error</html>".toByteArray(), 1000)
    }
}
