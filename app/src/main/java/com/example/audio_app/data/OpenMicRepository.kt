package com.example.audio_app.data

import android.content.Context
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import com.example.audio_app.ble.IndexedFileSelection
import com.example.audio_app.ble.OpenMicBleClient
import com.example.audio_app.ble.BleRemoteFile
import com.example.audio_app.ble.RecorderBusyException

class OpenMicRepository(context: Context) {
    private val transferMutex = Mutex()
    private val contentResolver = context.contentResolver
    private val networks = context.getSystemService(android.net.ConnectivityManager::class.java)

    private fun apNetwork(): android.net.Network? {
        val target = java.net.InetAddress.getByName("192.168.4.1")
        return networks.allNetworks.firstOrNull { network ->
            networks.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true &&
                networks.getLinkProperties(network)?.routes?.any { !it.isDefaultRoute && it.matches(target) } == true
        }
    }

    fun isApNetworkConnected(): Boolean = apNetwork() != null
    private val storagePreferences = context.getSharedPreferences("ble_file_storage", Context.MODE_PRIVATE)
    private val recordingsRoot = File(context.filesDir, "recordings").apply { mkdirs() }
    private var recordingsDir = storagePreferences.getString("device", null)?.let { File(recordingsRoot, it) } ?: recordingsRoot

    fun selectBleDevice(address: String) {
        val key = address.replace(":", "").uppercase()
        require(key.matches(Regex("[0-9A-F]{12}")))
        recordingsDir = File(recordingsRoot, key).apply { mkdirs() }
        storagePreferences.edit().putString("device", key).apply()
    }

    fun needsBleDownload(file: BleRemoteFile): Boolean {
        val local = fileFor(file.name)
        if (local.isFile && local.length() == file.size) return false
        return storagePreferences.getLong("deleted/${recordingsDir.name}/${file.name}", -1) != file.size
    }

    // FFF5 also reports busy for brief SD mutex contention while the recorder is idle.
    private suspend fun <T> readWhenIdle(canContinue: () -> Boolean, read: suspend () -> T): T {
        repeat(3) {
            if (!canContinue()) throw RecorderBusyException()
            try {
                return read()
            } catch (busy: RecorderBusyException) {
                if (!canContinue()) throw busy
                kotlinx.coroutines.delay(150)
            }
        }
        if (!canContinue()) throw RecorderBusyException()
        return read()
    }

    suspend fun fetchBleRecordings(client: OpenMicBleClient, canContinue: () -> Boolean = { true }): List<BleRemoteFile> {
        val files = mutableListOf<BleRemoteFile>()
        var cursor = ""
        var index = 0L
        while (true) {
            if (!canContinue()) throw RecorderBusyException()
            when (val entry = readWhenIdle(canContinue) { client.selectFile(index, cursor) }) {
                IndexedFileSelection.End -> break
                IndexedFileSelection.Skip -> Unit
                is IndexedFileSelection.File -> {
                    files += entry.recording
                    cursor = entry.recording.name
                }
            }
            index++
        }
        return files.distinctBy { it.name }.sortedByDescending { it.name }
    }

