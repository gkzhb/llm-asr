package org.llmasr.minimal.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.CancellationException

/** No Service and no retained recorder: the worker owns init/read/stop/release. */
class ForegroundRecorder {
    fun interface Progress { fun update(seconds: Double) }
    fun interface PcmSink { @Throws(IOException::class) fun accept(start: Int, pcm: ShortArray, count: Int) }
    companion object {
        @JvmStatic
        @Throws(IOException::class)
        @Suppress("NON_FINAL_MEMBER_IN_OBJECT")
        open fun capture(control: RecordingControl?, progress: Progress?): ByteArray = capture(control, progress, null)
        @JvmStatic
        @Throws(IOException::class)
        fun capture(control: RecordingControl?, progress: Progress?, startGate: RecordingControl.StartGate?): ByteArray {
            val pcm = PcmWave()
            return captureInto(control, progress, startGate, { _, chunk, count -> pcm.append(chunk, count) }, { pcm.finish() })
        }
        /** Same hardware owner and cap, without buffering an additional whole WAV. */
        @JvmStatic
        @Throws(IOException::class)
        fun captureLive(control: RecordingControl, progress: Progress, startGate: RecordingControl.StartGate, sink: PcmSink): Int =
            captureInto(control, progress, startGate, sink) { it }

        private fun <T> captureInto(control: RecordingControl?, progress: Progress?, startGate: RecordingControl.StartGate?,
            sink: PcmSink, finish: (Int) -> T): T {
            var recorder: AudioRecord? = null
            try {
                try {
                    try {
                        if (control!!.cancelled()) throw CancellationException("录音已取消")
                        val minimum = AudioRecord.getMinBufferSize(PcmWave.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                        if (minimum <= 0 || minimum > 1024 * 1024) throw IOException("设备不支持16kHz单声道PCM录音，请使用WAV文件")
                        recorder = AudioRecord(MediaRecorder.AudioSource.MIC, PcmWave.RATE, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, 6400))
                        if (recorder.state != AudioRecord.STATE_INITIALIZED || recorder.sampleRate != PcmWave.RATE)
                            throw IOException("麦克风初始化失败或采样率不支持，请关闭其他录音应用")
                        val backend = recorder
                        val hardwareStart = Runnable { backend.startRecording() }
                        val started = if (startGate == null) control.start(hardwareStart) else startGate.start(hardwareStart)
                        if (!started) throw CancellationException("录音已取消")
                        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("无法启动麦克风")
                        var samples = 0
                        val buffer = ShortArray(1600)
                        val start = SystemClock.elapsedRealtime()
                        var lastData = start
                        var lastUi = start
                        while (!control.stopped() && samples < PcmWave.MAX_SAMPLES) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - start > 35000) throw IOException("录音时间异常，已停止并丢弃")
                            val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                            if (count < 0) throw IOException("麦克风读取失败：" + count + "；请检查权限或其他录音应用")
                            if (count > 0) {
                                val admitted = minOf(count, PcmWave.MAX_SAMPLES - samples)
                                sink.accept(samples, buffer, admitted)
                                samples += admitted
                                lastData = now
                            }
                            else {
                                if (now - lastData > 3000) throw IOException("麦克风未返回音频，请检查系统麦克风开关")
                                SystemClock.sleep(10)
                            }
                            if (now - lastUi >= 100) { progress!!.update(samples / PcmWave.RATE.toDouble()); lastUi = now }
                        }
                        if (control.cancelled()) throw CancellationException("录音已取消，音频已丢弃")
                        val result = finish(samples)
                        control.captureEnded(samples == PcmWave.MAX_SAMPLES)
                        return result
                    } finally {
                        try {
                            if (recorder != null) {
                                try { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
                                catch (ignored: IllegalStateException) { /* Always release after an audio server error. */ }
                                finally { recorder.release() }
                            }
                        } finally { control!!.captureReleased() }
                    }
                } catch (denied: SecurityException) {
                    throw IOException("麦克风权限不可用，请重新授权后重试")
                }
            } finally { /* Preserve the original nested ownership boundary. */ }
        }
    }
}
