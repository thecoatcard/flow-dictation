package dev.flow.dictation

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 16 kHz mono PCM16, roughly 100 ms per chunk. Tracks are released on stop.
 * When the system takes the microphone away for a moment (another app, a call, the audio server restarting)
 * the recorder reopens it by itself a few times before giving up, so a short drop does not end the dictation.
 */
class MicRecorder {
    companion object {
        /** Consecutive failed reads or reopen attempts before the dictation is given up. */
        const val MAX_RECOVERIES = 5
        private val SOURCES = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
    }

    @Volatile private var record: AudioRecord? = null
    private var worker: Job? = null
    @Volatile private var running = false
    private val recordLock = Any()

    /** Opens and starts a recorder, trying each audio source in turn. Returns null when none can start. */
    @Suppress("MissingPermission") // FlowBubbleService checks RECORD_AUDIO immediately before start.
    private fun open(): AudioRecord? {
        val minimum = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) return null
        for (source in SOURCES) {
            val candidate = try {
                AudioRecord(source, 16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum * 2, 6_400))
            } catch (_: Exception) { continue }
            if (candidate.state != AudioRecord.STATE_INITIALIZED) { candidate.release(); continue }
            try {
                candidate.startRecording()
                if (candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING) return candidate
            } catch (_: Exception) { /* try the next source */ }
            candidate.release()
        }
        return null
    }

    fun start(scope: CoroutineScope, onChunk: (ByteArray, Int) -> Unit, onError: () -> Unit) {
        check(record == null) { "Microphone is already active." }
        val first = checkNotNull(open()) { "Could not open microphone." }
        synchronized(recordLock) {
            record = first
            running = true
        }
        worker = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(3_200)
            var current: AudioRecord? = first
            var failures = 0
            var pendingByte: Byte? = null
            try {
                while (running) {
                    val live = current
                    val count = if (live == null) -1 else live.read(chunk, 0, chunk.size)
                    if (count > 0) {
                        failures = 0
                        // AudioRecord can return a partial byte count. Preserve a trailing low/high byte across
                        // reads so every emitted frame remains aligned to a complete PCM16 sample.
                        val carry = pendingByte
                        val total = count + if (carry == null) 0 else 1
                        val aligned = total and 1.inv()
                        if (aligned > 0) {
                            if (carry == null && aligned == count) {
                                onChunk(chunk, aligned)
                            } else {
                                val frame = ByteArray(aligned)
                                var offset = 0
                                if (carry != null) frame[offset++] = carry
                                val copied = minOf(count, aligned - offset)
                                System.arraycopy(chunk, 0, frame, offset, copied)
                                onChunk(frame, aligned)
                            }
                        }
                        pendingByte = if (total != aligned) chunk[count - 1] else null
                    } else if (count < 0 && running) {
                        // The microphone was taken away. Reopen it instead of ending the dictation.
                        if (++failures > MAX_RECOVERIES) throw IllegalStateException("Microphone disconnected.")
                        if (live != null && detach(live)) release(live)
                        current = null
                        delay(150L * failures)
                        if (!running) return@launch
                        val next = open()
                        if (next != null) {
                            val installed = synchronized(recordLock) {
                                if (!running) false else { record = next; true }
                            }
                            if (installed) current = next else { release(next); return@launch }
                        }
                    } else if (count == 0) {
                        delay(10)
                    }
                }
            } catch (_: Exception) {
                if (running) scope.launch(Dispatchers.Main) { onError() }
            } finally { running = false }
        }
    }

    suspend fun stop() {
        val recorder = synchronized(recordLock) {
            running = false
            record.also { record = null }
        }
        withContext(Dispatchers.IO) {
            recorder?.let { runCatching { it.stop() } }
            worker?.join()
            worker = null
            recorder?.release()
        }
    }

    /** Takes ownership of a recorder only if it is still the active one. */
    private fun detach(candidate: AudioRecord): Boolean = synchronized(recordLock) {
        if (record !== candidate) false else { record = null; true }
    }

    private fun release(recorder: AudioRecord) {
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
    }
}
