package com.envi.wispr.paste

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.envi.wispr.R

/**
 * The short-lived, non-focusable "Added to dictionary" pill, owned by the paste service. Laid out like the
 * Mac's learned-word pill (`CorrectionLearnedPillView`, founder 2026-12-07): a book icon in a tinted disc,
 * the word large over a small "Added to dictionary", a tinted Undo and a quiet ×, and a countdown line
 * along the bottom edge while Undo can still be pressed. Undo hides the controls until the write answers,
 * then shows `"<word>" removed` or `Couldn't undo`; × closes it and keeps the word. Phases and timings:
 * [LearnedPillPhase] and [LearnedPillTiming].
 */
internal class DictionaryUndoNotice(private val service: AccessibilityService, private val main: Handler) {
    private var current: View? = null
    private var phase = LearnedPillPhase.OFFER
    private val expire = Runnable { close() }

    /** Read on main, like every other call here. */
    val isShowing: Boolean get() = current != null

    /** Whether the notice on screen is a Developer page preview rather than a real learn. Read on main. */
    var isPreview: Boolean = false
        private set

    /**
     * The same notice for the Developer page's preview. Its Undo never touches the dictionary: it reports
     * success at once, so the preview walks through the same `"<word>" removed` result. Returns whether it
     * is on screen.
     */
    fun showPreview(word: String): Boolean = show(word) { report -> report(true) }.also { isPreview = it }

    /**
     * Shows the pill for [word]. [undo] runs once, on main, when Undo is pressed; it must call its
     * `report` with whether the word was removed, on any thread, once the write has finished. Returns
     * whether the notice is on screen.
     */
    fun show(word: String, undo: (report: (removed: Boolean) -> Unit) -> Unit): Boolean {
        close()
        val density = service.resources.displayMetrics.density
        fun dp(value: Float) = (value * density + 0.5f).toInt()
        val semibold = Typeface.create(Typeface.DEFAULT, 600, false)

        val icon = ImageView(service).apply {
            setImageResource(R.drawable.ic_dictionary_book)
            setColorFilter(BrandPalette.LEARNED_ACCENT)
            val inset = dp(10f)
            setPadding(inset, inset, inset, inset)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(BrandPalette.LEARNED_ACCENT_WASH)
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val title = TextView(service).apply {
            text = word
            setTextColor(BrandPalette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = semibold
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(200f)
        }
        val subtitle = TextView(service).apply {
            text = service.getString(R.string.dictionary_added)
            setTextColor(BrandPalette.LEARNED_SECONDARY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        // A result is its own line rather than new text in [title]: a single-line ellipsized TextView whose
        // text grows keeps its old width in this window and cut "Kairav" removed to "Kai…" (emulator 2026-12-07).
        val result = TextView(service).apply {
            setTextColor(BrandPalette.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = semibold
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(240f)
            visibility = View.GONE
        }
        val words = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
            addView(subtitle)
            addView(result)
            contentDescription = service.getString(R.string.dictionary_added_announcement, word)
        }
        val undoButton = TextView(service).apply {
            text = service.getString(R.string.dictionary_undo)
            setTextColor(BrandPalette.LEARNED_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = semibold
            isSingleLine = true
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = GradientDrawable().apply {
                setColor(BrandPalette.LEARNED_ACCENT_WASH)
                cornerRadius = dp(12f).toFloat()
            }
        }
        val closeButton = ImageView(service).apply {
            setImageResource(R.drawable.ic_pill_close)
            setColorFilter(BrandPalette.LEARNED_SECONDARY_TEXT)
            val inset = dp(12f)
            setPadding(inset, inset, inset, inset)
            contentDescription = service.getString(R.string.dictionary_close_keep, word)
        }
        val controls = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(undoButton)
            addView(closeButton, LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { marginStart = dp(2f) })
        }
        // Undo and × get their room first; the word takes what is left, so a long word on a narrow screen
        // is shortened rather than pushing Undo off the card (Codex round 7).
        controls.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val screen = service.resources.displayMetrics.widthPixels - 2 * dp(LearnedPillLayout.SCREEN_MARGIN_DP)
        val wordRoom = LearnedPillLayout.room(
            available = screen - dp(12f + 6f + 36f + 12f + 16f) - controls.measuredWidth,
            cap = dp(200f),
            floor = dp(48f),
        )
        title.maxWidth = wordRoom
        subtitle.maxWidth = wordRoom
        val resultRoom = LearnedPillLayout.room(available = screen - dp(12f + 36f + 12f + 20f), cap = dp(240f), floor = dp(48f))
        result.maxWidth = resultRoom
        val row = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(10f), dp(6f), dp(10f))
            addView(icon, LinearLayout.LayoutParams(dp(36f), dp(36f)))
            addView(words, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(12f)
            })
            addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(16f)
            })
        }
        val accessibility = service.getSystemService(AccessibilityManager::class.java)
        val timeout = accessibility.getRecommendedTimeoutMillis(
            LearnedPillTiming.OFFER_MS, AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
        )
        val rail = CountdownRail(service, SystemClock.uptimeMillis(), timeout.toLong(), dp(3f).toFloat(), dp(1.5f).toFloat())
        val card = FrameLayout(service).apply {
            background = GradientDrawable().apply {
                setColor(BrandPalette.PILL_BACKGROUND)
                cornerRadius = 10_000f
                setStroke(dp(1f).coerceAtLeast(1), BrandPalette.LEARNED_RIM)
            }
            addView(row)
            addView(rail, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        fun render(next: LearnedPillPhase) {
            phase = next
            subtitle.visibility = if (next.showsSubtitle) View.VISIBLE else View.GONE
            controls.visibility = when {
                next.controlsLive -> View.VISIBLE
                next.controlsReserved -> View.INVISIBLE
                else -> View.GONE
            }
            undoButton.isEnabled = next.controlsLive
            closeButton.isEnabled = next.controlsLive
            rail.visibility = if (next.showsCountdown) View.VISIBLE else View.GONE
            when (next) {
                LearnedPillPhase.REMOVED -> {
                    // Shorten the word alone, so "removed" always shows (Codex round 7).
                    val frame = result.paint.measureText(service.getString(R.string.dictionary_removed, ""))
                    val fitted = TextUtils.ellipsize(word, result.paint, (resultRoom - frame).coerceAtLeast(0f), TextUtils.TruncateAt.END)
                    result.text = service.getString(R.string.dictionary_removed, fitted)
                    result.setTextColor(BrandPalette.TEXT)
                }
                LearnedPillPhase.COULD_NOT_UNDO -> {
                    result.text = service.getString(R.string.dictionary_could_not_undo)
                    result.setTextColor(BrandPalette.LEARNED_ERROR)
                }
                LearnedPillPhase.OFFER, LearnedPillPhase.PENDING -> Unit
            }
            val isResult = next == LearnedPillPhase.REMOVED || next == LearnedPillPhase.COULD_NOT_UNDO
            title.visibility = if (isResult) View.GONE else View.VISIBLE
            result.visibility = if (isResult) View.VISIBLE else View.GONE
            if (isResult) words.contentDescription = result.text
            // With no controls on the right, the text needs the card's own end padding, not the controls' 6dp.
            row.setPaddingRelative(dp(12f), dp(10f), if (isResult) dp(20f) else dp(6f), dp(10f))
        }

        undoButton.setOnClickListener {
            if (current !== card || phase != LearnedPillPhase.OFFER) return@setOnClickListener
            render(LearnedPillPhase.PENDING)
            main.removeCallbacks(expire)
            main.postDelayed(expire, LearnedPillTiming.PENDING_CAP_MS)
            undo { removed ->
                main.post {
                    // A later pill, a close or a second answer must not be overwritten by this one.
                    if (current !== card || phase != LearnedPillPhase.PENDING) return@post
                    val outcome = LearnedPillPhase.afterUndo(removed)
                    render(outcome)
                    main.removeCallbacks(expire)
                    val dwell = if (outcome == LearnedPillPhase.REMOVED) LearnedPillTiming.REMOVED_MS else LearnedPillTiming.COULD_NOT_UNDO_MS
                    // "Time to take action" lengthens the result too, not just the offer (Codex round 7).
                    main.postDelayed(expire, accessibility.getRecommendedTimeoutMillis(dwell.toInt(), AccessibilityManager.FLAG_CONTENT_TEXT).toLong())
                }
            }
        }
        closeButton.setOnClickListener {
            if (current === card && phase == LearnedPillPhase.OFFER) close()
        }
        render(LearnedPillPhase.OFFER)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(64f)
            setTitle("Dictionary Undo")
        }
        if (runCatching { service.getSystemService(WindowManager::class.java).addView(card, params) }.isFailure) return false
        current = card
        main.postDelayed(expire, timeout.toLong())
        return true
    }

