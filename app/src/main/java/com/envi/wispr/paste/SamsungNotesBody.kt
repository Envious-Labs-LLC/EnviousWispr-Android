package com.envi.wispr.paste

import android.view.accessibility.AccessibilityNodeInfo

/** Notes delegates input focus to the scroll view immediately outside its note body. */
internal object SamsungNotesBody {
    const val PACKAGE = "com.samsung.android.app.notes"
    private const val HOST = "android.widget.ScrollView"
    private const val BODY = "android.widget.EditText"

    fun isDiscoveryClick(packageName: CharSequence?, className: CharSequence?): Boolean =
        packageName == PACKAGE && (className == HOST || className == BODY)

    // A new Note exposed one editable body and two decorative Views on the S25 Ultra.
    private const val MAX_DIRECT_CHILDREN = 4

    // The recorder can mask accessibility visibility on a still-focused Notes body. Only the
    // exact body already pinned while visible can be re-read through that mask.
    fun find(host: AccessibilityNodeInfo, pinned: AccessibilityNodeInfo? = null): AccessibilityNodeInfo? {
        if (host.packageName != PACKAGE || host.className != HOST || !host.isFocused ||
            host.isEditable || (pinned == null && !host.isVisibleToUser)
        ) return null
        val count = host.childCount
        if (count !in 1..MAX_DIRECT_CHILDREN) return null
        var body: AccessibilityNodeInfo? = null
        for (index in 0 until count) {
            val child = host.getChild(index) ?: return null
            if (!child.refresh()) return null
            if (child.packageName != PACKAGE || child.windowId != host.windowId || child.childCount != 0) return null
            if (child.isEditable) {
                if (body != null || child.className != BODY) return null
                body = child
            } else if (child.className != "android.view.View") return null
        }
        return body?.takeIf { if (pinned == null) it.isVisibleToUser else it == pinned }
    }
}
