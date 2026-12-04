package dev.flow.dictation

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Reads text aloud. With [natural] set it uses the gateway's natural voice and plays each WAV clip it returns.
 * When that fails (offline, quota used up, any error) or is not set, it reads with the phone's own voice:
 * no network, no cost. Starts the engine on first use. Text in Devanagari is read with a Hindi voice when
 * the phone has one.
 */
class Speaker(context: Context, private val natural: (suspend (String) -> ByteArray)? = null) {
    private class Request(val text: String, val onFail: () -> Unit, val onEnd: () -> Unit)

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var queued: Request? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var naturalJob: Job? = null

    /**
     * Speaks [text], replacing anything already being read. [onFail] runs when the phone has no voice to use
     * (no engine, or it could not start). [onEnd] runs when speech finishes, is stopped, or failed.
     */
    fun speak(text: String, onFail: () -> Unit = {}, onEnd: () -> Unit = {}) {
        val request = Request(text.trim(), onFail, onEnd)
        stopNatural()
        if (request.text.isEmpty()) { onEnd(); return }
        val fetch = natural
        if (fetch != null) speakNatural(request, fetch) else say(request)
    }

    /** Reads with the natural voice one clip at a time, the next clip loading while one plays. */
    private fun speakNatural(request: Request, fetch: suspend (String) -> ByteArray) {
        naturalJob = scope.launch {
            val chunks = SpeechChunks.split(request.text.take(MAX_NATURAL_CHARS))
            var index = 0
            try {
                var next = async(Dispatchers.IO) { runCatching { fetch(chunks[0]) } }
                while (index < chunks.size) {
                    val clip = next.await().getOrThrow()
                    val following = index + 1
                    if (following < chunks.size) next = async(Dispatchers.IO) { runCatching { fetch(chunks[following]) } }
                    play(clip)
                    index++
                }
            } catch (cancelled: CancellationException) {
                request.onEnd()
                throw cancelled
            } catch (_: Exception) {
                // Quota used up, offline or any error: the phone's voice reads the rest.
                say(Request(chunks.drop(index).joinToString(" "), request.onFail, request.onEnd))
                return@launch
            }
            request.onEnd()
        }
    }

    private suspend fun play(wav: ByteArray) {
        val file = File.createTempFile("speak", ".wav", app.cacheDir)
        try {
            withContext(Dispatchers.IO) { file.writeBytes(wav) }
            suspendCancellableCoroutine<Unit> { done ->
                val player = MediaPlayer()
                done.invokeOnCancellation { runCatching { player.release() } }
                try {
                    player.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    player.setDataSource(file.path)
                    player.setOnPreparedListener { it.start() }
                    player.setOnCompletionListener { player.release(); if (done.isActive) done.resume(Unit) }
                    player.setOnErrorListener { _, _, _ ->
                        player.release()
                        if (done.isActive) done.resumeWithException(IOException("playback failed"))
                        true
                    }
                    player.prepareAsync()
                } catch (error: Exception) {
                    player.release()
                    throw error
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun stopNatural() {
        naturalJob?.cancel()
        naturalJob = null
    }

    private fun say(request: Request) {
        if (request.text.isEmpty()) { request.onEnd(); return }
        val tts = engine
        when {
            tts != null && ready -> say(tts, request)
            tts != null -> queued = request // the engine is still starting
            else -> { queued = request; engine = create() }
        }
    }

    fun stop() {
        queued = null
        stopNatural()
        engine?.stop()
    }

    fun shutdown() {
        queued = null
        stopNatural()
        scope.coroutineContext[Job]?.cancel()
        engine?.shutdown()
        engine = null
        ready = false
    }

    private fun create(): TextToSpeech {
        var created: TextToSpeech? = null
        created = TextToSpeech(app) { status ->
            main.post {
                val waiting = queued
                queued = null
                if (status == TextToSpeech.SUCCESS) {
                    ready = true
                    val tts = engine
                    if (waiting != null && tts != null) say(tts, waiting)
                } else {
                    // No engine, or it refused to start: forget it so the next try starts a new one.
                    ready = false
                    created?.shutdown()
                    if (engine === created) engine = null
                    waiting?.let { it.onFail(); it.onEnd() }
                }
            }
        }
        return created
    }

    private fun say(tts: TextToSpeech, request: Request) {
        val hindi = Regex("[\\u0900-\\u097F]").containsMatchIn(request.text)
        val locale = if (hindi) Locale("hi", "IN") else Locale.getDefault()
        if (tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) tts.language = locale
        val id = "flow-${System.nanoTime()}"
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) { if (utteranceId == id) main.post(request.onEnd) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId == id) main.post { request.onFail(); request.onEnd() }
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == id) main.post(request.onEnd) }
        })
        val limit = TextToSpeech.getMaxSpeechInputLength() - 1
        if (tts.speak(request.text.take(limit), TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
            request.onFail()
            request.onEnd()
        }
    }

    private companion object {
        /** Longest text read with the natural voice in one go, so a stray paste cannot talk for minutes. */
        const val MAX_NATURAL_CHARS = 5000
    }
}
