package dev.flow.dictation

import android.Manifest
import android.animation.LayoutTransition
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.sqrt

/** Non-focusable floating control; the user's normal keyboard stays selected. */
class FlowBubbleService : Service() {
    companion object {
        /** Backlog frame size and spacing: about 160 KB/s, under the gateway's 256 KiB/s and 50 frames/s limits. */
        const val FLUSH_FRAME_BYTES = 8_000
        const val FLUSH_GAP_MS = 50L
        const val ACTION_STOP = "dev.flow.dictation.STOP_BUBBLE"
        @Volatile var active: FlowBubbleService? = null
            private set

        /** Starts the bubble when the user wants it on and the permissions are in place. Safe to call often. */
        fun ensureRunning(context: Context) {
            if (active != null || !FlowSettings(context).bubbleEnabled) return
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
                !Settings.canDrawOverlays(context)) return
            try { context.startForegroundService(Intent(context, FlowBubbleService::class.java)) }
            catch (_: Exception) { /* the system refused a background start; the next event retries */ }
        }

        /** The only way the bubble stays off: an explicit stop from the user. */
        fun stopByUser(context: Context) {
            FlowSettings(context).bubbleEnabled = false
            context.stopService(Intent(context, FlowBubbleService::class.java))
        }
    }

    private val SURFACE get() = getColor(R.color.ds_popover)
    private val ACCENT get() = getColor(R.color.ds_primary)
    private val EDGE get() = getColor(R.color.ds_border)
    private val RED get() = getColor(R.color.ds_error_text)

    private enum class State { IDLE, CONNECTING, LISTENING, PROCESSING }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings by lazy { FlowSettings(this) }
    private val windows by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
    private val handler = Handler(Looper.getMainLooper())
    private val fade = Runnable { if (state == State.IDLE) restingLook() }
    private var bubble: LinearLayout? = null
    private var icon: ImageView? = null
    private var label: TextView? = null
    private var wave: WaveformView? = null
    private var cancelButton: ImageView? = null
    private var dockedRight = true
    private val updateCheck = object : Runnable {
        override fun run() {
            scope.launch { checkForUpdate() }
            handler.postDelayed(this, 24 * 60 * 60 * 1000L) // once a day, no wake locks
        }
    }
    /** Wakes the free-tier backend now and every 10 minutes while Flow runs. Failures are ignored. */
    private val warmUp = object : Runnable {
        override fun run() {
            pingBackend()
            handler.postDelayed(this, 10 * 60 * 1000L)
        }
    }
    private fun pingBackend() {
        settings.gatewayCredentials()?.let { BackendWarmer.ping(it.baseUrl) }
    }
    @Volatile private var meter = SpeechMeter()
    private var reminderCardOpen = false
    private fun memory() = MemoryStore.get(this)
    private fun pendingReminders() = Memory.dueReminders(memory().get(), System.currentTimeMillis())

    /** The mic at rest: red with the count while reminders are waiting, otherwise the normal quiet mic. */
    private fun restingLook() {
        val waiting = pendingReminders().size
        if (waiting > 0) {
            label?.text = if (waiting > 1) waiting.toString() else ""
            label?.visibility = if (waiting > 1) View.VISIBLE else View.GONE
            icon?.setImageResource(R.drawable.ic_bell)
            icon?.setColorFilter(RED)
            (bubble?.background as? GradientDrawable)?.setStroke(2.dp, RED)
            bubble?.animate()?.alpha(1f)?.setDuration(240)?.start()
        } else {
            label?.visibility = View.GONE
            val typing = FlowAccessibilityService.active?.hasEligibleField() == true
            bubble?.animate()?.alpha(if (typing) 0.82f else 0.55f)?.setDuration(240)?.start()
            icon?.setImageResource(R.drawable.ic_mic)
            icon?.setColorFilter(ACCENT)
            (bubble?.background as? GradientDrawable)?.setStroke(2.dp, EDGE)
        }
    }

    /** Reminders came due, or were cleared, snoozed or deleted: update the mic, the card and the notification. */
    fun onRemindersChanged(openCard: Boolean = false) {
        handler.post {
            if (state == State.IDLE) restingLook()
            if (pendingReminders().isEmpty()) {
                ReminderScheduler.clearNotification(this)
                if (reminderCardOpen) answerCard?.dismiss(animated = true)
                reminderCardOpen = false
            } else if (openCard || reminderCardOpen) {
                showReminderQueue()
            }
        }
    }

    /** Shows the reminder at the front of the queue; clearing it shows the next, and the mic goes back to normal at the end. */
    private fun showReminderQueue() {
        val due = pendingReminders()
        if (due.isEmpty()) { reminderCardOpen = false; return }
        val first = due[0]
        reminderCardOpen = true
        answerCard().showReminder(
            first.text, Memory.formatWhen(first.fireAt, System.currentTimeMillis()), due.size,
            onDone = { change { Memory.clearReminder(it, first.id, System.currentTimeMillis()) } },
            onSnooze = { change { Memory.snoozeReminder(it, first.id, System.currentTimeMillis(), 10) } },
        )
    }

    private fun change(edit: (MemoryData) -> MemoryData) {
        memory().set(edit(memory().get()))
        ReminderScheduler.schedule(this)
        onRemindersChanged(openCard = true)
    }

    private var speaker: Speaker? = null
    private var answerCard: AnswerCard? = null
    // Natural voice from the gateway. A signed-out session or any failure falls back to the phone's voice.
    private fun speaker() = speaker ?: Speaker(this) { text ->
        val credentials = settings.gatewayCredentials() ?: throw java.io.IOException("Signed out")
        GeminiEditor(credentials).speakAudio(text)
    }.also { speaker = it }
    private fun answerCard() = answerCard ?: AnswerCard(this, windows, speaker()) { bubbleRect() }.also { answerCard = it }

    /** The floating mic's rectangle on screen, which the answer card grows out of. */
    private fun bubbleRect(): android.graphics.Rect? = bubble?.takeIf { it.isAttachedToWindow }?.let { view ->
        val at = IntArray(2).also { view.getLocationOnScreen(it) }
        android.graphics.Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }
    private val audioBytes = java.util.concurrent.atomic.AtomicLong()
    private val audioLock = Any()
    private val recording = PcmBuffer()
    private var sentUpTo = 0
    @Volatile private var readyForAudio = false
    private var params: WindowManager.LayoutParams? = null
    private var state = State.IDLE
    private var session: GeminiLiveTranscriber? = null
    private var recorder: MicRecorder? = null
    private var startJob: Job? = null
    private var finishJob: Job? = null
    private var limitJob: Job? = null
    private var target: FlowAccessibilityService.Target? = null
    private var holdMode = false
    private var askOnly = false // no text field was focused when listening began: what is said is an Ask
    private var cued = false // the start chime played, so the stop chime should too
    private var lastTarget: FlowAccessibilityService.Target? = null
    private var lastInserted = ""
    private var lastInsertedAt = 0L
    var lastText: String = ""
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active = this
        FlowTileService.update(this)
        createNotificationChannel()
        val notification = notification("Voice dictation is ready")
        try {
            promote(micActive = false, notification)
            if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
            createBubble()
            refreshVisibility()
            handler.post { restingLook() }
            ReminderScheduler.schedule(this)
            handler.postDelayed(updateCheck, 60_000)
            handler.post(warmUp)
        } catch (_: SecurityException) { stopSelf() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            FlowSettings(this).bubbleEnabled = false
            stopSelf()
        }
        // If the system kills the process, it brings the service back; only an explicit stop ends it.
        return START_STICKY
    }

    /**
     * Android 14+ refuses to start a microphone foreground service from the background (after a reboot or
     * a restart), so idle uses the special-use type and microphone is added only while the user is dictating.
     */
    private fun promote(micActive: Boolean, notification: Notification = notification("Voice dictation is ready")) {
        try {
            when {
                Build.VERSION.SDK_INT >= 34 -> startForeground(7, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                        if (micActive) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
                Build.VERSION.SDK_INT >= 29 -> startForeground(7, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                else -> startForeground(7, notification)
            }
        } catch (_: Exception) { /* keep the current type; recording is still allowed while the overlay is visible */ }
    }

    /** Looks for a newer release; on Wi-Fi it downloads and verifies it so installing is one tap. */
    private suspend fun checkForUpdate() {
        try {
            val info = Updater.check(this) ?: return
            settings.lastUpdateCheck = System.currentTimeMillis()
            if (settings.readyUpdate != info.version || !Updater.readyFile(this, info.version).exists()) {
                if (!isUnmetered()) return // wait for Wi-Fi rather than spend mobile data
                Updater.download(this, info)
                settings.readyUpdate = info.version
            }
            promote(micActive = state != State.IDLE) // refreshes the foreground notification, now showing the update
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) { /* offline or rate limited: try again tomorrow */ }
    }

    private fun isUnmetered(): Boolean {
        val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        return manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }

    override fun onDestroy() {
        handler.removeCallbacks(updateCheck)
        handler.removeCallbacks(warmUp)
        handler.removeCallbacks(fade)
        cancelActive()
        answerCard?.dismiss()
        speaker?.shutdown()
        bubble?.let { runCatching { windows.removeView(it) } }
        bubble = null
        scope.cancel()
        if (active === this) active = null
        FlowTileService.update(this)
        super.onDestroy()
    }

    /** The mic is always on screen while Flow runs; it is only a little fainter when there is no text field to dictate into. */
    fun refreshVisibility() {
        pingBackend() // the bubble is back on screen, the user may dictate soon
        applyState()
        if (state == State.IDLE && label?.visibility != View.VISIBLE) restingLook()
        bubble?.visibility = View.VISIBLE
        if (state == State.IDLE) scheduleFade()
    }

    /** Puts the bubble back at its default spot (right edge, middle of the screen). */
    fun resetPosition() {
        val p = params ?: return
        settings.bubblePosition = null
        dockedRight = true
        p.x = resources.displayMetrics.widthPixels - 72.dp
        p.y = resources.displayMetrics.heightPixels / 2
        bubble?.let { windows.updateViewLayout(it, p) }
    }

    private fun createBubble() {
        val view = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            setPadding(9.dp, 9.dp, 9.dp, 9.dp)
            background = GradientDrawable().apply {
                setColor(SURFACE)
                cornerRadius = 28.dp.toFloat()
                setStroke(2.dp, EDGE)
            }
            elevation = 18.dp.toFloat()
            layoutTransition = LayoutTransition()
            contentDescription = "Flow. Tap to dictate, hold to talk, drag to move."
        }
        cancelButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_cancel)
            setColorFilter(getColor(R.color.ds_muted_foreground))
            setPadding(5.dp, 5.dp, 5.dp, 5.dp)
            contentDescription = "Cancel dictation"
            visibility = View.GONE
            setOnClickListener { cancelActive(); showStatus("Cancelled") }
        }
        view.addView(cancelButton, LinearLayout.LayoutParams(30.dp, 30.dp))
        wave = WaveformView(this).apply { visibility = View.GONE }
        view.addView(wave, LinearLayout.LayoutParams(84.dp, 26.dp).apply { setMargins(8.dp, 0, 8.dp, 0) })
        icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(ACCENT)
            contentDescription = null
        }
        view.addView(icon, LinearLayout.LayoutParams(22.dp, 22.dp))
        label = TextView(this).apply {
            setTextColor(getColor(R.color.ds_foreground))
            textSize = 13.5f
            visibility = View.GONE
            setPadding(10.dp, 0, 2.dp, 0)
        }
        view.addView(label)
        val width = resources.displayMetrics.widthPixels
        val height = resources.displayMetrics.heightPixels
        val saved = settings.bubblePosition
        val position = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = saved?.first ?: (width - 72.dp)
            y = saved?.second ?: (height / 2)
        }
        bubble = view
        params = position
        dockedRight = position.x > width / 2
        // The pill grows when listening; keep it on screen and on its docked side.
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val p = params ?: return@addOnLayoutChangeListener
            val max = resources.displayMetrics.widthPixels - v.width - 4.dp
            val wanted = if (dockedRight) max else minOf(p.x, max).coerceAtLeast(0)
            if (wanted != p.x) v.post { if (bubble === v) { p.x = wanted; windows.updateViewLayout(v, p) } }
        }
        view.setOnTouchListener(BubbleTouch())
        windows.addView(view, position)
    }

    private inner class BubbleTouch : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@FlowBubbleService).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var originalX = 0
        private var originalY = 0
        private var moved = false
        private var held = false
        private val hold = Runnable {
            if (!moved && state == State.IDLE) {
                held = true
                holdMode = true
                startDictation()
            }
        }

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val p = params ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().alpha(1f).setDuration(120).start()
                    downX = event.rawX
                    downY = event.rawY
                    originalX = p.x
                    originalY = p.y
                    moved = false
                    held = false
                    handler.postDelayed(hold, 350)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                        moved = true
                        handler.removeCallbacks(hold)
                    }
                    if (moved) {
                        p.x = (originalX + dx.toInt()).coerceIn(0, resources.displayMetrics.widthPixels - 44.dp)
                        p.y = (originalY + dy.toInt()).coerceIn(0, resources.displayMetrics.heightPixels - 64.dp)
                        windows.updateViewLayout(view, p)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(hold)
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        if (held) { cancelActive(); showStatus("Cancelled") }
                        scheduleFade()
                        return true
                    }
                    if (moved) {
                        dockedRight = p.x + view.width / 2 >= resources.displayMetrics.widthPixels / 2
                        p.x = if (dockedRight) resources.displayMetrics.widthPixels - view.width - 4.dp else 4.dp
                        windows.updateViewLayout(view, p)
                        settings.bubblePosition = p.x to p.y
                    } else if (held) {
                        holdMode = false
                        if (state == State.LISTENING || state == State.CONNECTING) finishDictation()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) onBubbleTap()
                    scheduleFade()
                    return true
                }
            }
            return false
        }
    }

    private fun onBubbleTap() {
        when (state) {
            State.IDLE -> if (pendingReminders().isNotEmpty()) showReminderQueue() else startDictation()
            State.CONNECTING -> finishDictation()
            State.LISTENING -> finishDictation()
            State.PROCESSING -> { cancelActive(); showStatus("Cancelled") }
        }
    }

    /** Signed out: no dictation. Say why and open the sign-in screen (the overlay permission allows this). */
    private fun requireSignIn() {
        showStatus("Sign in to continue")
        try { SignInActivity.launch(this) } catch (_: Exception) { /* the label still tells the user */ }
    }

    private fun startDictation() {
        // With no usable text field (the home screen, a password box, or text access switched off) Flow still listens,
        // and whatever is said is something to ask: a question, a note to remember, or a reminder.
        val focused = try { FlowAccessibilityService.active?.capture() } catch (_: IllegalStateException) { null }
        val credentials = settings.gatewayCredentials()
        if (credentials == null) { requireSignIn(); return }
        BackendWarmer.ping(credentials.baseUrl)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showStatus("Allow microphone in Flow")
            return
        }
        if (!isOnline()) { showStatus("No internet · try again later"); return }
        target = focused
        askOnly = focused == null
        state = State.CONNECTING
        promote(micActive = true)
        wave?.level = 0f
        audioBytes.set(0)
        meter = SpeechMeter()
        cued = false
        synchronized(audioLock) { recording.reset(); sentUpTo = 0; readyForAudio = false }
        buzz()
        showStatus("Starting mic…")
        val live = newTranscriber(credentials)
        val mic = MicRecorder()
        session = live
        recorder = mic
        try {
            // Every chunk is kept, so a dropped connection never loses speech: the recording is replayed on a new session.
            mic.start(scope, { bytes, count ->
                wave?.level = levelOf(bytes, count)
                meter.push(bytes, count)
                audioBytes.addAndGet(count.toLong())
                synchronized(audioLock) {
                    recording.write(bytes, 0, count)
                    if (readyForAudio) {
                        try { live.sendAudio(bytes, count); sentUpTo = recording.size }
                        catch (_: java.io.IOException) { readyForAudio = false }
                    }
                }
            }) {
                if (state == State.LISTENING || state == State.CONNECTING) {
                    cancelActive()
                    showStatus("Microphone is busy · try again")
                }
            }
            showStatus(listeningText())
            if (settings.soundCues) { cued = true; Chime.play(Chime.Kind.START) } // the mic is live: speak now
        } catch (error: Exception) {
            cancelActive()
            showStatus(error.message?.take(48) ?: "Could not open microphone")
            return
        }
        startJob = scope.launch {
            try {
                try {
                    live.connect()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // One more try: a cold backend or a dropped first connection often works the second time.
                    live.close()
                    delay(500)
                    live.connect()
                }
                flushRecording(live)
            } catch (_: CancellationException) {
                live.close()
            } catch (_: Exception) {
                // Keep listening: the recording is replayed on a fresh session when the user finishes.
                live.close()
            }
            if (state == State.CONNECTING) {
                state = State.LISTENING
                showStatus(listeningText())
                limitJob = scope.launch {
                    delay(240_000)
                    if (state == State.LISTENING) showStatus("1 minute left")
                    delay(60_000)
                    if (state == State.LISTENING) finishDictation()
                }
            }
        }
    }

    private fun newTranscriber(credentials: GatewayCredentials) = GeminiLiveTranscriber(
        credentials,
        settings.dictionary.map { it.substringBefore('|').trim() },
        Languages.codes(settings.language),
    )

    /**
     * Sends everything recorded so far that the session has not received, then lets new chunks stream straight through.
     * The gateway closes a live session that gets more than 50 frames or 256 KiB in a second, so the backlog goes out in
     * 8 KB frames about every 50 ms (roughly five times real time) and never holds the lock while it waits.
     */
    private suspend fun flushRecording(live: GeminiLiveTranscriber) {
        while (true) {
            val slice = synchronized(audioLock) {
                val left = recording.size - sentUpTo
                if (left <= 0) { readyForAudio = true; return }
                val n = minOf(FLUSH_FRAME_BYTES, left)
                recording.slice(sentUpTo, n).also { sentUpTo += n }
            }
            live.sendAudio(slice, slice.size)
            delay(FLUSH_GAP_MS)
        }
    }

    /**
     * The final text. If the live connection dropped while the user was speaking, the whole recording is replayed on a
     * fresh session so nothing that was said is lost.
     */
    private suspend fun transcribe(first: GeminiLiveTranscriber?, credentials: GatewayCredentials, cleanupSystem: String?): String {
        if (first != null && first.isHealthy() && readyForAudio) {
            try { return first.finish(cleanupSystem) } catch (_: java.io.IOException) { /* replay below */ }
        }
        first?.close()
        var lastError: Exception? = null
        repeat(2) { attempt ->
            val fresh = newTranscriber(credentials)
            session = fresh
            try {
                fresh.connect()
                synchronized(audioLock) { sentUpTo = 0; readyForAudio = false }
                flushRecording(fresh)
                return fresh.finish(cleanupSystem)
            } catch (error: CancellationException) {
                fresh.close()
                throw error
            } catch (error: Exception) {
                lastError = error
                fresh.close()
                if (attempt == 0) delay(400)
            }
        }
        throw java.io.IOException(lastError?.message ?: "Transcription failed.")
    }

    private fun finishDictation() {
        limitJob?.cancel()
        limitJob = null
        state = State.PROCESSING
        buzz()
        showStatus("Working on it · tap to cancel")
        val mic = recorder
        val destination = target
        val noField = askOnly
        finishJob = scope.launch {
            var live: GeminiLiveTranscriber? = null
            try {
                mic?.stop()
                if (cued && settings.soundCues) Chime.play(Chime.Kind.STOP) // the mic is off, so the chime is not recorded
                cued = false
                startJob?.join()
                live = session
                if (live == null || state != State.PROCESSING) return@launch
                val streamCredentials = settings.gatewayCredentials()
                if (streamCredentials == null) { requireSignIn(); return@launch }
                // The cleanup instruction goes with the end of the audio, so the gateway cleans the transcript as it finishes.
                val preferences = if (noField) null else settings.snapshot(destination?.packageName)
                val transcript = transcribe(live, streamCredentials, preferences?.let(DictationPipeline::cleanupSystemFor))
                live = session
                coroutineContext.ensureActive()
                if (live?.lastFinishWasProcessed == true) {
                    settings.recordProcessedAudio(audioBytes.get() / 32_000.0) // 16 kHz, 16-bit mono
                }
                val serverCleaned = live?.cleaned
                if (transcript.isBlank()) { showStatus("No speech heard"); return@launch }
                // The mic never heard anything speech-like, so whatever the model wrote is made up from noise.
                if (meter.rejects(transcript)) { showStatus("No speech heard"); return@launch }
                val credentials = settings.gatewayCredentials()
                if (credentials == null) { requireSignIn(); return@launch }
                // "Ask Flow ..." and "read that back" are never instructions for a selection.
                val special = AskMode.detect(transcript) != null ||
                    DictationPipeline.detectCommand(transcript) == DictationResult.ReadBack
                var selected = if (special) null else selectionToEdit(destination)
                var editTarget = destination
                if (selected == null && !special && settings.voiceEditing && destination != null) {
                    // Apps like WhatsApp hide the selection; asking the field to copy it still works.
                    FlowAccessibilityService.active?.selectedTextViaCopy(destination)?.let {
                        selected = it.text
                        editTarget = it.target
                    }
                }
                val toEdit = selected
                val editIn = editTarget
                if (editIn != null && toEdit != null) {
                    if (CommandMode.isSpeakRequest(transcript)) {
                        // "Read this aloud": the highlighted text is spoken and left as it is.
                        speaker().speak(toEdit, onFail = { showStatus("No text-to-speech voice on this phone") })
                        showStatus("Reading it aloud")
                        return@launch
                    }
                    // Command Mode: what was said is an instruction for the highlighted text.
                    showStatus("Rewriting…")
                    val rewritten = CommandMode.edit(toEdit, transcript, settings.hindiOutput, credentials) {
                        android.util.Log.w("FlowCommand", "edit refused: $it")
                    }
                    when {
                        rewritten == null -> showStatus("Couldn't rewrite · text left as is")
                        rewritten == toEdit -> showStatus("Nothing to change")
                        FlowAccessibilityService.active?.insert(editIn, rewritten) == true -> {
                            lastTarget = editIn
                            lastInserted = rewritten
                            lastInsertedAt = System.currentTimeMillis()
                            if (rewritten.isNotEmpty()) lastText = rewritten
                            showStatus(if (rewritten.isEmpty()) "Deleted · say delete that to undo" else "Rewritten · say delete that to undo")
                        }
                        else -> {
                            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                                .setPrimaryClip(ClipData.newPlainText("Flow dictation", rewritten))
                            showStatus("Copied · paste to replace")
                        }
                    }
                    return@launch
                }
                val result = if (noField) DictationPipeline.routeAskOnly(transcript)
                    else DictationPipeline.process(transcript, preferences ?: settings.snapshot(destination?.packageName), credentials, serverCleaned)
                when (result) {
                    is DictationResult.Insert -> {
                        lastText = result.text
                        if (result.text.isEmpty()) {
                            if (result.pressEnter) pressEnterNow() else showStatus("No speech heard")
                        } else {
                            if (settings.keepHistory)
                                HistoryStore.get(this@FlowBubbleService).add(result.text, destination?.packageName.orEmpty())
                            val committed = commitDictation(result.text, insert = { text ->
                                destination != null && FlowAccessibilityService.active?.insert(destination, text) == true
                            }, onCommitted = settings::recordInsertedDictation)
                            if (committed) {
                                lastTarget = destination
                                lastInserted = result.text
                                lastInsertedAt = System.currentTimeMillis()
                                if (result.pressEnter) { delay(150); pressEnterNow() } else showStatus(result.warning?.let { "Inserted as spoken · $it" } ?: "Inserted")
                            } else {
                                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                                    .setPrimaryClip(ClipData.newPlainText("Flow dictation", result.text))
                                showStatus(result.warning?.let { "Copied as spoken · $it" } ?: "Copied · paste in your text field")
                            }
                        }
                    }
                    is DictationResult.Key -> when (result.action) {
                        KeyAction.SELECT_ALL ->
                            showStatus(if (FlowAccessibilityService.active?.selectAll() == true) "Selected all" else "Could not select")
                        KeyAction.ENTER -> pressEnterNow()
                    }
                    DictationResult.ReadBack -> {
                        // Right after the app starts nothing was dictated yet, so fall back to the newest saved text.
                        val text = lastText.ifEmpty { HistoryStore.get(this@FlowBubbleService).search("").firstOrNull()?.text.orEmpty() }
                        if (text.isEmpty()) showStatus("Nothing to read back")
                        else {
                            speaker().speak(text, onFail = { showStatus("No text-to-speech voice on this phone") })
                            showStatus("Reading it back")
                        }
                    }
                    is DictationResult.Ask -> {
                        showStatus("Thinking…")
                        val now = System.currentTimeMillis()
                        val saved = memory().get()
                        val decided = AskMode.ask(
                            result.question,
                            AskContext(now, saved.notes, saved.reminders, settings.askUsesNotes),
                            settings.hindiOutput, credentials,
                        )
                        if (decided == null) {
                            val why = AskMode.lastFailure?.let { " ($it)" }.orEmpty()
                            answerCard().show("I could not answer that$why\n\nSay it again in a moment.")
                            showStatus("Could not answer that")
                        } else {
                            val (updated, message) = AskMode.apply(saved, decided, now, { java.util.UUID.randomUUID().toString() })
                            if (updated != saved) {
                                memory().set(updated)
                                ReminderScheduler.schedule(this@FlowBubbleService)
                                onRemindersChanged()
                            }
                            // A reminder only rings on time if Android lets Flow set exact alarms; say so when it does not.
                            val late = decided is AskResult.Remind && !ReminderScheduler.canScheduleExact(this@FlowBubbleService)
                            answerCard().show(if (late) "$message\n\nAllow Alarms & reminders for Flow (Notes and reminders page) so it rings on time." else message)
                            showStatus("Answer ready")
                        }
                    }
                    DictationResult.DeleteLast -> {
                        val removed = System.currentTimeMillis() - lastInsertedAt < 60_000 &&
                            lastTarget?.let { FlowAccessibilityService.active?.undo(it, lastInserted) } == true
                        if (removed) { lastInserted = ""; showStatus("Removed") }
                        else showStatus("Nothing to remove")
                    }
                }
            } catch (_: CancellationException) {
                // A cancelled dictation must not overwrite the next session's status.
            } catch (error: Exception) {
                showStatus(error.message?.take(48) ?: "Dictation failed")
            } finally {
                withContext(NonCancellable) { mic?.stop(); live?.close() }
                if (recorder === mic) recorder = null
                if (session === live) session = null
                if (state == State.PROCESSING) {
                    state = State.IDLE
                    promote(micActive = false)
                    refreshVisibility()
                }
            }
        }
    }

    /** The highlighted text when voice editing is on, so speech is read as an instruction for it. */
    private fun selectionToEdit(destination: FlowAccessibilityService.Target?): String? =
        if (settings.voiceEditing && destination != null) FlowAccessibilityService.active?.selectedText(destination) else null

    private fun listeningText(): String = when {
        askOnly -> if (holdMode) "Ask, remind or remember · release to finish" else "Ask, remind or remember · tap to finish"
        selectionToEdit(target) != null -> "Say what to change · tap to finish"
        holdMode -> "Listening · release to finish"
        else -> "Listening · tap to finish"
    }

    /** Haptic feedback when recording starts and stops, if it is turned on. */
    private fun buzz() {
        if (settings.haptics) bubble?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun pressEnterNow() {
        showStatus(if (FlowAccessibilityService.active?.pressEnter() == true) "Sent" else "Enter is not available here")
    }

    private fun cancelActive() {
        startJob?.cancel()
        finishJob?.cancel()
        limitJob?.cancel()
        limitJob = null
        val mic = recorder
        recorder = null
        runBlocking { mic?.stop() }
        session?.close()
        session = null
        target = null
        state = State.IDLE
        promote(micActive = false)
        refreshVisibility()
    }

    /** Shape the pill for the current state: compact mic when idle, waveform pill while working. */
    private fun applyState() {
        val working = state != State.IDLE
        val listening = state == State.CONNECTING || state == State.LISTENING
        wave?.processing = state == State.PROCESSING
        wave?.visibility = if (working) View.VISIBLE else View.GONE
        cancelButton?.visibility = if (working) View.VISIBLE else View.GONE
        val confirm = icon ?: return
        // Idle is a 40 dp circle, a little smaller than WhatsApp's 48 dp mic button; the ✓ button is larger.
        val size = if (working) 30.dp else 22.dp
        if (confirm.layoutParams.width != size) confirm.layoutParams = LinearLayout.LayoutParams(size, size)
        if (working) {
            confirm.visibility = if (listening) View.VISIBLE else View.GONE
            confirm.setImageResource(R.drawable.ic_done)
            confirm.setColorFilter(SURFACE)
            confirm.setPadding(6.dp, 6.dp, 6.dp, 6.dp)
            confirm.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(getColor(R.color.ds_foreground)) }
            confirm.contentDescription = "Finish dictation"
            label?.visibility = View.GONE
        } else {
            confirm.visibility = View.VISIBLE
            confirm.background = null
            confirm.setPadding(0, 0, 0, 0)
            confirm.contentDescription = null
        }
    }

    private fun showStatus(message: String) {
        applyState()
        if (state != State.IDLE) {
            // The waveform says "listening" and "working"; only the time warning needs words.
            label?.text = message
            label?.visibility = if (message == "1 minute left") View.VISIBLE else View.GONE
            bubble?.animate()?.alpha(1f)?.setDuration(160)?.start()
            return
        }
        val ok = message in setOf("Inserted", "Removed", "Reading it back", "Answer ready")
        icon?.setImageResource(if (ok) R.drawable.ic_done else R.drawable.ic_warn)
        val color = getColor(if (ok) R.color.ds_success_text else R.color.ds_warning_text)
        icon?.setColorFilter(color)
        (bubble?.background as? GradientDrawable)?.setStroke(1.dp, color)
        label?.text = message
        label?.visibility = if (message == "Flow ready") View.GONE else View.VISIBLE
        bubble?.animate()?.alpha(1f)?.setDuration(160)?.start()
        scheduleFade()
    }

    private fun levelOf(pcm: ByteArray, count: Int): Float {
        var sum = 0.0
        var n = 0
        var i = 0
        while (i + 1 < count) {
            val v = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)
            sum += v.toDouble() * v
            n++
            i += 2
        }
        if (n == 0) return 0f
        return (sqrt(sqrt(sum / n) / 32768.0) * 2.2).toFloat().coerceIn(0f, 1f)
    }

    private fun scheduleFade() {
        handler.removeCallbacks(fade)
        if (state == State.IDLE) handler.postDelayed(fade, 5_000)
    }

    private fun isOnline(): Boolean {
        val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
        return capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel("flow-bubble", "Flow bubble", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(message: String): Notification {
        val ready = settings.readyUpdate.takeIf { it.isNotEmpty() && Updater.isNewer(it, Updater.installedVersion(this)) }
        val text = if (ready != null) "Update $ready is ready. Tap to install." else message
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra("install-update", ready != null), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(this, 1, Intent(this, FlowBubbleService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "flow-bubble")
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Flow")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()
}

/** The recording of one dictation, kept so it can be replayed on a new live session. Guarded by the caller's lock. */
internal class PcmBuffer {
    private var data = ByteArray(1 shl 20)
    var size = 0
        private set

    fun write(bytes: ByteArray, offset: Int, count: Int) {
        if (size + count > data.size) data = data.copyOf(maxOf(data.size * 2, size + count))
        System.arraycopy(bytes, offset, data, size, count)
        size += count
    }

    fun slice(from: Int, count: Int): ByteArray = data.copyOfRange(from, from + count)

    fun reset() { size = 0 }
}
