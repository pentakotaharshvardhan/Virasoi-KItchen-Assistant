package com.example.ai_assistant_frontend

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.view.WindowManager
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : FlutterActivity() {
    private val channelName = "com.example.ai_assistant_frontend/live_audio"
    private val playbackExecutor = Executors.newSingleThreadExecutor()
    private val playbackGeneration = AtomicInteger()
    private val queuedChunks = AtomicInteger()
    private val maxQueuedChunks = 64
    @Volatile private var audioTrack: AudioTrack? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channelName)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "startAudioSession" -> {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        audioManager.isSpeakerphoneOn = true
                        result.success(null)
                    }
                    "playPcm" -> {
                        val pcm = call.argument<ByteArray>("bytes")
                        if (pcm == null || pcm.isEmpty()) {
                            result.error("invalid_pcm", "PCM audio data is missing.", null)
                        } else {
                            enqueuePcm(pcm)
                            result.success(null)
                        }
                    }
                    "flushPlayback" -> {
                        flushAudioTrack()
                        result.success(null)
                    }
                    "stopAudioSession" -> {
                        playbackGeneration.incrementAndGet()
                        playbackExecutor.execute {
                            audioTrack?.release()
                            audioTrack = null
                            audioManager.isSpeakerphoneOn = false
                            audioManager.mode = AudioManager.MODE_NORMAL
                            runOnUiThread { result.success(null) }
                        }
                    }
                    "setKeepScreenOn" -> {
                        val enabled = call.argument<Boolean>("enabled") ?: false
                        runOnUiThread {
                            if (enabled) {
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            } else {
                                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                            result.success(null)
                        }
                    }
                    else -> result.notImplemented()
                }
            }
    }

    private val audioManager: AudioManager
        get() = getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun enqueuePcm(pcm: ByteArray) {
        val generation = playbackGeneration.get()
        if (queuedChunks.incrementAndGet() > maxQueuedChunks) {
            queuedChunks.decrementAndGet()
            android.util.Log.w("LiveAudio", "Dropping PCM chunk to avoid stale playback backlog")
            return
        }
        playbackExecutor.execute {
            try {
                if (generation != playbackGeneration.get()) return@execute
                val track = audioTrack ?: createAudioTrack().also { audioTrack = it }
                if (generation != playbackGeneration.get()) return@execute
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                var offset = 0
                while (offset < pcm.size && generation == playbackGeneration.get()) {
                    val written = track.write(
                        pcm,
                        offset,
                        minOf(2048, pcm.size - offset),
                        AudioTrack.WRITE_BLOCKING
                    )
                    if (written < 0) throw IllegalStateException("AudioTrack write failed: $written")
                    offset += written
                }
            } catch (error: Exception) {
                android.util.Log.e("LiveAudio", "PCM playback failed", error)
            } finally {
                queuedChunks.updateAndGet { current -> if (current > 0) current - 1 else 0 }
            }
        }
    }

    private fun createAudioTrack(): AudioTrack {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(24000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val bufferSize = maxOf(
            AudioTrack.getMinBufferSize(
                24000,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ) * 4,
            32768
        )
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun flushAudioTrack() {
        playbackGeneration.incrementAndGet()
        queuedChunks.set(0)
        audioTrack?.let { track ->
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.pause()
                track.flush()
                track.play()
            }
        }
    }
}
