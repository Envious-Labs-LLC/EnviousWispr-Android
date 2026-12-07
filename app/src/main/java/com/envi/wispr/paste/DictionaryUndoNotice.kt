package com.envi.wispr.paste

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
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
import android.graphics.drawable.InsetDrawable
import android.os.Handler
import android.os.SystemClock
import android.text.StaticLayout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.envi.wispr.R

/**
 * The short-lived, non-focusable "Added to dictionary" pill, owned by the paste service. Laid out like the
 * Mac's learned-word pill (`CorrectionLearnedPillView`, founder 2026-12-07): a book icon in a tinted disc,
 * the word large over a small "Added to dictionary", a tinted Undo and a quiet ×, and a countdown line
 * along the bottom edge while Undo can still be pressed. Undo hides the controls until the write answers,
 * then shows `Undone` or `Couldn't undo`; × closes it and keeps the word. Phases and timings:
 * [LearnedPillPhase] and [LearnedPillTiming].
 */
internal class DictionaryUndoNotice(private val service: AccessibilityService, private val main: Handler) {
    private companion object {
        const val TITLE_LINES = 2
        const val SUBTITLE_LINES = 3
    }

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
     * success at once, so the preview walks through the same `Undone` result. Returns whether it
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
            // Two lines, so a learned phrase like "New York Presbyterian" stays readable on a narrow phone
            // before the user chooses Undo (Codex round 14).
            maxLines = TITLE_LINES
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(200f)
        }
        val subtitle = TextView(service).apply {
            text = service.getString(R.string.dictionary_added)
            setTextColor(BrandPalette.LEARNED_SECONDARY_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            // Up to three lines with hyphens, so the largest font size on a 320dp phone still shows the whole
            // label: there "dictionary" alone is wider than its room (Codex rounds 10 and 11).
            maxLines = SUBTITLE_LINES
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_FULL
            ellipsize = TextUtils.TruncateAt.END
        }
        // A result is its own line rather than new text in [title]: a single-line ellipsized TextView whose
        // text grows keeps its old width in this window and cut a longer result short (emulator 2026-12-07).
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
        // Button and ImageButton, not TextView and ImageView, so TalkBack names them as buttons (Codex round 12).
        val undoButton = Button(service).apply {
            isAllCaps = false
            stateListAnimator = null
            text = service.getString(R.string.dictionary_undo)
            setTextColor(BrandPalette.LEARNED_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = semibold
            isSingleLine = true
            gravity = Gravity.CENTER
            // A 48dp-tall tap target around a 36dp tinted chip: the inset keeps the Mac's compact look while
            // the whole 48dp responds (Android's minimum touch target, Codex round 9).
            // The Button style's own minimums (88dp wide) would widen the chip; ours are the 48dp target.
            minimumWidth = 0
            minimumHeight = 0
            minHeight = dp(48f)
            minWidth = dp(48f)
            setPadding(dp(14f), 0, dp(14f), 0)
            background = InsetDrawable(
                GradientDrawable().apply {
                    setColor(BrandPalette.LEARNED_ACCENT_WASH)
                    cornerRadius = dp(12f).toFloat()
                },
                0, dp(6f), 0, dp(6f),
            )
        }
        val closeButton = ImageButton(service).apply {
            background = null
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(R.drawable.ic_pill_close)
            // A tint list, not a colour filter: the ImageButton style's own tint would otherwise win.
            imageTintList = android.content.res.ColorStateList.valueOf(BrandPalette.LEARNED_SECONDARY_TEXT)
            val inset = dp(16f)
            setPadding(inset, inset, inset, inset)
            contentDescription = service.getString(R.string.dictionary_close_keep, word)
        }
        val controls = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(undoButton)
            addView(closeButton, LinearLayout.LayoutParams(dp(48f), dp(48f)))
        }
        val shape = GradientDrawable().apply {
            setColor(BrandPalette.PILL_BACKGROUND)
            cornerRadius = 10_000f
            setStroke(dp(1f).coerceAtLeast(1), BrandPalette.LEARNED_RIM)
        }
        val top = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(icon, LinearLayout.LayoutParams(dp(36f), dp(36f)))
            addView(words, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(12f)
            })
        }
        val controlsParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lateinit var row: LinearLayout
        lateinit var rail: CountdownRail
        // Undo and × get their room first and the words take what is left, at every layout, from the width
        // the window actually has, so a long word on a narrow or just-rotated screen is shortened rather than
        // pushing Undo off the card (Codex rounds 7 and 8). When even a single word of the learned phrase or of
        // "Added to dictionary" has no room beside them (the largest font on a narrow phone), Undo and × move to a second line under
        // the words, full size, and the capsule becomes a rounded card (Codex round 13).
        fun fitTo(windowWidth: Int) {
            controls.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val usable = windowWidth - 2 * dp(LearnedPillLayout.SCREEN_MARGIN_DP)
            val beside = usable - dp(12f + 4f + 36f + 12f + 16f) - controls.measuredWidth
            // Lay the text out the way its TextView will, and stack only when it would not fit beside the
            // controls in its allowed lines: word widths alone missed a phrase whose words fit one by one but
            // not in two lines (Codex round 15).
            fun fits(view: TextView, width: Int, lines: Int): Boolean {
                if (width <= 0) return false
                val text = view.text
                val layout = StaticLayout.Builder.obtain(text, 0, text.length, view.paint, width)
                    .setBreakStrategy(view.breakStrategy)
                    .setHyphenationFrequency(view.hyphenationFrequency)
                    .build()
                return layout.lineCount <= lines && (0 until layout.lineCount).all { layout.getLineWidth(it) <= width }
            }
            val besideRoom = beside.coerceAtMost(dp(200f))
            val stacked = !(fits(title, besideRoom, TITLE_LINES) && fits(subtitle, besideRoom, SUBTITLE_LINES))
            // Stacked, the words reach the card's right side, so they keep the result state's end gap.
            val topEnd = if (stacked) dp(16f) else 0
            if (top.paddingEnd != topEnd) top.setPaddingRelative(0, 0, topEnd, 0)
            row.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            row.gravity = if (stacked) Gravity.START else Gravity.CENTER_VERTICAL
            controlsParams.gravity = if (stacked) Gravity.END else Gravity.CENTER_VERTICAL
            controlsParams.marginStart = if (stacked) 0 else dp(16f)
            // A start margin reaches measuring only once resolved into a left or right margin.
            controlsParams.resolveLayoutDirection(row.layoutDirection)
            val corner = if (stacked) dp(28f).toFloat() else 10_000f
            if (shape.cornerRadius != corner) shape.cornerRadius = corner
            rail.capRadius = corner
            val wordRoom = LearnedPillLayout.room(
                available = if (stacked) usable - dp(12f + 4f + 36f + 12f + 16f) else beside,
                // Stacked, the words take the room the controls gave up, not the side-by-side cap (Codex round 16).
                cap = if (stacked) Int.MAX_VALUE else dp(200f),
                floor = dp(48f),
            )
            if (title.maxWidth != wordRoom) title.maxWidth = wordRoom
            if (subtitle.maxWidth != wordRoom) subtitle.maxWidth = wordRoom
            val resultRoom = LearnedPillLayout.room(available = usable - dp(12f + 36f + 12f + 20f), cap = dp(240f), floor = dp(48f))
            if (result.maxWidth != resultRoom) result.maxWidth = resultRoom
        }
        // The width the overlay really gets: the screen less side navigation bars and cutouts, as the recorder
        // measures it (Codex round 15).
        fun usableWidth(): Int {
            val metrics = service.getSystemService(WindowManager::class.java).currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout(),
            )
            return metrics.bounds.width() - insets.left - insets.right
        }
        row = FittingRow(service, roomWanted = { usableWidth() - 2 * dp(LearnedPillLayout.SCREEN_MARGIN_DP) }) { fitTo(usableWidth()) }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(4f), dp(4f), dp(4f))
            addView(top)
            addView(controls, controlsParams)
        }
        val accessibility = service.getSystemService(AccessibilityManager::class.java)
        val timeout = accessibility.getRecommendedTimeoutMillis(
            LearnedPillTiming.OFFER_MS, AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
        )
        rail = CountdownRail(service, SystemClock.uptimeMillis(), timeout.toLong(), dp(3f).toFloat(), dp(1.5f).toFloat())
        val card = FrameLayout(service).apply {
            background = shape
            addView(row)
            addView(rail, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(64f)
            setTitle("Dictionary Undo")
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
                // "Undone", not "<word> removed": the learned correction is what goes, and the word itself stays
                // when it is also in My Words (the Mac says "removed" only for a word the learn added; Codex round 10).
                LearnedPillPhase.UNDONE -> {
                    result.text = service.getString(R.string.dictionary_undone)
                    result.setTextColor(BrandPalette.TEXT)
                    words.contentDescription = service.getString(R.string.dictionary_undone_announcement, word)
                    announce(words.contentDescription)
                }
                LearnedPillPhase.COULD_NOT_UNDO -> {
                    result.text = service.getString(R.string.dictionary_could_not_undo)
                    result.setTextColor(BrandPalette.LEARNED_ERROR)
                    words.contentDescription = service.getString(R.string.dictionary_could_not_undo_announcement, word)
                    announce(words.contentDescription)
                }
                // TalkBack must not keep saying "Undo available" once Undo is pressed (Codex round 9).
                LearnedPillPhase.PENDING -> words.contentDescription = service.getString(R.string.dictionary_undo_pending_announcement, word)
                LearnedPillPhase.OFFER -> Unit
            }
            val isResult = next == LearnedPillPhase.UNDONE || next == LearnedPillPhase.COULD_NOT_UNDO
            title.visibility = if (isResult) View.GONE else View.VISIBLE
            result.visibility = if (isResult) View.VISIBLE else View.GONE
            // With no controls on the right, the text needs the card's own end padding, not the controls' 6dp.
            // The 48dp controls set the height while they hold their room; without them the 36dp icon does. The
            // vertical padding evens the two out so the card keeps one height through every phase.
            val vertical = if (isResult) dp(10f) else dp(4f)
            row.setPaddingRelative(dp(12f), vertical, if (isResult) dp(20f) else dp(4f), vertical)
            // Once Undo is pressed there is nothing left to tap, so taps fall through to the app beneath
            // for the rest of the pill's life (Codex round 8).
            val touchFlags = if (next.controlsLive) baseFlags else baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            if (params.flags != touchFlags) {
                params.flags = touchFlags
                if (current === card) runCatching { service.getSystemService(WindowManager::class.java).updateViewLayout(card, params) }
            }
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
                    val dwell = if (outcome == LearnedPillPhase.UNDONE) LearnedPillTiming.UNDONE_MS else LearnedPillTiming.COULD_NOT_UNDO_MS
                    // "Time to take action" lengthens the result too, not just the offer (Codex round 7).
                    main.postDelayed(expire, accessibility.getRecommendedTimeoutMillis(dwell.toInt(), AccessibilityManager.FLAG_CONTENT_TEXT).toLong())
                }
            }
        }
        closeButton.setOnClickListener {
            if (current === card && phase == LearnedPillPhase.OFFER) close()
        }
        render(LearnedPillPhase.OFFER)

        if (runCatching { service.getSystemService(WindowManager::class.java).addView(card, params) }.isFailure) return false
        current = card
        main.postDelayed(expire, timeout.toLong())
        return true
    }

    /**
     * Speaks a result through TalkBack directly. After Undo the pill stops taking touches, and Android leaves a
     * non-touchable, non-focusable window out of what TalkBack reads, so its live region alone could stay
     * silent (Codex round 11).
     */
    private fun announce(text: CharSequence) {
        val manager = service.getSystemService(AccessibilityManager::class.java)
        if (!manager.isEnabled) return
        @Suppress("DEPRECATION")
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT).apply {
            packageName = service.packageName
            className = DictionaryUndoNotice::class.java.name
            this.text.add(text)
        }
        runCatching { manager.sendAccessibilityEvent(event) }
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
 * A row that runs [fit] before each measure, so its text makes room for the controls at the screen's
 * current width, rotation included. [fit] reads the screen, not the measure spec: Android first measures
 * a WRAP_CONTENT window at a narrower trial width, and fitting to that left the word cut short in a card
 * that then grew to full width (emulator 2026-12-07).
 */
