package com.example.audio_app.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File

class AudioPlaybackController(
    context: Context,
    private val onStateChanged: (name: String?, isPlaying: Boolean) -> Unit,
    /** Position and duration of the current file, in milliseconds.
     *
     *  Reported when playback starts, when it is paused, after a seek, and then
     *  on a timer while it runs. A null name means nothing is loaded, and a
     *  duration of zero means the length is not known yet. */
    private val onProgress: (name: String?, positionMs: Int, durationMs: Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val progressHandler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var currentName: String? = null
    private var durationMs: Int = 0
    private var focusRequest: AudioFocusRequest? = null

    private val progressTick = object : Runnable {
        override fun run() {
            val active = player ?: return
            if (!active.isPlaying) return
            reportProgress()
            progressHandler.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            pause()
        }
    }

    fun play(file: File, name: String) {
        releasePlayer()
        if (!requestAudioFocus()) {
            onError("其他应用正在占用音频，暂时无法播放")
            return
        }

        currentName = name
        durationMs = 0
        onProgress(name, 0, 0)
        runCatching {
            MediaPlayer().apply {
                setAudioAttributes(attributes)
                setDataSource(file.absolutePath)
                setOnPreparedListener {
                    durationMs = it.duration.coerceAtLeast(0)
                    it.start()
                    onStateChanged(name, true)
                    reportProgress()
                    startProgressTimer()
                }
                setOnCompletionListener {
                    stopProgressTimer()
                    // Leave the thumb at the end rather than snapping back to
                    // zero, so the user can replay from anywhere.
                    onProgress(name, durationMs, durationMs)
                    onStateChanged(name, false)
                }
                setOnErrorListener { _, what, extra ->
                    onError("播放失败（$what/$extra）")
                    onStateChanged(name, false)
                    true
                }
                player = this
                prepareAsync()
            }
        }.onFailure {
            releasePlayer()
            abandonAudioFocus()
            currentName = null
            onProgress(null, 0, 0)
            onError("无法播放这个 WAV 文件")
            onStateChanged(null, false)
        }
    }

    fun toggle() {
        val activePlayer = player ?: return
        val name = currentName ?: return
        runCatching {
            if (activePlayer.isPlaying) {
                activePlayer.pause()
                abandonAudioFocus()
                stopProgressTimer()
                reportProgress()
                onStateChanged(name, false)
            } else if (requestAudioFocus()) {
                activePlayer.start()
                onStateChanged(name, true)
                reportProgress()
                startProgressTimer()
            }
        }.onFailure {
            onError("播放器状态异常，请重新点击播放")
            releasePlayer()
            onStateChanged(null, false)
        }
    }

    /** Jump to a fraction of the current file.
     *
     *  Seeking a paused player keeps it paused, which is what the slider needs:
     *  the user drags while stopped, then presses play. A duration of zero means
     *  the file is not prepared yet, so there is nothing to seek within. */
    fun seekTo(fraction: Float) {
        val activePlayer = player ?: return
        val name = currentName ?: return
        if (durationMs <= 0) return
        val target = (durationMs * fraction.coerceIn(0f, 1f)).toInt()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // SEEK_CLOSEST rather than the default, which may land on a
                // keyframe; PCM WAV has no reason to be coarse.
                activePlayer.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST)
            } else {
                @Suppress("DEPRECATION")
                activePlayer.seekTo(target)
            }
            // The seek is applied asynchronously, so report what was asked for
            // straight away and let the next tick correct any drift.
            onProgress(name, target, durationMs)
        }.onFailure {
            onError("无法跳转到该位置")
        }
    }

    fun pauseIfPlaying(name: String) {
        if (currentName == name && player?.isPlaying == true) {
            pause()
        }
    }

    fun stop() {
        releasePlayer()
        abandonAudioFocus()
        currentName = null
        onProgress(null, 0, 0)
        onStateChanged(null, false)
    }

    fun release() {
        releasePlayer()
        abandonAudioFocus()
        currentName = null
    }

    private fun pause() {
        val activePlayer = player ?: return
        if (activePlayer.isPlaying) {
            activePlayer.pause()
            stopProgressTimer()
            reportProgress()
            onStateChanged(currentName, false)
        }
        abandonAudioFocus()
    }

    private fun startProgressTimer() {
        progressHandler.removeCallbacks(progressTick)
        progressHandler.postDelayed(progressTick, PROGRESS_INTERVAL_MS)
    }

    private fun stopProgressTimer() {
        progressHandler.removeCallbacks(progressTick)
    }

    private fun reportProgress() {
        val active = player ?: return
        val name = currentName ?: return
        runCatching {
            val position = active.currentPosition.coerceAtLeast(0)
            val total = if (durationMs > 0) durationMs else active.duration.coerceAtLeast(0)
            onProgress(name, position, total)
        }
    }

    private fun releasePlayer() {
        stopProgressTimer()
        player?.runCatching {
            reset()
        }
        player?.release()
        player = null
        durationMs = 0
    }

    private fun requestAudioFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = focusRequest ?: AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN,
            )
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
                .also { focusRequest = it }
            audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let(audioManager::abandonAudioFocusRequest)
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        }
    }

    private companion object {
        /** Four updates a second is smooth enough for a slider and cheap enough
         *  to leave the main thread free. */
        const val PROGRESS_INTERVAL_MS = 250L
    }
}