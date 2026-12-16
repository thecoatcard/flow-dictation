package dev.flow.dictation

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Switch
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * A home menu with the floating-mic control and one page per topic, like the desktop settings:
 * Dictation, Words and tone, Writing style, Usage, Updates, Permissions and Backup.
 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var settings: FlowSettings
    private lateinit var status: TextView
    private lateinit var setupStatus: TextView
    private lateinit var permission: Button
    private lateinit var overlayPermission: Button
    private lateinit var accessPermission: Button
    private lateinit var bubbleButton: Button
    private lateinit var accountBody: LinearLayout
    private lateinit var homeDash: LinearLayout
    private lateinit var usageDash: LinearLayout
    private var dashboard: DashboardData? = null
    private var cachedDashboard: DashboardData? = null
    private val dashRefresh = DashboardRefreshSequence()
    private var dashJob: Job? = null
    private var dashInstallation: String? = null
    private var dashStatus = "Loading your usage…"
    private var lastDashLoad = 0L
    private lateinit var apiStatus: TextView
    private lateinit var testProgress: ProgressBar
    private lateinit var gatewayUrl: EditText
    private lateinit var usageText: TextView
    private lateinit var updateText: TextView
    private lateinit var updateButton: Button
    private lateinit var permissionsSub: TextView
    private lateinit var memoryList: LinearLayout
    private lateinit var alarmStatus: TextView
    private lateinit var updatesSub: TextView
    private lateinit var titleView: TextView
    private lateinit var backButton: TextView
    private val navButtons = LinkedHashMap<String, TextView>()
    private lateinit var content: FrameLayout
    private val pages = LinkedHashMap<String, Pair<String, ScrollView>>() // id -> title, view
    private var openPage: String? = null
    private var pendingUpdate: UpdateInfo? = null
    private lateinit var historyList: LinearLayout
    private lateinit var historySearch: EditText
    private lateinit var homeRecent: LinearLayout
    private lateinit var languageStatus: TextView
    private lateinit var batteryStatus: TextView

    private companion object {
        const val EXPORT_REQUEST = 41
        const val IMPORT_REQUEST = 42
        val TABS = listOf("home", "usage", "history", "settings")
        val TAB_LABELS = mapOf("home" to "Home", "usage" to "Usage", "history" to "History", "settings" to "Settings")
    }

    private val BACKGROUND get() = getColor(R.color.ds_background)
    private val TEXT get() = getColor(R.color.ds_foreground)
    private val MUTED get() = getColor(R.color.ds_muted_foreground)
    private val FONT_BODY by lazy { android.graphics.Typeface.createFromAsset(assets, "fonts/inter.ttf") }
    private val FONT_HEAD by lazy { android.graphics.Typeface.createFromAsset(assets, "fonts/outfit.ttf") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = FlowSettings(this)
        // No session means the sign-in screen is the only screen; nothing below is built or reachable.
        if (!settings.isLoggedIn()) { goToSignIn(); return }
        window.statusBarColor = BACKGROUND
        window.navigationBarColor = getColor(R.color.ds_card)

        backButton = TextView(this).apply {
            text = "‹"
            textSize = 32f
            setTextColor(TEXT)
            setPadding(14.dp, 0, 14.dp, 4.dp)
            contentDescription = "Back"
            visibility = View.GONE
            setOnClickListener { goBack() }
        }
        titleView = TextView(this).apply {
            textSize = 22f
            setTextColor(TEXT)
            typeface = FONT_HEAD
            setPadding(8.dp, 0, 0, 0)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16.dp, 14.dp, 20.dp, 14.dp)
            addView(backButton)
            addView(titleView)
        }
        content = FrameLayout(this)
        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
            addView(header, LinearLayout.LayoutParams(-1, -2))
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(buildNav(), LinearLayout.LayoutParams(-1, -2))
        }

        buildPages()
        pages["home"] = "Flow Dictation" to homePage()
        pages["settings"] = "Settings" to settingsPage()
        setContentView(main)
        val restored = savedInstanceState?.getString("page")
        showPage(if (restored != null && pages.containsKey(restored)) restored else "home")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        openPage?.let { outState.putString("page", it) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (openPage == "home") super.onBackPressed() else goBack()
    }

    /** A settings sub-page goes back to Settings; a tab goes back to Home. */
    private fun goBack() = showPage(if (openPage in TABS) "home" else "settings")

    private fun buildNav(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(getColor(R.color.ds_card))
            elevation = 10.dp.toFloat()
            setPadding(8.dp, 8.dp, 8.dp, 8.dp)
        }
        TABS.forEach { id ->
            val label = TextView(this).apply {
                text = TAB_LABELS.getValue(id)
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(0, 12.dp, 0, 12.dp)
                minHeight = 48.dp
                isClickable = true
                background = GradientDrawable().apply { cornerRadius = 14.dp.toFloat() }
                setOnClickListener { showPage(id) }
            }
            navButtons[id] = label
            bar.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return bar
    }

    private fun paintNav(active: String) = navButtons.forEach { (id, view) ->
        val on = id == active
        view.setTextColor(getColor(if (on) R.color.ds_primary else R.color.ds_muted_foreground))
        view.typeface = android.graphics.Typeface.create(if (on) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
        view.background = GradientDrawable().apply {
            setColor(getColor(if (on) R.color.ds_secondary else android.R.color.transparent))
            cornerRadius = 14.dp.toFloat()
        }
    }

    private fun showPage(id: String) {
        val (title, view) = pages.getValue(id)
        openPage = id
        titleView.text = title
        backButton.visibility = if (id in TABS) View.GONE else View.VISIBLE
        paintNav(if (id in TABS) id else "settings")
        content.removeAllViews()
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = 8.dp.toFloat()
        content.addView(view)
        view.animate().alpha(1f).translationY(0f).setDuration(240).start()
        if (id == "history") renderHistory()
        if (id == "memory") renderMemory()
        if (id == "home") renderHomeRecent()
        if (id == "usage" || id == "home") loadServerUsage(force = false)
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun page(build: LinearLayout.() -> Unit): ScrollView {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp, 0, 16.dp, 40.dp)
        }
        column.build()
        return ScrollView(this).apply { addView(column) }
    }

    // ---------- home ----------

    private fun homePage() = page {
        status = label("")
        status.textSize = 13f
        status.setPadding(14.dp, 10.dp, 14.dp, 10.dp)
        status.background = GradientDrawable().apply {
            setColor(getColor(R.color.ds_secondary))
            cornerRadius = 14.dp.toFloat()
        }
        homeDash = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        val mic = section("READY TO DICTATE")
        mic.label("Your voice, captured and ready to use.", 15f)
        bubbleButton = mic.button("Show Flow mic", primary = true) {
            if (FlowBubbleService.active != null) {
                FlowBubbleService.stopByUser(this@MainActivity)
                setupStatus.text = "Floating mic hidden. Show it again whenever you’re ready."
                bubbleButton.text = "Show Flow mic"
            } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                Settings.canDrawOverlays(this@MainActivity)) {
                settings.bubbleEnabled = true
                startForegroundService(Intent(this@MainActivity, FlowBubbleService::class.java))
                setupStatus.text = "Your Flow mic is ready over other apps. Tap it to begin speaking."
                bubbleButton.text = "Hide Flow mic"
            } else {
                setupStatus.text = "Allow microphone and floating bubble first (Settings, Permissions)."
            }
        }
        setupStatus = mic.label("Show the Flow mic, then tap it to dictate into any text field or ask Flow a question.")
        languageStatus = mic.label("").apply {
            setTextColor(getColor(R.color.ds_primary))
            isClickable = true
            contentDescription = "Change speech language"
            background = RippleDrawable(ColorStateList.valueOf(getColor(R.color.ds_shadow)), null, ColorDrawable(getColor(R.color.ds_card)))
            setOnClickListener { showPage("dictation") }
        }
        addView(homeDash, LinearLayout.LayoutParams(-1, -2))
        homeRecent = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        addView(homeRecent, LinearLayout.LayoutParams(-1, -2))
        renderHomeRecent()
        renderDashboard()
    }

    // ---------- settings ----------

    private fun settingsPage() = page {
        val account = section("ACCOUNT")
        account.label(settings.accountEmail.ifBlank { "Signed in" } + "\nFlow ${Updater.installedVersion(this@MainActivity)}")
        val voice = section("VOICE")
        voice.menuRow("dictation", "Dictation", "Account, language, sounds and floating mic")
        val writing = section("WRITING")
        writing.menuRow("words", "Words and tone", "App tone, dictionary and snippets")
        writing.menuRow("style", "Writing style", "Auto cleanup, Hindi output and your style")
        val ask = section("ASK")
        ask.menuRow("memory", "Notes and reminders", "What Ask remembers and reminds you of")
        val app = section("THIS APP")
        permissionsSub = app.menuRow("access", "Permissions", "Microphone, floating bubble, text insertion")
        updatesSub = app.menuRow("updates", "Updates", "Flow ${Updater.installedVersion(this@MainActivity)}")
        app.menuRow("backup", "Backup", "Move your settings between phone and PC")
    }

    /** A tappable row inside a settings card: title, a grey line under it, and a chevron. Returns the grey line. */
    private fun LinearLayout.menuRow(id: String, title: String, subtitle: String): TextView {
        val subtitleView = TextView(this@MainActivity).apply {
            text = subtitle
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, 2.dp, 0, 0)
        }
        val texts = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply { text = title; textSize = 17f; setTextColor(TEXT); typeface = FONT_BODY })
            addView(subtitleView)
        }
        val row = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 12.dp, 0, 12.dp)
            isClickable = true
            background = RippleDrawable(ColorStateList.valueOf(getColor(R.color.ds_shadow)), null, ColorDrawable(getColor(R.color.ds_card)))
            setOnClickListener { showPage(id) }
            addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(this@MainActivity).apply { text = "›"; textSize = 24f; setTextColor(MUTED) })
        }
        addView(row, LinearLayout.LayoutParams(-1, -2))
        return subtitleView
    }

    // ---------- pages ----------

    private fun buildPages() {
        pages["dictation"] = "Dictation" to dictationPage()
        pages["history"] = "History" to historyPage()
        pages["memory"] = "Notes and reminders" to memoryPage()
        pages["words"] = "Words and tone" to wordsPage()
        pages["style"] = "Writing style" to stylePage()
        pages["usage"] = "Usage" to usagePage()
        pages["updates"] = "Updates" to updatesPage()
        pages["access"] = "Permissions" to permissionsPage()
        pages["backup"] = "Backup" to backupPage()
    }

    private fun dictationPage() = page {
        label("Hold the floating mic or tap it, speak, and cleaned-up text appears in the field you selected.")
        val api = section("ACCOUNT")
        accountBody = api
        apiStatus = TextView(this@MainActivity)
        testProgress = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        renderAccount()

        val speech = section("SPEECH LANGUAGE")
        speech.label("Pick the language you speak, or leave Auto-detect to mix languages freely (Hinglish works either way).")
        val languagePicker = speech.picker(Languages.all.map { it.label })
        languagePicker.setSelection(Languages.all.indexOfFirst { it.code == settings.language }.coerceAtLeast(0))
        languagePicker.onItemSelected { index ->
            val code = Languages.all[index].code
            if (code != settings.language) { settings.language = code; toast("Language saved. It applies to the next dictation.") }
        }

        val writeIn = section("WRITE IN")
        writeIn.label("Speak in any language and Flow writes it in the one you pick. Leave it on As I speak to keep the language you spoke. This uses the cleanup model, so it takes a moment longer.")
        val writePicker = writeIn.picker(Languages.writeIn.map { it.ifEmpty { "As I speak" } })
        writePicker.setSelection(Languages.writeIn.indexOf(settings.outputLanguage).coerceAtLeast(0))
        writePicker.onItemSelected { index ->
            val language = Languages.writeIn[index]
            if (language != settings.outputLanguage) { settings.outputLanguage = language; toast("Saved. It applies to the next dictation.") }
        }

        val editing = section("EDIT BY VOICE")
        editing.label("Select some text, tap the mic, and say what to do: make this shorter, fix the grammar, translate to Hindi, turn into a list. Flow rewrites the selection. Say delete that to undo. Turn this off to dictate over a selection instead.")
        editing.switchRow("Rewrite selected text", settings.voiceEditing) { settings.voiceEditing = it }

        val feedback = section("FEEDBACK")
        feedback.switchRow("Start and stop sounds", settings.soundCues) { settings.soundCues = it }
        feedback.switchRow("Vibrate on start and stop", settings.haptics) { settings.haptics = it }
        feedback.button("Play the sounds") {
            Chime.play(Chime.Kind.START)
            scope.launch { kotlinx.coroutines.delay(500); Chime.play(Chime.Kind.STOP) }
        }

        val tools = section("FLOATING MIC TOOLS")
        tools.button("Reset bubble position") {
            settings.bubblePosition = null
            FlowBubbleService.active?.resetPosition()
            toast("Bubble moved back to the right edge.")
        }
        tools.button("Copy last dictation") {
            val text = FlowBubbleService.active?.lastText.orEmpty()
            if (text.isEmpty()) toast("No dictation to copy yet.")
            else {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Flow dictation", text))
                toast("Copied last dictation.")
            }
        }
    }

    private fun historyPage() = page {
        label("Your recent dictations stay on this phone. Fix a mistake and Flow offers to remember the words you corrected.")
        historySearch = EditText(this@MainActivity).apply {
            hint = "Search dictations"
            isSingleLine = true
            styleField()
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) = renderHistory()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        addView(historySearch, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 12.dp })
        val options = section("OPTIONS")
        options.switchRow("Keep a history of dictations", settings.keepHistory) {
            settings.keepHistory = it
            renderHistory()
            renderHomeRecent()
        }
        options.button("Clear all history") {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Clear all history?")
                .setMessage("This deletes every saved dictation from this phone. It cannot be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ -> HistoryStore.get(this@MainActivity).clear(); renderHistory() }
                .show()
        }
        historyList = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        addView(historyList, LinearLayout.LayoutParams(-1, -2))
    }

    private fun renderHistory() {
        if (!::historyList.isInitialized) return
        historyList.removeAllViews()
        val entries = HistoryStore.get(this).search(historySearch.text.toString())
        if (entries.isEmpty()) {
            historyList.label(if (historySearch.text.isNotBlank()) "Nothing matches that search."
                else if (settings.keepHistory) "No dictations yet. Your next ones appear here." else "History is off.")
            if (::homeRecent.isInitialized) renderHomeRecent()
            return
        }
        entries.take(100).forEach { entry ->
            val app = appLabel(entry.app)
            val whenText = DateUtils.getRelativeTimeSpanString(entry.at).toString()
            val card = historyList.section(if (app.isBlank()) whenText else "$whenText · $app")
            card.label(entry.text)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.smallButton("Copy") {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Flow dictation", entry.text))
                toast("Copied.")
            }
            row.smallButton("Fix") { fixEntry(entry) }
            row.smallButton("Delete") { HistoryStore.get(this).remove(entry.id); renderHistory() }
            card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6.dp })
        }
        if (::homeRecent.isInitialized) renderHomeRecent()
    }

    private fun appLabel(packageName: String): String {
        if (packageName.isBlank()) return ""
        return runCatching {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrElse { packageName.substringAfterLast('.') }
    }

    /** Recent transcripts are local history, never sample content. */
    private fun renderHomeRecent() {
        if (!::homeRecent.isInitialized) return
        homeRecent.removeAllViews()
        val card = homeRecent.section("RECENT DICTATIONS")
        val entries = if (settings.keepHistory) HistoryStore.get(this).search("").take(3) else emptyList()
        if (entries.isEmpty()) {
            card.label(if (settings.keepHistory) "No local dictations yet. Your next transcript will appear here."
                else "History is off. Turn it on in History to save transcripts on this phone.")
        } else {
            entries.forEachIndexed { index, entry ->
                val title = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val app = appLabel(entry.app).ifBlank { "Dictation" }
                title.addView(TextView(this@MainActivity).apply {
                    text = app
                    textSize = 14f
                    setTextColor(TEXT)
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                title.addView(TextView(this@MainActivity).apply {
                    text = DateUtils.getRelativeTimeSpanString(entry.at).toString()
                    textSize = 12f
                    setTextColor(MUTED)
                })
                card.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (index == 0) 4.dp else 12.dp })
                card.label(entry.text.take(160) + if (entry.text.length > 160) "…" else "", 14f)
                card.button("Copy transcript") {
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("Flow dictation", entry.text))
                    toast("Copied transcript.")
                }
            }
        }
        card.button("See all history") { showPage("history") }
    }

    /** Lets the user correct an entry, then offers to add the words they changed to the dictionary. */
    private fun fixEntry(entry: HistoryEntry) {
        val field = EditText(this).apply { setText(entry.text); minLines = 3; styleField() }
        AlertDialog.Builder(this)
            .setTitle("Fix this dictation")
            .setView(field)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val fixed = field.text.toString().trim()
                if (fixed.isEmpty() || fixed == entry.text) return@setPositiveButton
                HistoryStore.get(this).update(entry.id, fixed)
                renderHistory()
                val known = settings.dictionary.map { it.substringBefore('|').trim() }
                val terms = Learn.terms(entry.text, fixed, known)
                if (terms.isNotEmpty()) offerTerms(terms)
            }
            .show()
    }

    private fun offerTerms(terms: List<String>) {
        val chosen = BooleanArray(terms.size) { true }
        AlertDialog.Builder(this)
            .setTitle("Add to your dictionary?")
            .setMultiChoiceItems(terms.toTypedArray(), chosen) { _, index, checked -> chosen[index] = checked }
            .setNegativeButton("No thanks", null)
            .setPositiveButton("Add") { _, _ ->
                val picked = terms.filterIndexed { index, _ -> chosen[index] }
                if (picked.isNotEmpty()) {
                    settings.dictionary = settings.dictionary + picked
                    toast("Added ${picked.size} to your dictionary.")
                }
            }
            .show()
    }

    private fun memoryPage() = page {
        label("What you ask Flow to remember or remind you of. Tap the mic and say \"Ask Flow, remember my locker code is 4821\", \"Ask Flow, what is my locker code\" or \"Ask Flow, remind me to call Dhriti tomorrow at 5 pm\". Everything here stays on this phone.")
        val options = section("ASK")
        options.switchRow("Let Ask read my notes and reminders", settings.askUsesNotes) { settings.askUsesNotes = it }
        options.label("When this is on, your saved notes and reminders are sent to Google with each Ask question so it can answer from them. When it is off, only the question is sent, but saving notes and reminders still works.")
        val alarms = section("REMINDERS RING ON TIME")
        alarmStatus = alarms.label("")
        alarms.button("Allow Alarms & reminders") {
            if (Build.VERSION.SDK_INT >= 31)
                runCatching { startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))) }
        }
        alarms.button("Allow notifications") {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        memoryList = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        addView(memoryList, LinearLayout.LayoutParams(-1, -2))
    }

    private fun renderMemory() {
        if (!::memoryList.isInitialized) return
        val exact = ReminderScheduler.canScheduleExact(this)
        val notify = ReminderScheduler.canNotify(this)
        alarmStatus.text = when {
            exact && notify -> "Allowed. Reminders ring on time and show a notification."
            !exact && !notify -> "Reminders may be late, and no notification will show. Allow both below."
            !exact -> "Reminders may be a few minutes late. Allow Alarms & reminders below."
            else -> "No notification will show when a reminder is due. Allow notifications below."
        }
        alarmStatus.setTextColor(getColor(if (exact && notify) R.color.ds_success_text else R.color.ds_warning_text))
        memoryList.removeAllViews()
        val now = System.currentTimeMillis()
        val memory = MemoryStore.get(this).get()
        val reminders = memory.reminders.sortedBy { it.fireAt }
        if (reminders.isEmpty()) memoryList.label("No reminders. Ask Flow to remind you of something.")
        reminders.forEach { reminder ->
            val repeat = when (reminder.repeat) { Repeat.DAILY -> " · every day"; Repeat.WEEKLY -> " · every week"; Repeat.NONE -> "" }
            val state = if (reminder.fireAt <= now) "Due now" else Memory.formatWhen(reminder.fireAt, now)
            val card = memoryList.section("$state$repeat")
            card.label(reminder.text)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.smallButton("Delete") {
                MemoryStore.get(this).let { it.set(Memory.removeReminder(it.get(), reminder.id)) }
                ReminderScheduler.schedule(this)
                FlowBubbleService.active?.onRemindersChanged()
                renderMemory()
            }
            card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6.dp })
        }
        memoryList.label("NOTES", 13f)
        if (memory.notes.isEmpty()) memoryList.label("No notes. Ask Flow to remember something.")
        memory.notes.forEach { note ->
            val card = memoryList.section(DateUtils.getRelativeTimeSpanString(note.at).toString())
            card.label(note.text)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.smallButton("Delete") {
                MemoryStore.get(this).let { it.set(Memory.removeNote(it.get(), note.id)) }
                renderMemory()
            }
            card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6.dp })
        }
    }

    private fun wordsPage() = page {
        label("Teach Flow how to write in each app and which words to spell exactly.")
        val words = section("TONE")
        words.label("Default app tone", 18f)
        val tones = Tone.entries
        val tonePicker = words.picker(tones.map { it.name.lowercase().replaceFirstChar(Char::uppercase) })
        tonePicker.setSelection(tones.indexOf(settings.defaultTone))
        words.label("Tone by app package (optional)", 18f)
        words.label("Most recent text field: ${settings.recentApp.ifEmpty { "none yet" }}. One line per app, for example com.whatsapp=casual.")
        val appTones = EditText(this@MainActivity).apply {
            hint = "com.whatsapp=casual\ncom.google.android.gm=professional"
            minLines = 3
            setText(settings.appTones.entries.joinToString("\n") { "${it.key}=${it.value.name.lowercase()}" })
            styleField()
        }
        words.addView(appTones)

        val dict = section("DICTIONARY AND SNIPPETS")
        dict.label("Dictionary: one term per line, optional note after |", 18f)
        val dictionary = EditText(this@MainActivity).apply {
            hint = "Spring Boot | Java framework\nAngular"
            minLines = 3
            setText(settings.dictionary.joinToString("\n"))
            styleField()
        }
        dict.addView(dictionary)
        dict.label("Snippets: phrase => replacement, one per line. \"New line\", \"new paragraph\" and \"delete that\" already work.", 18f)
        val snippets = EditText(this@MainActivity).apply {
            hint = "my email => me@example.com"
            minLines = 3
            setText(settings.snippets.entries.joinToString("\n") { "${it.key} => ${it.value}" })
            styleField()
        }
        dict.addView(snippets)
        dict.button("Save words and tone", primary = true) {
            settings.defaultTone = tones[tonePicker.selectedItemPosition]
            settings.dictionary = dictionary.text.toString().lines().map(String::trim).filter(String::isNotEmpty)
            settings.snippets = snippets.text.toString().lines().mapNotNull { line ->
                val pair = line.split("=>", limit = 2)
                if (pair.size == 2 && pair[0].isNotBlank() && pair[1].isNotBlank())
                    pair[0].trim() to pair[1].trim() else null
            }.toMap()
            settings.appTones = appTones.text.toString().lines().mapNotNull { line ->
                val pair = line.split("=", limit = 2)
                val tone = tones.firstOrNull { it.name.equals(pair.getOrNull(1)?.trim(), ignoreCase = true) }
                if (pair.size == 2 && pair[0].isNotBlank() && tone != null)
                    pair[0].trim().lowercase() to tone else null
            }.toMap()
            toast("Saved.")
        }
    }

    private fun stylePage() = page {
        label("A short description of how you write. Flow follows it when it tidies what you said.")
        val cleanup = section("AUTO CLEANUP")
        cleanup.label("Choose how much Flow edits after transcription. Applies to every app.")
        val levels = CleanupLevel.entries
        val cleanupHelp = mapOf(
            CleanupLevel.NONE to "Paste the raw transcript. Spoken line breaks and saved snippets still work.",
            CleanupLevel.AUTO to "Leave clean speech alone; use Light for small fixes and Medium only when wording is tangled.",
            CleanupLevel.LIGHT to "Remove fillers, accidental repeats and clear false starts; fix grammar with minimal rewriting.",
            CleanupLevel.MEDIUM to "Also reword tangled phrases for clarity and concision while keeping your meaning.",
        )
        val help = cleanup.label(cleanupHelp.getValue(settings.cleanupLevel))
        cleanup.segmented(levels.map { it.name.lowercase().replaceFirstChar(Char::uppercase) }, levels.indexOf(settings.cleanupLevel)) { index ->
            settings.cleanupLevel = levels[index]
            help.text = cleanupHelp.getValue(levels[index])
            toast("Cleanup level saved.")
        }

        val formatting = section("SMART FORMATTING")
        formatting.label("When you speak at length, Flow shapes the text as it cleans it up: points become lists and topics get their own paragraphs. Short messages stay as you said them. Code and literal tones are never formatted.")
        formatting.switchRow("Lists and paragraphs", settings.smartFormatting) { settings.smartFormatting = it }

        val hindi = section("HINDI")
        hindi.label("Choose how spoken Hindi is written. English stays English, and other languages are written as spoken.")
        val hindiHelp = mapOf(
            HindiOutput.HINGLISH to "Hindi speech is typed in English letters, like \"main kal office jaunga\".",
            HindiOutput.DEVANAGARI to "Hindi speech is typed in Devanagari, like \"मैं कल ऑफिस जाऊँगा\".",
        )
        val hindiHint = hindi.label(hindiHelp.getValue(settings.hindiOutput))
        val hindiChoices = HindiOutput.entries
        hindi.segmented(listOf("Hinglish (Roman)", "Devanagari (हिन्दी)"), hindiChoices.indexOf(settings.hindiOutput)) { index ->
            settings.hindiOutput = hindiChoices[index]
            hindiHint.text = hindiHelp.getValue(hindiChoices[index])
            toast("Hindi style saved.")
        }

        val mine = section("YOUR STYLE")
        val style = EditText(this@MainActivity).apply {
            hint = "Concise, natural, no exclamation marks"
            minLines = 3
            setText(settings.style)
            styleField()
        }
        mine.addView(style)
        mine.button("Save style", primary = true) {
            settings.style = style.text.toString()
            toast("Style saved.")
        }

        val learn = section("LEARN IT FROM YOUR WRITING")
        learn.label("Paste two or three pieces of your own writing, separated by a blank line. Flow sends them through the gateway once to draft the style above, then forgets them.")
        val samples = EditText(this@MainActivity).apply { minLines = 4; styleField() }
        learn.addView(samples)
        learn.button("Draft my style") {
            toast("Drafting your style…")
            scope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) { settings.gatewayCredentials() }
                        ?: throw IllegalStateException("Sign in first (Dictation page).")
                    style.setText(draftStyle(saved, samples.text.toString()))
                    samples.text.clear()
                    toast("Style drafted. Edit it if you like, then save it.")
                } catch (error: Exception) { toast(error.message ?: "Could not draft a style.") }
            }
        }
    }

    private fun updatesPage() = page {
        label("Flow looks for new versions on GitHub about once a day and downloads them over Wi-Fi. Android always asks you to confirm an install.")
        val updates = section("VERSION")
        updateText = updates.label("Flow ${Updater.installedVersion(this@MainActivity)}")
        updateButton = updates.button("Check for updates", primary = true) {
            pendingUpdate?.let { installUpdate(it) } ?: checkUpdates(thenInstall = false)
        }
    }

    private fun permissionsPage() = page {
        label("Allow these once. Flow appears alongside your keyboard and inserts into the field you selected.")
        val setup = section("ACCESS")
        permission = setup.button("Allow microphone") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        overlayPermission = setup.button("Allow floating bubble") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        accessPermission = setup.button("Allow text insertion") {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Allow Flow to insert dictated text?")
                .setMessage(
                    "Flow uses Android Accessibility access to detect the text field you selected, " +
                        "read its current text and cursor, and insert your dictation only into that field. " +
                        "It also remembers the app package name for tone settings. Existing field text stays " +
                        "on your device; Flow sends only your recorded audio and dictated transcript to " +
                        "the AiMagic gateway for transcription and cleanup. Flow excludes fields marked as password, " +
                        "number, phone, or URL. You can turn this access off in Android Settings at any time."
                )
                .setNegativeButton("Not now", null)
                .setPositiveButton("Continue") { _, _ ->
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .show()
        }

        val battery = section("KEEP THE MIC ALIVE")
        battery.label(BatteryHelp.WHY)
        batteryStatus = battery.label("")
        battery.button("Allow background activity") {
            val intent = if (Build.VERSION.SDK_INT >= 23)
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            runCatching { startActivity(intent) }
        }
        battery.button("Open Flow's app settings") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        battery.label("For your ${Build.MANUFACTURER.replaceFirstChar(Char::uppercase)} phone:", 18f)
        BatteryHelp.steps(Build.MANUFACTURER).forEachIndexed { index, step -> battery.label("${index + 1}. $step") }
    }

    private fun backupPage() = page {
        label("Move your dictionary, tones, cleanup level, snippets and style between your phone and PC. Your sign-in stays behind. Import replaces your current settings.")
        val backup = section("EXPORT AND IMPORT")
        backup.button("Export…") {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json").putExtra(Intent.EXTRA_TITLE, "flow-personalization.json"), EXPORT_REQUEST)
        }
        backup.button("Import…") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*"), IMPORT_REQUEST)
        }
    }

    // ---------- actions ----------

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        try {
            if (requestCode == EXPORT_REQUEST) {
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write(settings.exportPersonalization().toByteArray()) }
                toast("Exported.")
            } else if (requestCode == IMPORT_REQUEST) {
                val raw = contentResolver.openInputStream(uri)!!.use { it.readBytes().take(1_000_000).toByteArray().toString(Charsets.UTF_8) }
                settings.importPersonalization(raw)
                recreate() // reload every field from the imported settings
            }
        } catch (error: Exception) { toast(error.message ?: "Backup failed.") }
    }

    override fun onResume() {
        super.onResume()
        if (!settings.isLoggedIn()) { goToSignIn(); return }
        restoreSessionQuietly()
        FlowBubbleService.ensureRunning(this) // on by default once the permissions are granted
        refreshStatus()
        if (openPage == "memory") renderMemory()
        ReminderScheduler.schedule(this)
        val fromNotification = intent.getBooleanExtra("install-update", false)
        intent.removeExtra("install-update")
        if (fromNotification) showPage("updates")
        if (fromNotification || System.currentTimeMillis() - settings.lastUpdateCheck > 6 * 60 * 60 * 1000L)
            checkUpdates(thenInstall = fromNotification)
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private var restoreJob: kotlinx.coroutines.Job? = null
    private var lastRestoreOk = 0L

    /**
     * Refreshes the stored session in the background (single-flight in [GatewayAuthClient]). Only a refusal from
     * the server sends the user to sign-in; offline or server errors keep the session and retry on a later resume.
     */
    private fun restoreSessionQuietly() {
        if (restoreJob?.isActive == true) return
        if (System.currentTimeMillis() - lastRestoreOk < 10 * 60 * 1000L) return
        restoreJob = scope.launch {
            val saved = withContext(Dispatchers.IO) { settings.gatewayCredentials() }
            val result = if (saved == null) RefreshResult.Rejected else GatewayAuthClient.restoreSession(saved)
            if (result == RefreshResult.Refreshed) lastRestoreOk = System.currentTimeMillis()
            if (AuthFlow.startupDecision(hasSession = true, refresh = result) == StartupDecision.ShowSignIn) {
                settings.clearSession()
                goToSignIn()
            }
        }
    }

    private fun goToSignIn() {
        SignInActivity.launch(this)
        finish()
    }

    private fun checkUpdates(thenInstall: Boolean) {
        updateButton.isEnabled = false
        updateText.text = "Checking for updates…"
        scope.launch {
            try {
                val info = Updater.check(this@MainActivity)
                settings.lastUpdateCheck = System.currentTimeMillis()
                pendingUpdate = info
                if (info == null) {
                    updateText.text = "Flow ${Updater.installedVersion(this@MainActivity)} is up to date."
                    updateButton.text = "Check for updates"
                    updatesSub.text = "Flow ${Updater.installedVersion(this@MainActivity)} · up to date"
                } else {
                    updateText.text = "Version ${info.version} is available."
                    updateButton.text = "Download and install ${info.version}"
                    updatesSub.text = "Version ${info.version} is available"
                    updateButton.isEnabled = true
                    if (thenInstall) installUpdate(info)
                }
            } catch (error: Exception) {
                updateText.text = error.message ?: "Could not check for updates."
            } finally {
                updateButton.isEnabled = true
            }
        }
    }

    private fun installUpdate(info: UpdateInfo) {
        if (!packageManager.canRequestPackageInstalls()) {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            updateText.text = "Allow Flow to install updates, come back, then tap again."
            return
        }
        updateButton.isEnabled = false
        scope.launch {
            try {
                val ready = Updater.readyFile(this@MainActivity, info.version)
                val file = if (ready.exists() && settings.readyUpdate == info.version) ready else {
                    updateText.text = "Downloading ${info.version}…"
                    Updater.download(this@MainActivity, info)
                }
                settings.readyUpdate = info.version
                updateText.text = "Installing ${info.version}…"
                Updater.install(this@MainActivity, file)
            } catch (error: Exception) {
                updateText.text = error.message ?: "Could not install the update."
            } finally {
                updateButton.isEnabled = true
            }
        }
    }

    // ---------- account ----------

    /** Rebuilds the ACCOUNT card for the current state: signed out (email + OTP) or signed in. */
    private fun renderAccount() {
        val card = accountBody
        while (card.childCount > 1) card.removeViewAt(1) // keep the section title
        (apiStatus.parent as? LinearLayout)?.removeView(apiStatus)
        (testProgress.parent as? LinearLayout)?.removeView(testProgress)
        apiStatus.setTextColor(MUTED)
        apiStatus.textSize = 15f
        apiStatus.setPadding(0, 10.dp, 0, 4.dp)
        if (settings.isLoggedIn()) {
            card.label("Signed in as ${settings.accountEmail}. All AI requests go through AiMagicBackend. Tokens are stored encrypted in Android Keystore.")
            card.button("Test gateway connection", primary = true) {
                testProgress.visibility = View.VISIBLE
                apiStatus.text = "Checking..."
                scope.launch {
                    try {
                        val saved = withContext(Dispatchers.IO) { settings.gatewayCredentials() }
                        if (saved == null) { handleSignedOut("Session ended. Sign in again."); return@launch }
                        apiStatus.text = withTimeout(12_000) { testGatewayConnection(saved) { step -> apiStatus.text = step } }
                    } catch (error: Exception) {
                        apiStatus.text = error.message ?: "Gateway test failed."
                    } finally { testProgress.visibility = View.GONE }
                }
            }
            card.addView(apiStatus)
            card.addView(testProgress)
            card.button("Sign out") { signOut() }
        }
    }

    /** Revokes the session on the server (best effort), then always clears local state. */
    private fun signOut() {
        apiStatus.text = "Signing out..."
        scope.launch {
            val saved = withContext(Dispatchers.IO) { settings.gatewayCredentials() }
            val refresh = saved?.refreshToken
            if (saved != null && !refresh.isNullOrBlank()) {
                try {
                    withTimeout(10_000) { GatewayAuthClient.logout(saved.baseUrl, refresh, saved.installationId) }
                } catch (_: Exception) { /* offline: still sign out locally */ }
            }
            handleSignedOut("Signed out.")
        }
    }

    private fun handleSignedOut(message: String) {
        dashRefresh.begin()
        dashJob?.cancel()
        dashboard = null
        dashInstallation = null
        cachedDashboard = null
        settings.clearSession()
        goToSignIn() // sign-out and expired sessions both land on the sign-in screen
    }

    // ---------- dashboard ----------

    /** A small stat tile: a big number over a grey caption. */
    private fun LinearLayout.tile(value: String, caption: String, last: Boolean = false) {
        val box = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(8.dp, 14.dp, 8.dp, 14.dp)
            background = GradientDrawable().apply { setColor(getColor(R.color.ds_secondary)); cornerRadius = 14.dp.toFloat() }
            addView(TextView(this@MainActivity).apply {
                text = value; textSize = 22f; setTextColor(TEXT); typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply { text = caption; textSize = 12f; setTextColor(MUTED); gravity = Gravity.CENTER })
        }
        addView(box, LinearLayout.LayoutParams(0, -2, 1f).apply { if (!last) marginEnd = 8.dp })
    }

    /** A labelled bar: name on the left, count on the right, a coloured meter under them. */
    private fun LinearLayout.meterRow(name: String, valueText: String, fraction: Float, tint: Int = getColor(R.color.ds_primary)) {
        val line = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        line.addView(TextView(this@MainActivity).apply { text = name; textSize = 14f; setTextColor(TEXT) }, LinearLayout.LayoutParams(0, -2, 1f))
        line.addView(TextView(this@MainActivity).apply { text = valueText; textSize = 13f; setTextColor(MUTED) })
        addView(line, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 12.dp })
        addView(MeterBarView(this@MainActivity).apply { this.fraction = fraction; this.tint = tint },
            LinearLayout.LayoutParams(-1, 8.dp).apply { topMargin = 5.dp })
    }

    private fun renderDashboard() {
        if (::homeDash.isInitialized) renderHome()
        if (::usageDash.isInitialized) renderUsageCards()
    }

    private fun renderHome() {
        homeDash.removeAllViews()
        val data = dashboard.takeIf { dashInstallation == settings.installationId }
        val quotaCard = homeDash.section("WEB DAILY QUOTA")
        if (data == null) { quotaCard.label(dashStatus); return }
        if (DashboardFeed.QUOTA in data.stale) quotaCard.label("Refresh failed. Showing last loaded quota.")
        val quota = data.quota
        if (quota != null) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val ring = QuotaRingView(this).apply {
                fraction = quota.fraction
                big = quota.limit?.let { quota.used.toString() } ?: "Unlimited"
                small = if (quota.limit != null) "of ${quota.limit} today" else "no daily limit"
            }
            row.addView(ring, LinearLayout.LayoutParams(150.dp, 150.dp))
            val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16.dp, 0, 0, 0) }
            side.addView(TextView(this).apply {
                text = quota.plan.replaceFirstChar(Char::uppercase) + " plan"; textSize = 17f; setTextColor(TEXT)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
            side.addView(TextView(this).apply {
                text = quota.remaining?.let { "$it requests left" } ?: "No daily limit"
                textSize = 14f; setTextColor(if (quota.fraction >= 0.9f) getColor(R.color.ds_error_text) else MUTED); setPadding(0, 4.dp, 0, 0)
            })
            DashboardLogic.resetText(quota.resetInSeconds)?.let {
                side.addView(TextView(this).apply { text = it; textSize = 13f; setTextColor(MUTED); setPadding(0, 2.dp, 0, 0) })
            }
            row.addView(side, LinearLayout.LayoutParams(0, -2, 1f))
            quotaCard.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8.dp })
        } else quotaCard.label("Quota is not available right now.")

        if (DashboardFeed.MONTH in data.stale) homeDash.label("Refresh failed. Showing last loaded monthly usage.")
        if (data.monthJustStarted) homeDash.label("The local month just started. Refresh shortly for usage.")
        val month = data.month
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tiles.tile((month?.requestCount ?: month?.totalEvents)?.toString() ?: "–",
            if (month?.requestCount != null) "requests this local month" else "attempts this local month")
        val tokenUsage = month?.tokenCoverage()
        val tokenTotals = listOfNotNull(
            tokenUsage?.observed?.total?.let { "${DashboardLogic.compact(it)} obs." },
            tokenUsage?.estimated?.total?.let { "${DashboardLogic.compact(it)} est." },
        )
        tiles.tile(tokenTotals.joinToString(" / ").ifEmpty { "-" },
            if (tokenUsage?.partial == true) "partial token usage" else "reported monthly tokens")
        tiles.tile(month?.requestOutcomes?.successPercent?.let { "$it%" } ?: "–", "succeeded this local month", last = true)
        homeDash.addView(tiles, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 18.dp })
        if (tokenUsage != null) tokenCoverageNotice(tokenUsage)?.let { homeDash.label(it, 12f) }

        val week = homeDash.section("LAST 7 DAYS")
        if (DashboardFeed.HISTORY in data.stale) week.label("Refresh failed. Showing last loaded attempt history.")
        val days = data.week.days
        if (data.events == null) week.label("Attempt history is unavailable.")
        else if (!data.week.complete) week.label("Attempt history is incomplete. Counts may be lower than actual usage.")
        if (days.all { it.second == 0 }) {
            if (data.week.complete) week.label("No attempts in the last week. Dictate something and it shows up here.")
        } else {
            week.addView(DayBarsView(this).apply { set(days) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8.dp })
            week.label("${days.sumOf { it.second }} recent attempts in the last 7 days.", 12f)
        }
    }

    private fun tokenCoverageNotice(tokens: TokenCoverage): String? = when {
        tokens.partial -> "${tokens.missing} attempts lack usage measurements; figures are partial."
        !tokens.known && (tokens.missing ?: 0) > 0 -> "Token usage unavailable: ${tokens.missing} attempts lack usage measurements."
        !tokens.known && tokens.missing == null -> "The server did not provide token counts or coverage."
        !tokens.known -> "No token counts were reported."
        tokens.missing == null -> "The server did not provide token coverage."
        tokens.observed.total == null && tokens.estimated.total == null -> "No token total was reported."
        else -> null
    }

    private fun renderUsageCards() {
        usageDash.removeAllViews()
        val data = dashboard.takeIf { dashInstallation == settings.installationId }
        if (data == null) { usageDash.section("YOUR USAGE").label(dashStatus); return }
        val apps = usageDash.section("BY APP · LAST 30 DAYS")
        if (DashboardFeed.SERVICES in data.stale) apps.label("Refresh failed. Showing last loaded app usage.")
        val used = data.services?.filter { it.requests > 0 }
        if (used == null) apps.label("App usage is unavailable.")
        else if (used.isEmpty()) apps.label("No activity yet.")
        else {
            val peak = used.maxOf { it.requests }.coerceAtLeast(1)
            val palette = intArrayOf(R.color.ds_primary, R.color.ds_success, R.color.ds_warning, R.color.ds_info)
            used.sortedByDescending { it.requests }.forEachIndexed { i, s ->
                val failed = if (s.failed > 0) " · ${s.failed} failed" else ""
                apps.meterRow(s.label, "${s.requests} ${s.countLabel}$failed", s.requests.toFloat() / peak, getColor(palette[i % palette.size]))
            }
        }
        if (data.month == null) usageDash.section("TOKENS THIS LOCAL MONTH").label(
            if (data.monthJustStarted) "The local month just started. Refresh shortly for usage." else "Monthly usage is unavailable.",
        )
        data.month?.let { month ->
            val tokenCard = usageDash.section("TOKENS THIS LOCAL MONTH")
            if (DashboardFeed.MONTH in data.stale) tokenCard.label("Refresh failed. Showing last loaded monthly usage.")
            val tokens = month.tokenCoverage()
            fun showSource(source: String, counts: ReportedTokens) {
                val measurements = listOfNotNull(
                    counts.input?.let { "${DashboardLogic.compact(it)} sent" },
                    counts.output?.let { "${DashboardLogic.compact(it)} received" },
                    counts.total?.let { "${DashboardLogic.compact(it)} total" },
                )
                if (measurements.isNotEmpty()) tokenCard.label("$source: ${measurements.joinToString(", ")}")
            }
            showSource("Observed", tokens.observed)
            showSource("Estimated", tokens.estimated)
            tokenCoverageNotice(tokens)?.let { tokenCard.label(it, 12f) }
        }
        val recent = usageDash.section("RECENT ATTEMPTS")
        if (DashboardFeed.HISTORY in data.stale) recent.label("Refresh failed. Showing last loaded recent attempts.")
        if (data.events == null) recent.label("Recent attempts are unavailable.")
        else if (data.events.isEmpty()) recent.label("No attempts yet. Dictate something and it shows up here.")
        data.events.orEmpty().take(12).forEach { e ->
            val good = e.status.equals("SUCCEEDED", ignoreCase = true)
            val bad = e.status.equals("FAILED", ignoreCase = true)
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 9.dp, 0, 9.dp) }
            line.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(getColor(if (good) R.color.ds_success else if (bad) R.color.ds_destructive else R.color.ds_warning))
                }
            }, LinearLayout.LayoutParams(9.dp, 9.dp).apply { marginEnd = 12.dp })
            val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            text.addView(TextView(this).apply { this.text = DashboardLogic.operationLabel(e.operation); textSize = 15f; setTextColor(TEXT) })
            text.addView(TextView(this).apply {
                this.text = DashboardLogic.timeText(e.occurredAt, java.time.ZoneId.systemDefault()); textSize = 12f; setTextColor(MUTED)
            })
            line.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            val tokens = e.usage?.totalTokens?.takeIf { it > 0 }?.let { "${DashboardLogic.compact(it)} tokens" }
            line.addView(TextView(this).apply {
                this.text = listOfNotNull(tokens, e.latencyMs?.let { "${it} ms" }).joinToString(" · ")
                textSize = 12f; setTextColor(MUTED)
            })
            recent.addView(line, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun usagePage() = page {
        label(settings.accountEmail.let { if (it.isBlank()) "Signed in" else "Signed in as $it" })
        usageDash = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        addView(usageDash, LinearLayout.LayoutParams(-1, -2))
        button("Refresh usage", primary = true) { loadServerUsage(force = true) }
        val usage = section("THIS PHONE, THIS LOCAL MONTH")
        usageText = usage.label("")
        usage.label("Estimated speech price per hour (US$). Adjust it to match your plan.")
        val rate = EditText(this@MainActivity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(settings.sttUsdPerHour.toString())
            styleField()
        }
        usage.addView(rate)
        usage.button("Save price", primary = true) {
            val value = rate.text.toString().toFloatOrNull()
            if (value == null || value < 0f) toast("Enter a price like 0.54.")
            else { settings.sttUsdPerHour = value; toast("Price saved."); refreshStatus() }
        }
        renderDashboard()
    }

    private fun loadServerUsage(force: Boolean = true) {
        if (!force && dashboard != null && dashInstallation == settings.installationId && System.currentTimeMillis() - lastDashLoad < 20_000) return
        val request = dashRefresh.begin()
        val installation = settings.installationId
        fun stillCurrent() = dashRefresh.accepts(request, installation, settings.installationId)
        dashJob?.cancel()
        if (dashInstallation != installation) cachedDashboard = null
        dashboard = null
        dashStatus = "Loading your usage."
        renderDashboard()
        dashJob = scope.launch {
            val saved = withContext(Dispatchers.IO) { settings.gatewayCredentials() }
            if (!stillCurrent() || (saved != null && saved.installationId != installation)) return@launch
            if (saved == null) { dashStatus = "Sign in to see your usage."; renderDashboard(); return@launch }
            if (dashboard == null) { dashStatus = "Loading your usage…"; renderDashboard() }
            try {
                val data = DashboardLogic.load(saved)
                if (!stillCurrent()) return@launch
                dashboard = data.withCachedUnavailable(cachedDashboard)
                cachedDashboard = dashboard
                dashInstallation = saved.installationId
                lastDashLoad = System.currentTimeMillis()
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (!stillCurrent()) return@launch
                dashStatus = "Could not load usage."
                dashboard = DashboardData(null, null, null, null, UsageWeek(null, emptyList(), false))
                    .withCachedUnavailable(cachedDashboard)
                dashInstallation = saved.installationId
            }
            renderDashboard()
        }
    }

    private fun refreshStatus() {
        if (!::status.isInitialized) return
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val overlay = Settings.canDrawOverlays(this)
        val access = FlowAccessibilityService.active != null
        val hasSession = settings.isLoggedIn()
        val ready = mic && overlay && access && hasSession
        status.text = if (ready) "Ready. Tap the floating mic to dictate or ask."
            else listOfNotNull(
                "Allow the microphone".takeIf { !mic }, "Allow the floating bubble".takeIf { !overlay },
                "Turn on text insertion to type into fields (Ask works without it)".takeIf { !access },
            ).joinToString(" · ") + ". Open Settings, Permissions."
        status.setTextColor(getColor(if (ready) R.color.ds_success_text else R.color.ds_warning_text))
        val allowed = listOf(mic, overlay, access).count { it }
        permissionsSub.text = if (allowed == 3) "All allowed" else "$allowed of 3 allowed · action needed"
        permissionsSub.setTextColor(getColor(if (allowed == 3) R.color.ds_success_text else R.color.ds_warning_text))
        permission.text = if (mic) "✓ Microphone allowed" else "Allow microphone"
        overlayPermission.text = if (overlay) "✓ Floating bubble allowed" else "Allow floating bubble"
        accessPermission.text = if (access) "✓ Text insertion allowed" else "Allow text insertion"
        bubbleButton.text = if (FlowBubbleService.active != null) "Hide Flow mic" else "Show Flow mic"
        val unrestricted = (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        batteryStatus.text = if (unrestricted) "✓ Android lets Flow run in the background." else "Android may close Flow in the background."
        batteryStatus.setTextColor(getColor(if (unrestricted) R.color.ds_success_text else R.color.ds_warning_text))
        val used = settings.usage()
        val minutes = used.audioSeconds / 60
        val cost = used.audioSeconds / 3600 * settings.sttUsdPerHour
        usageText.text = "${used.dictations} dictations · ${"%.1f".format(minutes)} minutes of speech · about US$${"%.2f".format(cost)} for transcription (cleanup cost not counted)."
        if (::languageStatus.isInitialized) {
            val speech = Languages.all.firstOrNull { it.code == settings.language }?.label ?: "Auto-detect"
            languageStatus.text = "Speech language · $speech  ›"
            languageStatus.contentDescription = "Speech language: $speech. Tap to change."
        }
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()

    private fun LinearLayout.section(title: String): LinearLayout {
        val card = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dp, 16.dp, 18.dp, 18.dp)
            background = GradientDrawable().apply {
                setColor(getColor(R.color.ds_card))
                cornerRadius = 18.dp.toFloat()
                setStroke(1.dp, getColor(R.color.ds_border))
            }
            elevation = 1.dp.toFloat()
        }
        val heading = title.lowercase().split(Regex("\\s+")).joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
        card.label(heading, 17f).apply {
            setTextColor(TEXT)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding(0, 2.dp, 0, 8.dp)
        }
        addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 14.dp })
        return card
    }

    private fun EditText.styleField() {
        setTextColor(TEXT)
        setHintTextColor(MUTED)
        setPadding(12.dp, 10.dp, 12.dp, 10.dp)
        background = GradientDrawable().apply {
            setColor(getColor(R.color.ds_background))
            cornerRadius = 10.dp.toFloat()
            setStroke(1.dp, getColor(R.color.ds_input))
        }
    }

    private fun LinearLayout.label(text: String, size: Float = 15f): TextView = TextView(this@MainActivity).also {
        it.text = text
        it.textSize = size
        it.typeface = FONT_BODY
        it.setTextColor(if (size >= 18f) TEXT else MUTED)
        it.setPadding(0, 8.dp, 0, 6.dp)
        addView(it)
    }

    private fun LinearLayout.button(text: String, primary: Boolean = false, action: () -> Unit): Button = Button(this@MainActivity).also {
        it.text = text
        it.isAllCaps = false
        it.typeface = FONT_BODY
        it.setTextColor(getColor(if (primary) R.color.ds_primary_foreground else R.color.ds_secondary_foreground))
        val shape = if (primary) GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(getColor(R.color.ds_primary), getColor(R.color.ds_primary_glow)))
            else GradientDrawable().apply { setColor(getColor(R.color.ds_secondary)) }
        shape.apply {
            cornerRadius = 14.dp.toFloat()
            if (!primary) setStroke(1.dp, getColor(R.color.ds_border))
        }
        it.background = RippleDrawable(ColorStateList.valueOf(
            getColor(R.color.ds_shadow)), shape, null)
        if (primary) it.elevation = 2.dp.toFloat()
        it.setOnClickListener { action() }
        it.minimumHeight = 52.dp
        addView(it, LinearLayout.LayoutParams(-1, 52.dp).apply { topMargin = 10.dp })
    }

    /** Pill-style single choice, like the desktop settings' segmented control. */
    private fun LinearLayout.segmented(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        val buttons = labels.map { text ->
            Button(this@MainActivity).apply {
                this.text = text
                isAllCaps = false
                minHeight = 0
                minimumHeight = 0
            }
        }
        fun paint(current: Int) = buttons.forEachIndexed { index, button ->
            val on = index == current
            button.setTextColor(getColor(if (on) R.color.ds_primary_foreground else R.color.ds_secondary_foreground))
            button.background = GradientDrawable().apply {
                setColor(getColor(if (on) R.color.ds_primary else R.color.ds_secondary))
                cornerRadius = 10.dp.toFloat()
            }
            button.isSelected = on
        }
        buttons.forEachIndexed { index, button ->
            button.setOnClickListener { paint(index); onSelect(index) }
            row.addView(button, LinearLayout.LayoutParams(0, 44.dp, 1f).apply { marginEnd = if (index < buttons.lastIndex) 6.dp else 0 })
        }
        paint(selected)
        addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8.dp })
    }

    private fun LinearLayout.picker(labels: List<String>): Spinner = Spinner(this@MainActivity).also {
        it.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
        addView(it)
    }

    /** Calls [onPick] when the user chooses an item (not for the initial selection). */
    private fun Spinner.onItemSelected(onPick: (Int) -> Unit) {
        var first = true
        onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (first) { first = false; return }
                onPick(position)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    private fun LinearLayout.switchRow(text: String, on: Boolean, onChange: (Boolean) -> Unit) {
        addView(Switch(this@MainActivity).apply {
            this.text = text
            textSize = 16f
            setTextColor(TEXT)
            isChecked = on
            setPadding(0, 10.dp, 0, 10.dp)
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun LinearLayout.smallButton(text: String, action: () -> Unit) {
        addView(Button(this@MainActivity).apply {
            this.text = text
            isAllCaps = false
            minHeight = 0
            minimumHeight = 0
            setTextColor(TEXT)
            background = GradientDrawable().apply { setColor(getColor(R.color.ds_secondary)); cornerRadius = 10.dp.toFloat() }
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(0, 40.dp, 1f).apply { marginEnd = 6.dp })
    }
}
