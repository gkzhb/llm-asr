package org.llmasr.minimal.tts

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Foreground media playback, worker owned. No file, microphone or service. */
internal class MeloPlayback(private val audio: AudioManager?) {
    @Throws(IOException::class)
    fun play(samples: ShortArray?, check: MeloModelStore.Check) {
        if (samples == null || samples.isEmpty() || samples.size > MAX_SAMPLES)
            throw IOException("MeloTTS 音频超过上限或无有效输出。")
        check.run()
        val manager = audio ?: throw IOException("无法访问系统音频播放。")
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build()
        val focusLost = AtomicBoolean()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setAcceptsDelayedFocusGain(false).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (change != AudioManager.AUDIOFOCUS_GAIN) focusLost.set(true)
            }, Handler(Looper.getMainLooper())).build()
        if (manager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            throw IOException("无法获得音频焦点，朗读未开始。")
        try {
            val gate = MeloModelStore.Check {
                check.run()
                if (focusLost.get()) throw CancellationException("音频焦点已切换")
            }
            gate.run()
            playTrack(samples, attributes, gate)
        } finally {
            manager.abandonAudioFocusRequest(focus)
        }
    }

    private fun playTrack(samples: ShortArray, attributes: AudioAttributes, gate: MeloModelStore.Check) {
        val format = AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0 || minimum > RATE * java.lang.Short.BYTES) throw playbackFailure()
        val track = AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minimum, SAMPLES_PER_WRITE * 2 * java.lang.Short.BYTES))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        var started = false
        try {
            if (track.state != AudioTrack.STATE_INITIALIZED) throw playbackFailure()
            gate.run()
            track.play()
            started = true
            val deadline = SystemClock.elapsedRealtime() + 1000L * samples.size / RATE + 5000L
            var at = 0
            while (at < samples.size) {
                pollGate(gate, deadline)
                val count = minOf(SAMPLES_PER_WRITE, samples.size - at)
                val written = track.write(samples, at, count, AudioTrack.WRITE_NON_BLOCKING)
                if (written < 0 || written > count) throw playbackFailure()
                if (written == 0) SystemClock.sleep(10)
                at += written
            }
            // Queued data is not heard data: await the actual playback head.
            while (Integer.toUnsignedLong(track.playbackHeadPosition) < samples.size) {
                pollGate(gate, deadline)
                SystemClock.sleep(10)
            }
            gate.run()
        } finally {
            try {
                if (started) {
                    track.pause()
                    track.flush()
                }
            } finally {
                track.release()
            }
        }
    }

    private fun pollGate(gate: MeloModelStore.Check, deadline: Long) {
        gate.run()
        if (SystemClock.elapsedRealtime() >= deadline) throw playbackFailure()
    }
    private fun playbackFailure() = IOException("MeloTTS 音频播放未完成。")

    companion object {
        const val RATE = 44100
        const val MAX_SAMPLES = RATE * 30
        private const val SAMPLES_PER_WRITE = RATE / 50
    }
}
