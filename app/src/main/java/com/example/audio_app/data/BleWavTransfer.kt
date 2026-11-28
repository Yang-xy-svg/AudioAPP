package com.example.audio_app.data

import com.example.audio_app.ble.RecorderBusyException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal suspend fun receiveBleWav(
    temporary: File,
    total: Long,
    canContinue: () -> Boolean,
    readChunk: suspend (Long) -> ByteArray,
    onProgress: (Long, Long) -> Unit,
) {
    RandomAccessFile(temporary, "rw").use { output ->
        if (output.length() > total) output.setLength(0)
        var received = output.length()
        output.seek(received)
        onProgress(received, total)
        while (received < total) {
            currentCoroutineContext().ensureActive()
            if (!canContinue()) throw RecorderBusyException()
            val chunk = readChunk(received)
            if (chunk.isEmpty() || received + chunk.size > total) {
                output.setLength(0)
                throw IOException("录音文件已变化，请重新同步")
            }
            output.write(chunk)
            received += chunk.size
            onProgress(received, total)
        }
        output.fd.sync()
        output.seek(0)
        val header = ByteArray(44)
        output.readFully(header)
        try {
            OpenMicProtocol.validateCompleteWav(header, total)
        } catch (error: IOException) {
            output.setLength(0)
            throw error
        }
    }
}
