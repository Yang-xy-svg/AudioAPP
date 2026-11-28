package com.example.audio_app

import com.example.audio_app.ble.BleFileProtocol
import com.example.audio_app.ble.BleRemoteFile
import com.example.audio_app.ble.IndexedFileSelection
import com.example.audio_app.ble.RecorderFileProtocol
import com.example.audio_app.ble.RecorderBusyException
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class BleFileProtocolTest {
    private fun packet(data: ByteArray, id: Int = 513, offset: Long = 480, total: Long = 1200): ByteArray =
        ByteBuffer.allocate(15 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0).putShort(id.toShort()).putInt(offset.toInt()).putInt(total.toInt())
            .putInt(CRC32().apply { update(data) }.value.toInt()).put(data).array()

    @Test fun requestCarriesResumeOffsetAndSequence() {
        val bytes = BleFileProtocol.request(2, 513, 0xf0123456L, "0001-.WAV")
        assertArrayEquals(byteArrayOf(2, 1, 2, 0x56, 0x34, 0x12, 0xf0.toByte()), bytes.copyOfRange(0, 7))
        assertEquals("0001-.WAV", bytes.copyOfRange(7, bytes.size).toString(Charsets.US_ASCII))
    }
    @Test fun parsesBinaryChunkIncludingZeroBytes() {
        val data = ByteArray(480) { it.toByte() }
        val result = BleFileProtocol.parse(packet(data), 513)
        assertEquals(480L, result.offset)
        assertEquals(1200L, result.total)
        assertArrayEquals(data, result.data)
    }
    @Test fun pendingResponseCanBePolled() {
        assertEquals(6, BleFileProtocol.parse(byteArrayOf(6, 1, 2), 513).status)
    }
    @Test(expected = IOException::class) fun rejectsCorruption() {
        val bytes = packet(byteArrayOf(1, 2, 3)); bytes[16] = 99
        BleFileProtocol.parse(bytes, 513)
    }
    @Test(expected = IOException::class) fun rejectsStaleResponse() {
        BleFileProtocol.parse(packet(byteArrayOf(1)), 514)
    }
    @Test(expected = IOException::class) fun rejectsTruncatedResponse() {
        BleFileProtocol.parse(byteArrayOf(0, 1, 2), 513)
    }
    @Test(expected = RecorderBusyException::class) fun recordingPausesTransfer() {
        BleFileProtocol.parse(byteArrayOf(2, 1, 2), 513)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsTraversal() {
        BleFileProtocol.request(2, 1, 0, "../0001-.WAV")
    }

    @Test fun recorderRequestsUseFiveBytesAndUnsignedArgument() {
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 0), RecorderFileProtocol.request(1, 0))
        assertArrayEquals(
            byteArrayOf(2, 0x56, 0x34, 0x12, 0xf0.toByte()),
            RecorderFileProtocol.request(2, 0xf0123456L),
        )
    }

    @Test fun recorderSelectionUsesDirectoryIndexAndFileIdentity() {
        val name = "0042_20261124T180102.WAV"
        val bytes = ByteBuffer.allocate(5 + name.length).order(ByteOrder.LITTLE_ENDIAN)
            .put(0).putInt(0xf0000000L.toInt()).put(name.toByteArray(Charsets.US_ASCII)).array()
        assertEquals(
            IndexedFileSelection.File(BleRemoteFile(name, 0xf0000000L, 2)),
            RecorderFileProtocol.parseSelection(bytes, 2),
        )
        assertEquals(IndexedFileSelection.Skip, RecorderFileProtocol.parseSelection(byteArrayOf(4), 3))
        assertEquals(IndexedFileSelection.End, RecorderFileProtocol.parseSelection(byteArrayOf(1), 4))
    }

    @Test fun recorderChunkPreservesAllWavBytes() {
        val payload = ByteArray(479) { it.toByte() }
        assertArrayEquals(payload, RecorderFileProtocol.parseChunk(byteArrayOf(0) + payload))
    }

    @Test(expected = RecorderBusyException::class) fun recorderBusyPausesFileRead() {
        RecorderFileProtocol.parseChunk(byteArrayOf(2))
    }

    @Test(expected = IOException::class) fun recorderRejectsEmptyChunk() {
        RecorderFileProtocol.parseChunk(byteArrayOf(0))
    }
}
