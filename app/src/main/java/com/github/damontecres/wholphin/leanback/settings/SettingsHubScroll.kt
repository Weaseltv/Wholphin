package com.github.damontecres.wholphin.leanback.settings

import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.VerticalGridView
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.RecyclerView

/**
 * How the columns of the main Settings page scroll. They are only a little taller than the screen, so a column moves
 * only when the focused row would otherwise be cut off, and it never stops with a section label (CATEGORIES, REQUESTS)
 * half under the page's rule. With Leanback's usual alignment (every row past 35 % of the height is brought there) the
 * end column moved as soon as Profile was focused and could only go far enough to cut CATEGORIES in half (owner,
 * 2026-12-06).
 *
 * A scroll that would leave a label cut at the top carries on until the label is out of sight, and the first row of a
 * section brings its label back into view. Every row stays laid out (the lists are short), so the labels can be
 * measured even while they are scrolled away.
 */
internal object SettingsHubScroll {
    fun install(grid: VerticalGridView) {
        grid.focusScrollStrategy = BaseGridView.FOCUS_SCROLL_ITEM
        // Only the start is held at its edge: a label near the end can still be scrolled right out of sight
        grid.windowAlignment = BaseGridView.WINDOW_ALIGN_LOW_EDGE
        // Rows a screen past either edge stay laid out
        grid.setExtraLayoutSpace(grid.resources.displayMetrics.heightPixels)
        grid.addOnChildViewHolderSelectedListener(
            object : OnChildViewHolderSelectedListener() {
                override fun onChildViewHolderSelected(
                    parent: RecyclerView,
                    child: RecyclerView.ViewHolder?,
                    position: Int,
                    subposition: Int,
                ) {
                    if (child == null) return
                    // Runs after Leanback has started its own scroll to the row, and replaces it
                    grid.post { settle(grid, position) }
                }
            },
        )
    }

    /** Scrolls [grid] so the row at [position] shows whole and no section label is left cut at the top */
    private fun settle(
        grid: VerticalGridView,
        position: Int,
    ) {
        if (!grid.isAttachedToWindow || grid.selectedPosition != position) return
        val layout = grid.layoutManager ?: return
        val adapter = grid.adapter as? PreferenceGroupAdapter ?: return
        val row = layout.findViewByPosition(position) ?: return
        val top = grid.paddingTop
        val bottom = grid.height - grid.paddingBottom
        val rowTop = layout.getDecoratedTop(row)
        val rowBottom = layout.getDecoratedBottom(row)
        var delta =
            when {
                rowBottom > bottom -> rowBottom - bottom
                rowTop < top -> rowTop - top
                else -> 0
            }
        // The first row of a section brings its label (and the space above it) with it
        val label =
            if (position > 0 && adapter.getItem(position - 1) is PreferenceCategory) layout.findViewByPosition(position - 1) else null
        val labelTop = label?.let(layout::getDecoratedTop)
        if (labelTop != null && labelTop - delta < top && rowBottom - (labelTop - top) <= bottom) {
            delta = labelTop - top
        } else if (delta != 0) {
            // A label left cut at the top goes out of sight (scrolling on) or comes back whole (scrolling back)
            for (i in 0 until grid.childCount) {
                val child = grid.getChildAt(i)
                val index = grid.getChildAdapterPosition(child)
                if (index == RecyclerView.NO_POSITION || adapter.getItem(index) !is PreferenceCategory) continue
                if (child.top - delta >= 0 || child.bottom - delta <= 0) continue
                val back = layout.getDecoratedTop(child) - top
                if (delta > 0) {
                    delta = child.bottom
                } else if (rowBottom - back <= bottom) {
                    delta = back
                }
                break
            }
        }
        if (delta != 0) grid.smoothScrollBy(0, delta)
    }
}
