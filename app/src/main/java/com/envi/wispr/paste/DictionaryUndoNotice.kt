package com.envi.wispr.paste

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.envi.wispr.R

/** A short-lived, non-focusable notice owned by the paste service. */
internal class DictionaryUndoNotice(private val service: AccessibilityService, private val main: Handler) {
    private var current: View? = null
    private val expire = Runnable { close() }

    /** Read on main, like every other call here. */
    val isShowing: Boolean get() = current != null

    /** Whether the notice on screen is a Developer page preview rather than a real learn. Read on main. */
    var isPreview: Boolean = false
        private set

    /**
     * The same notice for the Developer page's preview: its Undo only closes it and never touches the
     * dictionary. Returns whether it is on screen.
     */
    fun showPreview(word: String): Boolean = show(word) {}.also { isPreview = it }

    /** Returns whether the notice is on screen. */
    fun show(word: String, undo: () -> Unit): Boolean {
        close()
        val density = service.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        val row = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(BrandPalette.PILL_BACKGROUND)
                cornerRadius = dp(18).toFloat()
            }
        }
        row.addView(TextView(service).apply {
            text = service.getString(R.string.dictionary_added, word)
            setTextColor(BrandPalette.TEXT)
            maxLines = 2
            maxWidth = dp(220)
        })
        row.addView(Button(service).apply {
            text = service.getString(R.string.dictionary_undo)
            setOnClickListener {
                if (current === row) {
                    close()
                    undo()
                }
            }
        })
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(64)
            setTitle("Dictionary Undo")
        }
        if (runCatching { service.getSystemService(WindowManager::class.java).addView(row, params) }.isFailure) return false
        current = row
        val timeout = service.getSystemService(AccessibilityManager::class.java).getRecommendedTimeoutMillis(
            12_000, AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
        )
        main.postDelayed(expire, timeout.toLong())
        return true
    }

    fun close() {
        main.removeCallbacks(expire)
        isPreview = false
        val view = current ?: return
        current = null
        runCatching { service.getSystemService(WindowManager::class.java).removeViewImmediate(view) }
    }
}
