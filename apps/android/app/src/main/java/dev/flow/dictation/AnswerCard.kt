package dev.flow.dictation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The card that grows out of the floating mic. It shows either an answer from Ask (as big as the text needs, fading
 * after 15 seconds unless it is touched or read aloud) or the reminder at the front of the due queue (kept until it is
 * cleared, snoozed or closed). It never takes focus, so the keyboard and the user's app stay as they were. Text is
 * set as plain text only.
 *
 * [bubble] is the floating mic's rectangle on screen, which the card opens from.
 */
class AnswerCard(
    private val context: Context,
    private val windows: WindowManager,
    private val speaker: Speaker,
    private val bubble: () -> Rect?,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var card: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var speaking = false
    private var touching = false
    private var autoFade = true
    private val fade = Runnable { if (touching || speaking) arm(AFTER_TOUCH_MS) else dismiss(animated = true) }

    private val Int.dp: Int get() = (this * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val SHOW_MS = 8_000L // an answer fades by itself after this long if nobody is touching it
        private const val AFTER_TOUCH_MS = 5_000L // and this long after the last touch
    }

    private val SURFACE get() = context.getColor(R.color.ds_popover)
    private val EDGE get() = context.getColor(R.color.ds_border)
    private val ACCENT get() = context.getColor(R.color.ds_primary)
    private val OK get() = context.getColor(R.color.ds_success_text)
    private val TEXT get() = context.getColor(R.color.ds_foreground)
    private val MUTED get() = context.getColor(R.color.ds_muted_foreground)

    /** An answer from Ask. */
    fun show(answer: String) {
        val metrics = context.resources.displayMetrics
        val parts = Answer.split(answer)
        val hasCode = parts.any { it is Answer.Part.Code }
        val maxWidth = (metrics.widthPixels * if (hasCode) 0.84f else 0.72f).toInt()
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (hasCode) minimumWidth = maxWidth
            parts.forEach { part ->
                addView(when (part) {
                    is Answer.Part.Text -> text(part.text, 14.5f, TEXT).apply {
                        this.maxWidth = maxWidth
                        setTextIsSelectable(true)
                    }
                    is Answer.Part.Code -> codeBlock(part.lang, part.text)
                })
            }
        }
        // Long answers scroll inside the card instead of growing past the screen.
        val answerView = CappedScrollView(context, (metrics.heightPixels * 0.5f).toInt()).apply { addView(content) }
        val copyButton = tool(R.drawable.ic_copy, "Copy the answer") { view ->
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("Flow answer", answer))
            view.setImageResource(R.drawable.ic_done)
            view.setColorFilter(OK)
            handler.postDelayed({ view.setImageResource(R.drawable.ic_copy); view.setColorFilter(TEXT) }, 1200)
        }
        val speakButton = tool(R.drawable.ic_volume, "Read the answer aloud") { view ->
            if (speaking) {
                speaker.stop()
            } else {
                speaking = true
                view.setImageResource(R.drawable.ic_stop)
                view.setColorFilter(ACCENT)
                speaker.speak(Answer.spokenText(answer)) {
                    speaking = false
                    view.setImageResource(R.drawable.ic_volume)
                    view.setColorFilter(TEXT)
                    arm(AFTER_TOUCH_MS)
                }
            }
        }
        val tools = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(copyButton)
            addView(speakButton)
        }
        present(row(answerView, tools), fades = true)
    }

    /**
     * The reminder at the front of the queue: what it is, when it was due, and Snooze / Done / Later. The card stays until
     * the user chooses one. [total] is how many are waiting, so "1 of 3" tells them more are queued.
     */
    fun showReminder(text: String, meta: String, total: Int, onDone: () -> Unit, onSnooze: () -> Unit) {
        val metaView = text(if (total > 1) "$meta · 1 of $total" else meta, 12f, MUTED)
        val body = text(text, 15f, TEXT).apply {
            maxWidth = (context.resources.displayMetrics.widthPixels * 0.72f).toInt()
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(metaView)
            addView(body)
        }
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(pill("Later", filled = false) { dismiss(animated = true) })
            addView(pill("Snooze", filled = false) { onSnooze() })
            addView(pill("Done", filled = true) { onDone() })
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(column)
            addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 8.dp })
        }
        present(frame(root), fades = false)
    }

    /** Closes the card, now or with a short fade back toward the mic. */
    fun dismiss(animated: Boolean = false) {
        handler.removeCallbacks(fade)
        speaker.stop()
        speaking = false
        touching = false
        val view = card ?: return
        card = null
        if (animated && view.isAttachedToWindow) {
            view.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(420)
                .withEndAction { runCatching { windows.removeView(view) } }.start()
        } else {
            view.animate().cancel()
            runCatching { windows.removeView(view) }
        }
    }

    val isShowing: Boolean get() = card != null

    private fun arm(ms: Long) {
        handler.removeCallbacks(fade)
        if (card != null && autoFade) handler.postDelayed(fade, ms)
    }

    private fun text(value: String, size: Float, color: Int) = TextView(context).apply {
        text = value
        setTextColor(color)
        textSize = size
        setLineSpacing(0f, 1.12f)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = 2.dp; bottomMargin = 2.dp }
    }

    private fun row(content: View, tools: View) = frame(LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.TOP
        addView(content)
        addView(tools)
    })

    /** The glass card around [content]: the floating mic's surface, edge and shadow. Drag it anywhere to move it. */
    private fun frame(content: View): LinearLayout = object : LinearLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var originX = 0
        private var originY = 0
        private var dragging = false
        // The finger went down on code or text that can scroll: that gesture scrolls it, it does not move the card.
        private var onScrollable = false

        // Watches the touches without taking them: the countdown waits while a finger is on the card.
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { touching = true; handler.removeCallbacks(fade) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { touching = false; dragging = false; arm(AFTER_TOUCH_MS) }
            }
            return super.dispatchTouchEvent(event)
        }

        // A finger that moves takes the card over from the buttons and text, so it can be dragged from anywhere on it.
        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = event.rawX; downY = event.rawY; dragging = false; onScrollable = scrollableAt(this, event.rawX.toInt(), event.rawY.toInt()) }
                MotionEvent.ACTION_MOVE -> if (!dragging && !onScrollable && kotlin.math.hypot(event.rawX - downX, event.rawY - downY) > slop) {
                    dragging = beginDrag(this)
                    originX = params?.x ?: 0
                    originY = params?.y ?: 0
                    return dragging
                }
            }
            return dragging
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = event.rawX; downY = event.rawY; return true }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && kotlin.math.hypot(event.rawX - downX, event.rawY - downY) > slop) {
                        dragging = beginDrag(this)
                        originX = params?.x ?: 0
                        originY = params?.y ?: 0
                    }
                    if (dragging) moveTo(this, originX + (event.rawX - downX).toInt(), originY + (event.rawY - downY).toInt())
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
            }
            return true
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setPadding(18.dp, 10.dp, 10.dp, 10.dp)
        background = GradientDrawable().apply {
            setColor(SURFACE)
            cornerRadius = 24.dp.toFloat()
            setStroke(1.dp, EDGE)
        }
        elevation = 18.dp.toFloat()
        addView(content)
    }

    /** The card was opened against the screen's bottom or right edge; from the first drag on it is placed by its top-left corner. */
    private fun beginDrag(view: View): Boolean {
        val p = params ?: return false
        val at = IntArray(2).also { view.getLocationOnScreen(it) }
        p.gravity = Gravity.TOP or Gravity.START
        p.x = at[0]
        p.y = at[1]
        return true
    }

    private fun moveTo(view: View, x: Int, y: Int) {
        val p = params ?: return
        val (width, height) = screenSize()
        p.x = x.coerceIn(0, maxOf(0, width - view.width))
        p.y = y.coerceIn(0, maxOf(0, height - view.height))
        runCatching { windows.updateViewLayout(view, p) }
    }

    /** The whole screen, so a card can be dragged to any edge and never lost off it. */
    private fun screenSize(): Pair<Int, Int> =
        if (android.os.Build.VERSION.SDK_INT >= 30) windows.currentWindowMetrics.bounds.let { it.width() to it.height() }
        else android.util.DisplayMetrics().also { @Suppress("DEPRECATION") windows.defaultDisplay.getRealMetrics(it) }.let { it.widthPixels to it.heightPixels }

    /** A block of code: its language, a Copy button for just this code, and the code in a box that scrolls sideways. */
    private fun codeBlock(lang: String, code: String): View {
        val copy = TextView(context).apply {
            text = "Copy"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TEXT)
            setPadding(10.dp, 5.dp, 10.dp, 5.dp)
            background = GradientDrawable().apply { setColor(context.getColor(R.color.ds_card)); cornerRadius = 8.dp.toFloat() }
            contentDescription = "Copy the ${lang.ifEmpty { "code" }} code"
            setOnClickListener {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Flow code", code))
                text = "Copied"
                setTextColor(OK)
                handler.postDelayed({ text = "Copy"; setTextColor(TEXT) }, 1400)
            }
        }
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dp, 4.dp, 4.dp, 4.dp)
            setBackgroundColor(context.getColor(R.color.ds_accent))
            addView(TextView(context).apply {
                text = lang.ifEmpty { "code" }.lowercase()
                textSize = 11.5f
                setTextColor(MUTED)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(copy)
        }
        val body = TextView(context).apply {
            text = code
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setTextColor(TEXT)
            setPadding(12.dp, 10.dp, 12.dp, 10.dp)
            setHorizontallyScrolling(true)
        }
        val sideways = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(body)
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(context.getColor(R.color.ds_muted))
                cornerRadius = 10.dp.toFloat()
                setStroke(1.dp, EDGE)
            }
            clipToOutline = true
            addView(head, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(sideways, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = 6.dp; bottomMargin = 2.dp }
        }
    }

    /** True when something under the point can scroll, so a finger there scrolls it instead of moving the card. */
    private fun scrollableAt(view: View, x: Int, y: Int): Boolean {
        val box = Rect()
        if (!view.getGlobalVisibleRect(box) || !box.contains(x, y)) return false
        if (view is ViewGroup) for (i in view.childCount - 1 downTo 0) if (scrollableAt(view.getChildAt(i), x, y)) return true
        return view.canScrollVertically(1) || view.canScrollVertically(-1) ||
            view.canScrollHorizontally(1) || view.canScrollHorizontally(-1)
    }

    /** Opens [root] above the floating mic (below it near the top of the screen), growing out of the mic. */
    private fun present(root: View, fades: Boolean) {
        dismiss(animated = false)
        autoFade = fades
        val metrics = context.resources.displayMetrics
        val anchor = bubble()
        val below = anchor != null && anchor.centerY() < metrics.heightPixels * 0.3f
        val onRight = anchor == null || anchor.centerX() >= metrics.widthPixels / 2
        val gap = 10.dp
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = (if (below) Gravity.TOP else Gravity.BOTTOM) or (if (onRight) Gravity.END else Gravity.START)
            x = 12.dp
            y = if (anchor == null) 120.dp
                else if (below) anchor.bottom + gap
                else screenSize().second - anchor.top + gap
        }
        root.alpha = 0f
        if (runCatching { windows.addView(root, params) }.isFailure) return
        this.params = params
        card = root
        root.post {
            // Keep the whole card on screen: a tall card near the top or bottom is pulled back inside, never past an edge.
            val edge = 8.dp
            val limit = (screenSize().second - root.height - edge).coerceAtLeast(0)
            val floor = if (params.gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.TOP) minOf(edge, limit) else 0
            val fixedY = params.y.coerceIn(floor, limit)
            val open = {
                // Grow out of the mic: the pivot is the mic's centre, in the card's own coordinates.
                val at = IntArray(2).also { root.getLocationOnScreen(it) }
                root.pivotX = ((anchor?.centerX() ?: (at[0] + root.width)) - at[0]).toFloat()
                root.pivotY = ((anchor?.centerY() ?: (at[1] + root.height)) - at[1]).toFloat()
                root.scaleX = 0.2f
                root.scaleY = 0.2f
                root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(DecelerateInterpolator()).start()
            }
            if (fixedY != params.y) {
                params.y = fixedY
                runCatching { windows.updateViewLayout(root, params) }
                root.post(open) // measure the pivot after the card has moved
            } else {
                open()
            }
        }
        arm(SHOW_MS)
    }

    private fun pill(label: String, filled: Boolean, onClick: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        setTextColor(if (filled) context.getColor(R.color.ds_primary_foreground) else TEXT)
        background = GradientDrawable().apply {
            setColor(if (filled) ACCENT else context.getColor(R.color.ds_muted))
            cornerRadius = 18.dp.toFloat()
        }
        minHeight = 0
        minimumHeight = 0
        setPadding(16.dp, 0, 16.dp, 0)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, 36.dp).apply { marginStart = 8.dp }
        setOnClickListener { onClick() }
    }

    private fun tool(icon: Int, description: String, onClick: (ImageView) -> Unit) = ImageView(context).apply {
        setImageResource(icon)
        setColorFilter(TEXT)
        alpha = 0.8f
        contentDescription = description
        setPadding(7.dp, 7.dp, 7.dp, 7.dp)
        layoutParams = LinearLayout.LayoutParams(36.dp, 36.dp)
        setBackgroundResource(android.R.drawable.list_selector_background)
        setOnClickListener { onClick(this) }
    }
}


/** A scroll view that never grows taller than [maxHeight], so a long answer scrolls inside the card. */
private class CappedScrollView(context: Context, private val maxHeight: Int) : ScrollView(context) {
    init { isVerticalScrollBarEnabled = false }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
}
