package com.github.damontecres.wholphin.leanback.theme

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.github.damontecres.wholphin.BuildConfig
import com.github.damontecres.wholphin.ui.nav.WeaselNavIcons
import java.time.LocalDate
import java.time.Month
import kotlin.math.min

/** In-app artwork only, following the device calendar. The launcher icon and banner stay the regular ones all year. */
internal object Christmas {
    private const val SUPPORTED = BuildConfig.FLAVOR == "weaselfin"
    private val listeners = mutableSetOf<(Boolean) -> Unit>()
    var active = SUPPORTED && LocalDate.now().month == Month.DECEMBER
        private set

    fun calendar(context: Context): DefaultLifecycleObserver =
        object : BroadcastReceiver(), DefaultLifecycleObserver {
            private fun refresh() {
                val december = LocalDate.now().month == Month.DECEMBER
                if (active == december) return
                active = december
                listeners.toList().forEach { it(active) }
            }

            override fun onStart(owner: LifecycleOwner) {
                if (!SUPPORTED) return
                val filter = IntentFilter(Intent.ACTION_DATE_CHANGED)
                filter.addAction(Intent.ACTION_TIME_CHANGED)
                filter.addAction(Intent.ACTION_TIMEZONE_CHANGED)
                ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                refresh()
            }

            override fun onReceive(
                context: Context,
                intent: Intent,
            ) = refresh()

            override fun onStop(owner: LifecycleOwner) {
                if (SUPPORTED) context.unregisterReceiver(this)
            }
        }

    /** Recycled rows and pages retained on the back stack pick up any change on reattachment. */
    fun observe(
        view: View,
        update: (Boolean) -> Unit,
    ) {
        if (!SUPPORTED) return
        view.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    listeners.add(update)
                    update(active)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    listeners.remove(update)
                }
            },
        )
        if (view.isAttachedToWindow) {
            listeners.add(update)
            update(active)
        }
    }

    fun drawable(
        context: Context,
        art: String,
    ): Drawable? = WeaselNavIcons.fixed(context, "weaselplex_christmas_$art")?.let { ContextCompat.getDrawable(context, it) }
}

/** Paint only in the unused end of a heading. Fitting, ellipsizing and item counts keep their original space. */
internal class ChristmasHeading(
    private val title: TextView,
    art: String = "trees",
) {
    var art = art
        set(value) {
            if (field == value) return
            field = value
            if (title.isAttachedToWindow && Christmas.active) show(true)
        }

    init {
        Christmas.observe(title, ::show)
    }

    private fun show(active: Boolean) {
        title.foreground =
            if (active) Christmas.drawable(title.context, art)?.let { Ornament(it) } else null
    }

    private inner class Ornament(
        private val image: Drawable,
    ) : DrawableWrapper(image) {
        override fun draw(canvas: Canvas) {
            val layout = title.layout ?: return
            val height = min(title.height, title.context.dp(23))
            val width = min(title.context.dp(52), height * image.intrinsicWidth / image.intrinsicHeight)
            if (width <= 0 || title.text.isNullOrBlank()) return
            val rtl = title.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val x = if (rtl) title.compoundPaddingLeft else title.width - title.compoundPaddingRight - width
            val gap = title.context.dp(10)
            for (line in 0 until layout.lineCount) {
                val edge = if (rtl) layout.getLineLeft(line) else layout.getLineRight(line)
                val textEdge = title.compoundPaddingLeft + edge
                if (layout.getEllipsisCount(line) > 0 || (if (rtl) textEdge < x + width + gap else textEdge > x - gap)) return
            }
            val top = title.height - width * image.intrinsicHeight / image.intrinsicWidth
            image.setBounds(x, top, x + width, title.height)
            image.draw(canvas)
        }
    }
}
