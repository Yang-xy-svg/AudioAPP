package com.example.audio_app.ble

import com.example.audio_app.data.OpenMicProtocol

internal class BleDownloadQueue(files: List<BleRemoteFile>) {
    private val ordered = files.sortedWith(compareBy(OpenMicProtocol.oldestRecordingFirst) { it.name })

    fun next(priority: String?, isPending: (BleRemoteFile) -> Boolean): BleRemoteFile? =
        ordered.firstOrNull { it.name == priority && isPending(it) }
            ?: ordered.firstOrNull(isPending)

    fun shouldYield(current: String, priority: String?): Boolean =
        priority != null && current != priority && ordered.any { it.name == priority }
}
