package com.tinyasr.quickball

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures 16 kHz mono PCM16 from the microphone and delivers normalized float32 chunks in [-1, 1]
 * as required by tinyasr.
 */
class AudioRecorder {

    companion object {
        const val SAMPLE_RATE = 16_000
        // ~160 ms chunks for responsive live partials with low JNI overhead
        const val CHUNK_SAMPLES = 2_560
    }

    private val recording = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null

    fun isRecording(): Boolean = recording.get()

    @SuppressLint("MissingPermission")
    fun start(onChunk: (samples: FloatArray, count: Int) -> Unit): Boolean {
        if (recording.get()) return true

        val minBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) return false

        val bufferBytes = maxOf(minBytes * 2, CHUNK_SAMPLES * 2 * 4)
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        audioRecord = record
        recording.set(true)
        record.startRecording()

        val pcm16 = ShortArray(CHUNK_SAMPLES)
        val pcmF32 = FloatArray(CHUNK_SAMPLES)

        try {
            while (recording.get()) {
                val read = record.read(pcm16, 0, CHUNK_SAMPLES, AudioRecord.READ_BLOCKING)
                if (read > 0) {
                    for (i in 0 until read) {
                        pcmF32[i] = (pcm16[i] / 32768.0f).coerceIn(-1.0f, 1.0f)
                    }
                    onChunk(pcmF32.copyOf(read), read)
                } else if (read < 0) {
                    break
                }
            }
        } finally {
            stopInternal()
        }
        return true
    }

    fun stop() {
        recording.set(false)
    }

    private fun stopInternal() {
        recording.set(false)
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            runCatching { record.stop() }
            runCatching { record.release() }
        }
    }
}
