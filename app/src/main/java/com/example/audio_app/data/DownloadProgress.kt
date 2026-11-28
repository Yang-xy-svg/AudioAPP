package com.example.audio_app.data

/** Samples only bytes received during the current attempt, including after resuming. */
internal class DownloadProgress {
    private var sampledAt: Long? = null
    private var sampledBytes = 0L

    fun sample(received: Long, total: Long, nowMs: Long): DownloadState? {
        val previousAt = sampledAt
        val elapsed = if (previousAt == null) 0L else nowMs - previousAt
        if (previousAt != null && elapsed < 250 && received != total) return null
        val rate = if (elapsed > 0) (received - sampledBytes).coerceAtLeast(0) * 1_000 / elapsed else 0L
        sampledAt = nowMs
        sampledBytes = received
        return DownloadState(received, total, rate)
    }
}
