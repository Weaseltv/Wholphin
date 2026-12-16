package com.github.damontecres.wholphin.leanback.widget

import android.view.View
import android.view.ViewTreeObserver

/**
 * Call once per view and listener. A detached view gets a new observer. Unregister on detach, before a fragment's
 * onDestroyView, and bind again if this view returns. Keep observing focus leaving a hidden page.
 */
internal fun View.observeGlobalFocusWhileAttached(listener: ViewTreeObserver.OnGlobalFocusChangeListener) {
    val binding =
        object : View.OnAttachStateChangeListener {
            private var tree: ViewTreeObserver? = null

            override fun onViewAttachedToWindow(v: View) {
                if (tree != null) return
                tree = v.viewTreeObserver.also { it.addOnGlobalFocusChangeListener(listener) }
            }

            override fun onViewDetachedFromWindow(v: View) {
                tree?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(listener)
                tree = null
            }
        }
    addOnAttachStateChangeListener(binding)
    if (isAttachedToWindow) binding.onViewAttachedToWindow(this)
}