private class FittingRow(
    context: Context,
    private val roomWanted: () -> Int,
    private val fit: () -> Unit,
) : LinearLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        fit()
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        // Offered less than the room [fit] planned for (Android's narrower trial width for a WRAP_CONTENT
        // window), say so: the window then measures again at full width instead of keeping a size at which
        // the learned phrase was cut short (Codex round 17).
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            MeasureSpec.getSize(widthMeasureSpec) < roomWanted()
        ) {
            setMeasuredDimension(measuredWidthAndState or MEASURED_STATE_TOO_SMALL, measuredHeightAndState)
        }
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
    /** The card's corner radius: the line climbs its end caps along this curve. */
    var capRadius = Float.MAX_VALUE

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
        val radius = minOf(box.height() / 2f, capRadius - inset)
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
        // With "Remove animations" on, the line steps once a second instead of moving every frame, and still
        // says how much of the Undo window is gone (Codex round 13).
        val animating = ValueAnimator.areAnimatorsEnabled()
        val elapsed = SystemClock.uptimeMillis() - startedAt
        val fraction = LearnedPillTiming.railFraction(if (animating) elapsed else elapsed / 1_000 * 1_000, totalMs)
        drawn.reset()
        measure.getSegment(0f, measure.length * fraction, drawn, true)
        canvas.drawPath(drawn, paint)
        if (fraction < 1f && isShown) {
            if (animating) postInvalidateOnAnimation() else postInvalidateDelayed(1_000 - elapsed % 1_000)
        }
    }
}
