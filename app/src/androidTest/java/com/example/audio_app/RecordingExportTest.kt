package com.example.audio_app

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.audio_app.data.OpenMicRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RecordingExportTest {
    @Test
    fun writesExactRecordingBytesToAContentResolverDestination() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.filesDir, "recordings/export-test").apply { mkdirs() }
        val source = File(directory, "0100-.WAV")
        val destination = File.createTempFile("openmic-export", ".wav", context.cacheDir)
        val bytes = ByteArray(100_000) { it.toByte() }
        try {
            source.writeBytes(bytes)
            runBlocking {
                OpenMicRepository(context).exportRecording(source.absolutePath, Uri.fromFile(destination))
            }
            assertArrayEquals(bytes, destination.readBytes())
        } finally {
            source.delete()
            directory.delete()
            destination.delete()
        }
    }
}
