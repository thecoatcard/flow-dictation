package dev.flow.dictation

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The only screen shown while there is no valid session. Email, then a 6-digit code. The backend creates the
 * account on the first verified code, so signing in and signing up are the same flow. Tokens go straight into
 * the Keystore-backed [FlowSettings]; codes and tokens are never logged.
 */
class SignInActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var settings: FlowSettings

    // State that survives rotation (kept in fields) and process death (saved in the bundle).
    private var step = STEP_EMAIL
    private var email = ""
    private var code = ""
    private var referral = ""
    private var referralOpen = false
    private var cooldownUntil = 0L // wall-clock millis
    private var error: String? = null
    private var busy = false
    private var job: Job? = null

    private lateinit var stepHost: LinearLayout
    private lateinit var errorView: TextView
    private lateinit var primary: Button
    private lateinit var progress: ProgressBar
    private var resend: Button? = null
    private var codeField: EditText? = null

    private val night: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun color(id: Int) = resources.getColor(id, theme)
    private val Int.dp: Int get() = (this * resources.displayMetrics.density + 0.5f).toInt()

    private val tick = object : Runnable {
        override fun run() {
            updateResend()
            if (step == STEP_CODE && AuthFlow.cooldownRemaining(cooldownUntil, System.currentTimeMillis()) > 0) {
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = FlowSettings(this)
        if (settings.isLoggedIn()) { openApp(); return }
        savedInstanceState?.let {
            step = it.getInt("step", STEP_EMAIL)
            email = it.getString("email").orEmpty()
            code = it.getString("code").orEmpty()
            referral = it.getString("referral").orEmpty()
            referralOpen = it.getBoolean("referralOpen")
            cooldownUntil = it.getLong("cooldownUntil")
        }
        if (email.isEmpty()) email = settings.accountEmail
        if (step == STEP_CODE && !AuthFlow.isValidEmail(email)) step = STEP_EMAIL
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        buildUi()
        if (step == STEP_CODE) handler.post(tick)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        captureInputs()
        outState.putInt("step", step)
        outState.putString("email", email)
        outState.putString("code", code)
        outState.putString("referral", referral)
        outState.putBoolean("referralOpen", referralOpen)
        outState.putLong("cooldownUntil", cooldownUntil)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureInputs()
        buildUi() // rotation and day/night: rebuild from state, the in-flight request keeps running
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (step == STEP_CODE && !busy) useDifferentEmail() else super.onBackPressed()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    // ---------- UI ----------

    private fun buildUi() {
        val bg = color(R.color.ds_background)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.setBackgroundDrawable(ColorDrawable(bg))
        applySystemBarIcons()

        val glow = View(this).apply {
            background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = 260.dp.toFloat()
                val g = color(R.color.ds_primary_glow)
                val strong = Color.argb(if (night) 70 else 46, Color.red(g), Color.green(g), Color.blue(g))
                colors = intArrayOf(strong, Color.argb(0, Color.red(g), Color.green(g), Color.blue(g)))
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(16.dp, 24.dp, 16.dp, 24.dp)
            addView(wordmark(), LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = 20.dp })
            addView(buildCard(), LinearLayout.LayoutParams(cardWidth(), -2))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(FrameLayout(context).apply {
                addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }, ViewGroup.LayoutParams(-1, -1))
        }
        val root = FrameLayout(this).apply {
            addView(glow, FrameLayout.LayoutParams(560.dp, 560.dp, Gravity.CENTER))
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    v.setPadding(b.left, b.top, b.right, b.bottom)
                    WindowInsets.CONSUMED
                } else insets
            }
        }
        setContentView(root)
        root.requestApplyInsets()
        renderStep(animated = false)
    }

    private fun cardWidth(): Int {
        val screen = resources.displayMetrics.widthPixels
        return minOf(screen - 32.dp, 440.dp)
    }

    private fun applySystemBarIcons() {
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            // Reading decorView first installs the decor; insetsController is null-unsafe before that (crashed on Android 13).
            window.decorView
            window.insetsController?.setSystemBarsAppearance(if (night) 0 else mask, mask)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                if (night) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    private fun wordmark(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        contentDescription = "Flow by AiMagic"
        val badge = FrameLayout(context).apply {
            background = gradient(radius = 10.dp)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_mic)
                setColorFilter(color(R.color.ds_primary_foreground))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(22.dp, 22.dp, Gravity.CENTER))
        }
        addView(badge, LinearLayout.LayoutParams(36.dp, 36.dp))
        addView(TextView(context).apply {
            text = "Flow"
            textSize = 24f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(color(R.color.ds_foreground))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = 10.dp })
    }

    private fun buildCard(): View {
        stepHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        errorView = TextView(this).apply {
            textSize = 14f
            setTextColor(color(R.color.ds_error_text))
            setPadding(12.dp, 10.dp, 12.dp, 10.dp)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                cornerRadius = RADIUS.dp.toFloat()
                val d = color(R.color.ds_destructive)
                setColor(Color.argb(30, Color.red(d), Color.green(d), Color.blue(d)))
                setStroke(1.dp, d)
            }
        }
        primary = Button(this).apply {
            isAllCaps = false
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(color(R.color.ds_primary_foreground))
            stateListAnimator = null
            minHeight = 48.dp
            minimumHeight = 48.dp
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(60, 255, 255, 255)), gradient(RADIUS.dp), null,
            )
            setOnClickListener { onPrimary() }
        }
        progress = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(color(R.color.ds_primary_foreground))
            visibility = View.GONE
            contentDescription = "Working"
        }
        val primaryRow = FrameLayout(this).apply {
            addView(primary, FrameLayout.LayoutParams(-1, -2))
            addView(progress, FrameLayout.LayoutParams(22.dp, 22.dp, Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = 16.dp })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dp, 24.dp, 24.dp, 20.dp)
            elevation = 8.dp.toFloat()
            background = GradientDrawable().apply {
                cornerRadius = (RADIUS + 4).dp.toFloat()
                setColor(color(R.color.ds_card))
                setStroke(1.dp, color(R.color.ds_border))
            }
            addView(stepHost)
            addView(errorView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 12.dp })
            addView(primaryRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 16.dp })
            tag = primaryRow
        }
    }

    private fun renderStep(animated: Boolean) {
        val populate = {
            stepHost.removeAllViews()
            resend = null
            codeField = null
            if (step == STEP_EMAIL) populateEmailStep() else populateCodeStep()
            refreshState()
        }
        if (!animated) { populate(); return }
        stepHost.animate().alpha(0f).translationX(-16.dp.toFloat()).setDuration(110).withEndAction {
            populate()
            stepHost.translationX = 16.dp.toFloat()
            stepHost.animate().alpha(1f).translationX(0f).setDuration(180).start()
        }.start()
    }

    private fun populateEmailStep() {
        stepHost.addView(title("Sign in to Flow"))
        stepHost.addView(body("Dictate anywhere with your AiMagic account."), lp(top = 6))
        val field = field("Email address").apply {
            setText(email)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setAutofillHints(View.AUTOFILL_HINT_EMAIL_ADDRESS)
            addTextChangedListener(watcher { email = it; clearError() })
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_DONE) { onPrimary(); true } else false
            }
        }
        stepHost.addView(label("Email"), lp(top = 20))
        stepHost.addView(field, lp(top = 6, height = 48))
        stepHost.addView(
            body("New here? We create your account automatically.").apply { textSize = 13f },
            lp(top = 10),
        )
    }

    private fun populateCodeStep() {
        stepHost.addView(title("Check your email"))
        stepHost.addView(body("We sent a 6-digit code to $email."), lp(top = 6))
        val field = field("6-digit code").apply {
            codeField = this
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            gravity = Gravity.CENTER
            textSize = 26f
            letterSpacing = 0.35f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            // Paste friendly: keep only digits and never more than six, so "Your code is 123 456" works.
            filters = arrayOf(InputFilter { source, start, end, dest, ds, de ->
                val room = AuthFlow.OTP_LENGTH - (dest.length - (de - ds))
                AuthFlow.digitsOnly(source.subSequence(start, end).toString()).take(maxOf(room, 0))
            })
            setText(code)
            addTextChangedListener(watcher {
                code = it
                clearError()
                if (it.length == AuthFlow.OTP_LENGTH && !busy) submitCode()
            })
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_DONE) { onPrimary(); true } else false
            }
        }
        stepHost.addView(label("Verification code"), lp(top = 20))
        stepHost.addView(field, lp(top = 6, height = 56))

        val toggle = linkButton(if (referralOpen) "Hide referral code" else "Have a referral code?") {
            captureInputs()
            referralOpen = !referralOpen
            renderStep(animated = false)
        }
        stepHost.addView(toggle, lp(top = 6, height = 44, wrap = true))
        if (referralOpen) {
            stepHost.addView(field("Referral code (optional)").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_ACTION_DONE
                setText(referral)
                addTextChangedListener(watcher { referral = it })
                setOnEditorActionListener { _, action, _ ->
                    if (action == EditorInfo.IME_ACTION_DONE) { onPrimary(); true } else false
                }
            }, lp(top = 4, height = 48))
        }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        resend = linkButton("Resend code") { requestCode() }.also { row.addView(it, LinearLayout.LayoutParams(0, 44.dp, 1f)) }
        row.addView(linkButton("Use a different email") { useDifferentEmail() }, LinearLayout.LayoutParams(0, 44.dp, 1f))
        stepHost.addView(row, lp(top = 10))
        updateResend()

        field.post {
            field.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** Button label, enabled state and the error box for the current step. */
    private fun refreshState() {
        primary.text = when {
            busy && step == STEP_EMAIL -> "Sending code..."
            busy -> "Signing in..."
            step == STEP_EMAIL -> "Continue with email"
            else -> "Verify and sign in"
        }
        primary.isEnabled = !busy
        primary.alpha = if (busy) 0.75f else 1f
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        primary.contentDescription = primary.text
        errorView.text = error.orEmpty()
        errorView.visibility = if (error == null) View.GONE else View.VISIBLE
        updateResend()
    }

    private fun updateResend() {
        val button = resend ?: return
        val left = AuthFlow.cooldownRemaining(cooldownUntil, System.currentTimeMillis())
        button.isEnabled = left == 0 && !busy
        button.text = if (left > 0) "Resend code in ${left}s" else "Resend code"
        button.alpha = if (button.isEnabled) 1f else 0.55f
        button.contentDescription = button.text
    }

    // ---------- actions ----------

    private fun onPrimary() {
        if (busy) return
        if (step == STEP_EMAIL) requestCode() else submitCode()
    }

    private fun captureInputs() {
        // Values are mirrored by the text watchers; this keeps the latest if a watcher did not fire yet.
        codeField?.text?.toString()?.let { code = it }
    }

    private fun clearError() {
        if (error != null) { error = null; if (::errorView.isInitialized) { errorView.visibility = View.GONE } }
    }

    private fun useDifferentEmail() {
        job?.cancel()
        busy = false
        step = STEP_EMAIL
        code = ""
        error = null
        handler.removeCallbacks(tick)
        renderStep(animated = true)
    }

    private fun baseUrl(): String =
        runCatching { GatewayProtocol.normalizeBaseUrl(settings.gatewayBaseUrl) }
            .getOrDefault(FlowSettings.DEFAULT_GATEWAY_URL)

    /** Sends (or re-sends) the code. Success moves to the code step and starts the 60 second cooldown. */
    private fun requestCode() {
        if (busy) return
        val address = email.trim()
        if (!AuthFlow.isValidEmail(address)) {
            error = "Enter a valid email address."
            refreshState()
            return
        }
        email = address
        val wasEmailStep = step == STEP_EMAIL
        busy = true
        error = null
        refreshState()
        job = scope.launch {
            try {
                GatewayAuthClient.requestOtp(baseUrl(), address)
                cooldownUntil = System.currentTimeMillis() + AuthFlow.RESEND_COOLDOWN_SECONDS * 1000L
                busy = false
                step = STEP_CODE
                handler.removeCallbacks(tick)
                handler.post(tick)
                if (wasEmailStep) renderStep(animated = true) else refreshState()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                busy = false
                error = AuthFlow.friendlyError(e, verifying = false)
                refreshState()
            }
        }
    }

    private fun submitCode() {
        if (busy) return
        val digits = AuthFlow.digitsOnly(code)
        if (digits.length != AuthFlow.OTP_LENGTH) {
            error = "Enter the 6-digit code from your email."
            refreshState()
            return
        }
        busy = true
        error = null
        refreshState()
        val address = email
        val referralCode = referral.trim().ifEmpty { null }
        job = scope.launch {
            try {
                val base = baseUrl()
                val session = GatewayAuthClient.verifyOtpAndLogin(
                    base, address, digits, Updater.installedVersion(this@SignInActivity), referralCode,
                )
                withContext(Dispatchers.IO) { settings.saveInstallationSession(base, session, address) }
                openApp()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                busy = false
                error = AuthFlow.friendlyError(e, verifying = true)
                code = ""
                codeField?.setText("")
                refreshState()
                codeField?.requestFocus()
            }
        }
    }

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    // ---------- view helpers ----------

    private fun gradient(radius: Int) = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(color(R.color.ds_primary), color(R.color.ds_primary_glow)),
    ).apply { cornerRadius = radius.toFloat() }

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        contentDescription = hintText
        isSingleLine = true
        textSize = 16f
        setTextColor(color(R.color.ds_foreground))
        setHintTextColor(color(R.color.ds_muted_foreground))
        setPadding(14.dp, 0, 14.dp, 0)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), outline(color(R.color.ds_primary), 2))
            addState(intArrayOf(), outline(color(R.color.ds_border), 1))
        }
        highlightColor = Color.argb(70, Color.red(color(R.color.ds_primary)), Color.green(color(R.color.ds_primary)), Color.blue(color(R.color.ds_primary)))
    }

    private fun outline(stroke: Int, widthDp: Int) = GradientDrawable().apply {
        cornerRadius = RADIUS.dp.toFloat()
        setColor(color(R.color.ds_background))
        setStroke(widthDp.dp, stroke)
    }

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        textSize = 22f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(color(R.color.ds_foreground))
        if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }

    private fun body(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(color(R.color.ds_muted_foreground))
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(color(R.color.ds_foreground))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun linkButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 14f
        stateListAnimator = null
        minHeight = 0
        minimumHeight = 0
        setPadding(4.dp, 0, 4.dp, 0)
        setTextColor(color(R.color.ds_primary))
        background = RippleDrawable(ColorStateList.valueOf(color(R.color.ds_shadow)), null, ColorDrawable(Color.WHITE))
        setOnClickListener { action() }
    }

    private fun lp(top: Int = 0, height: Int = -2, wrap: Boolean = false) =
        LinearLayout.LayoutParams(if (wrap) -2 else -1, if (height > 0) height.dp else height).apply { topMargin = top.dp }

    private fun watcher(onChange: (String) -> Unit) = object : TextWatcher {
        override fun afterTextChanged(s: Editable?) = onChange(s?.toString().orEmpty())
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
    }

    companion object {
        private const val STEP_EMAIL = 0
        private const val STEP_CODE = 1
        private const val RADIUS = 10 // dp, the web --radius of 0.625rem

        /** Opens the sign-in screen as the only screen. Safe to call from a service. */
        fun launch(context: Context) {
            context.startActivity(
                Intent(context, SignInActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }
    }
}