    fun close() {
        main.removeCallbacks(expire)
        isPreview = false
        phase = LearnedPillPhase.OFFER
        val view = current ?: return
        current = null
        runCatching { service.getSystemService(WindowManager::class.java).removeViewImmediate(view) }
    }
}

/**
 * The countdown line along the pill's bottom edge, climbing a little way up each end cap, filling left to
 * right in the Mac's spectrum (`SpectralRail`, without its blur bloom). Drawn from the clock at each frame,
 * not animated, so Android's "Remove animations" setting cannot make it jump to full: the line always says
 * how much of the Undo window is gone. It asks for frames only while it is visible and not yet full.
 */
private class CountdownRail(
    context: Context,
    private val startedAt: Long,
    private val totalMs: Long,
    lineWidth: Float,
    private val inset: Float,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = lineWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val full = Path()
    private val drawn = Path()
    private val measure = PathMeasure()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * Takes no room of its own: the card is sized by its row, and the card's FrameLayout then measures this
     * MATCH_PARENT child exactly to the card. A plain View would take the whole AT_MOST window instead.
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        fun exact(spec: Int) = if (MeasureSpec.getMode(spec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(spec) else 0
        setMeasuredDimension(exact(widthMeasureSpec), exact(heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val box = RectF(inset, inset, w - inset, h - inset)
        val radius = box.height() / 2f
        val climb = 28f
        full.reset()
        // Android angles run clockwise from +x, so the bottom of each cap is 90 degrees.
        full.arcTo(RectF(box.left, box.top, box.left + 2 * radius, box.bottom), 90f + climb, -climb, true)
        full.lineTo(box.right - radius, box.bottom)
        full.arcTo(RectF(box.right - 2 * radius, box.top, box.right, box.bottom), 90f, -climb, false)
        measure.setPath(full, false)
        paint.shader = LinearGradient(box.left, 0f, box.right, 0f, BrandPalette.LEARNED_SPECTRUM, null, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val fraction = LearnedPillTiming.railFraction(SystemClock.uptimeMillis() - startedAt, totalMs)
        drawn.reset()
        measure.getSegment(0f, measure.length * fraction, drawn, true)
        canvas.drawPath(drawn, paint)
        if (fraction < 1f && isShown) postInvalidateOnAnimation()
    }
}