    suspend fun downloadBle(
        client: OpenMicBleClient,
        recording: BleRemoteFile,
        canContinue: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            ensureActive()
            if (!canContinue()) throw RecorderBusyException()
            require(OpenMicProtocol.isValidFileName(recording.name))
            val directory = recordingsDir
            val destination = File(directory, recording.name)
            recording.directoryIndex?.let { index ->
                val selected = readWhenIdle(canContinue) { client.selectFile(index, "") }
                if (selected != IndexedFileSelection.File(recording)) {
                    throw IOException("SD 卡录音列表已变化，请重新同步")
                }
            }
            val temporary = File(directory, "${recording.name}.${recording.size}.blepart")
            receiveBleWav(
                temporary,
                recording.size,
                canContinue,
                readChunk = { offset -> readWhenIdle(canContinue) { client.readFileChunk(recording, offset) } },
                onProgress = onProgress,
            )
            ensureActive()
            try {
                Os.rename(temporary.absolutePath, destination.absolutePath)
            } catch (error: ErrnoException) {
                throw IOException("无法保存蓝牙录音", error)
            }
            storagePreferences.edit().remove("deleted/${directory.name}/${recording.name}").apply()
            destination
        }
    }

    suspend fun fetchRecordings(baseUrl: String): List<Recording> = withContext(Dispatchers.IO) {
        val connection = open("/files", baseUrl)
        try {
            val stream = responseStream(connection)
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                val html = readAtMost(reader, MAX_LISTING_BYTES)
                OpenMicProtocol.parseFileList(html)
            }
        } finally {
            connection.disconnect()
        }
    }

    suspend fun download(
        baseUrl: String,
        recording: Recording,
        isPaused: () -> Boolean = { false },
        canContinue: () -> Boolean = { true },
        onProgress: (received: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        transferMutex.withLock {
            ensureActive()
            if (!canContinue()) throw RecorderBusyException()
            val encodedName = URLEncoder.encode(recording.name, Charsets.UTF_8.name())
            val path = "/files/download?name=$encodedName"
            val destination = File(recordingsDir, recording.name)
            val temporary = File(recordingsDir, "${recording.name}.part")
            try {
                var received = 0L
                var total = -1L
                val buffer = ByteArray(BUFFER_SIZE)
                var complete = false
                do {
                    while (isPaused()) {
                        if (!canContinue()) throw RecorderBusyException()
                        kotlinx.coroutines.delay(150)
                    }
                    ensureActive()
                    if (!canContinue()) throw RecorderBusyException()
                    val connection = open(path, baseUrl)
                    try {
                        if (received > 0) connection.setRequestProperty("Range", "bytes=$received-")
                        responseStream(connection).use { source ->
                            val append = connection.responseCode == HttpURLConnection.HTTP_PARTIAL
                            if (append) {
                                val range = connection.getHeaderField("Content-Range").orEmpty()
                                val match = Regex("""bytes (\d+)-(\d+)/(\d+)""").matchEntire(range)
                                val length = match?.groupValues?.get(3)?.toLongOrNull()
                                if (length == null || match.groupValues[1].toLongOrNull() != received ||
                                    match.groupValues[2].toLongOrNull() != length - 1 ||
                                    (total >= 0 && total != length)) throw IOException("录音文件已变化，请重新下载")
                                total = length
                            } else {
                                received = 0
                                total = connection.contentLengthLong
                            }
                            onProgress(received, total)
                            FileOutputStream(temporary, append).use { output ->
                                while (!isPaused()) {
                                    ensureActive()
                                    if (!canContinue()) throw RecorderBusyException()
                                    val count = source.read(buffer)
                                    if (count < 0) {
                                        if (total >= 0 && received != total) throw IOException("录音文件未下载完整")
                                        complete = true
                                        break
                                    }
                                    output.write(buffer, 0, count)
                                    received += count
                                    onProgress(received, total)
                                    if (total >= 0 && received == total) {
                                        complete = true
                                        break
                                    }
                                }
                                output.fd.sync()
                            }
                        }
                    } finally {
                        connection.disconnect()
                    }
                } while (!complete)
                ensureActive()
                val header = ByteArray(12)
                java.io.DataInputStream(temporary.inputStream()).use { it.readFully(header) }
                OpenMicProtocol.validateCompleteWav(header, received)
                if (destination.exists() && !destination.delete()) {
                    throw IOException("无法替换本地录音文件")
                }
                if (!temporary.renameTo(destination)) {
                    throw IOException("无法保存本地录音文件")
                }
                storagePreferences.edit().remove("deleted/${destination.parentFile!!.name}/${recording.name}").apply()
                File(destination.parentFile, "${recording.name}.${destination.length()}.blepart").delete()
                destination
            } catch (error: Throwable) {
                temporary.delete()
                throw error
            }
        }
    }

    fun fileFor(name: String): File {
        val current = File(recordingsDir, name)
        val legacy = File(recordingsRoot, name)
        return if (!current.exists() && legacy.isFile) legacy else current
    }

    suspend fun exportRecording(sourcePath: String, target: Uri) = withContext(Dispatchers.IO) {
        val source = File(sourcePath).canonicalFile
        val rootPath = recordingsRoot.canonicalPath + File.separator
        if (!source.path.startsWith(rootPath) || !OpenMicProtocol.isValidFileName(source.name) || !source.isFile) {
            throw IOException("找不到手机中的录音，请先下载")
        }
        source.inputStream().use { input ->
            val output = contentResolver.openOutputStream(target, "w") ?: throw IOException("无法打开保存位置")
            output.use { input.copyTo(it) }
        }
    }

    fun isCached(name: String): Boolean = fileFor(name).let { it.isFile && it.length() >= 44 }

    fun cachedRecordings(): List<Recording> {
        return (recordingsDir.listFiles().orEmpty().asList() +
            if (recordingsDir != recordingsRoot) recordingsRoot.listFiles().orEmpty().asList() else emptyList())
            .asSequence()
            .filter { it.isFile && OpenMicProtocol.isValidFileName(it.name) }
            .distinctBy { it.name }
            .sortedWith(
                compareByDescending<File> { it.name.substringBefore('-').substringBefore('_').toIntOrNull() ?: -1 }
                    .thenByDescending { it.name },
            )
            .map { Recording(it.name, formatByteCount(it.length())) }
            .toList()
    }

    fun deleteCached(name: String): Boolean {
        val file = fileFor(name)
        if (!file.exists()) return true
        val size = file.length()
        if (!file.delete()) return false
        storagePreferences.edit().putLong("deleted/${recordingsDir.name}/$name", size).apply()
        return true
    }

    private fun open(path: String, baseUrl: String): HttpURLConnection {
        val url = URL("$baseUrl$path")
        val connection = if (url.host == "192.168.4.1") {
            val network = apNetwork() ?: throw IOException("请先在手机 WiFi 设置中连接 OpenMic 热点，并保持连接（无需互联网）")
            network.openConnection(url)
        } else url.openConnection()
        return (connection as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("Accept", "text/html,audio/wav,*/*")
            setRequestProperty("User-Agent", "OpenMic-Android/1.0")
        }
    }

    private fun responseStream(connection: HttpURLConnection): java.io.InputStream {
        val code = connection.responseCode
        if (code !in 200..299) {
            val detail = connection.errorStream
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { readAtMost(it, 1024).trim() }
                .orEmpty()
            val message = when (code) {
                503 -> detail.ifBlank { "录音卡暂时不可用" }
                404 -> "设备上找不到这个录音"
                else -> "录音卡返回 HTTP $code"
            }
            throw IOException(message)
        }
        return connection.inputStream
    }

    private fun readAtMost(reader: java.io.Reader, limit: Int): String {
        val result = StringBuilder()
        val buffer = CharArray(4096)
        while (result.length < limit) {
            val count = reader.read(buffer, 0, minOf(buffer.size, limit - result.length))
            if (count < 0) break
            result.append(buffer, 0, count)
        }
        return result.toString()
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 6_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_LISTING_BYTES = 512 * 1024
        const val BUFFER_SIZE = 64 * 1024
    }
}
