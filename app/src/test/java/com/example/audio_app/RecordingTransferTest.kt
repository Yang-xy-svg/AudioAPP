package com.example.audio_app

import com.example.audio_app.ble.BleDownloadQueue
import com.example.audio_app.ble.BleRemoteFile
import com.example.audio_app.ble.RecorderBusyException
import com.example.audio_app.data.DownloadProgress
import com.example.audio_app.data.DownloadState
import com.example.audio_app.data.receiveBleWav
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RecordingTransferTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun newestUsesFirmwareSequenceIncludingUndatedFiles() {
        val older = BleRemoteFile("0009-.WAV", 128)
        val newer = BleRemoteFile("9999-20261124T230000.WAV", 128)
        val newest = BleRemoteFile("10000-20261124T230100.WAV", 128)
        val queue = BleDownloadQueue(listOf(newest, newer, older))
        assertEquals(newest, queue.next(null) { true })
        assertEquals(newer, queue.next(null) { it != newest })
        assertEquals(older, queue.next(null) { it == older })
    }

    @Test fun manualPriorityWinsAndCompletingItRestoresNewest() {
        val a = BleRemoteFile("0001-.WAV", 128)
        val b = BleRemoteFile("0002-.WAV", 128)
        val c = BleRemoteFile("0003-.WAV", 128)
        val queue = BleDownloadQueue(listOf(c, b, a))
        assertEquals(b, queue.next(b.name) { true })
        assertTrue(queue.shouldYield(b.name, c.name))
        assertEquals(c, queue.next(c.name) { true })
        assertFalse(queue.shouldYield(c.name, c.name))
        assertEquals(b, queue.next(null) { it != c })
    }

    @Test fun switchingToAnotherFilePreservesAndResumesExactPartialBytes() = runBlocking {
        val a = BleRemoteFile("0002-.WAV", 128)
        val b = BleRemoteFile("0001-.WAV", 128)
        val queue = BleDownloadQueue(listOf(b, a))
        val partialA = temporaryFolder.newFile("a.blepart")
        val partialB = temporaryFolder.newFile("b.blepart")
        val wavA = makeWave(a.size.toInt(), 17)
        val wavB = makeWave(b.size.toInt(), 31)
        var priority: String? = null

        assertEquals(a, queue.next(priority) { true })
        val interrupted = runCatching {
            receiveBleWav(
                partialA, a.size,
                canContinue = { !queue.shouldYield(a.name, priority) },
                readChunk = { offset -> wavA.copyOfRange(offset.toInt(), 64) },
                onProgress = { received, _ -> if (received == 64L) priority = b.name },
            )
        }.exceptionOrNull()
        assertTrue(interrupted is RecorderBusyException)
        assertArrayEquals(wavA.copyOf(64), partialA.readBytes())

        assertEquals(b, queue.next(priority) { true })
        receiveBleWav(partialB, b.size, { true }, { wavB }, { _, _ -> })
        assertArrayEquals(wavB, partialB.readBytes())

        priority = null
        assertEquals(a, queue.next(priority) { it != b })
        receiveBleWav(partialA, a.size, { true }, { offset ->
            assertEquals(64L, offset)
            wavA.copyOfRange(offset.toInt(), wavA.size)
        }, { _, _ -> })
        assertArrayEquals(wavA, partialA.readBytes())
    }

    @Test fun speedExcludesBytesFromPriorAttempts() {
        val progress = DownloadProgress()
        assertEquals(DownloadState(1_000, 4_000, 0), progress.sample(1_000, 4_000, 500))
        assertNull(progress.sample(1_200, 4_000, 600))
        assertEquals(DownloadState(1_500, 4_000, 2_000), progress.sample(1_500, 4_000, 750))
        assertEquals(DownloadState(4_000, 4_000, 10_000), progress.sample(4_000, 4_000, 1_000))
    }

    private fun makeWave(size: Int, sample: Byte): ByteArray =
        ByteArray(size) { sample }.also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(size - 8).put("WAVE".toByteArray())
        }
}
