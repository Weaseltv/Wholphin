package com.github.damontecres.wholphin.leanback.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.content.ContextCompat
import androidx.leanback.widget.VerticalGridView
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.leanback.theme.withAlpha
import java.util.WeakHashMap

/**
 * WeaselPlex Settings in the phone design (Option B, 2026-12-03): each group of rows sits in a rounded card under its
 * yellow caps label, like the WeaselPlex phone app's Settings. Only the WeaselPlex settings look
 * ([SettingsLook.bold]) draws cards; other accents (view options panels) keep their plain lists.
 *
 * A card is a run of rows in the list's adapter: it starts after a label ([SettingsCategory]) or at the top of the
 * list and ends at the next label, divider, search field, [SettingsStandalone] item or the end. Hidden rows are not
 * in the adapter, so they never split or end a card. The cards are worked out from the adapter, not from the rows on
 * screen, so a card that is partly scrolled away keeps its square middle and its rounded ends stay where they are.
 */
internal object SettingsCards {
    /** Draws the cards (background, border, dividers) behind the rows of [grid] */
    fun install(
        grid: VerticalGridView,
        accent: Int,
    ) {
        for (i in 0 until grid.itemDecorationCount) {
            if (grid.getItemDecorationAt(i) is CardDecoration) return
        }
        grid.addItemDecoration(CardDecoration(grid.context, accent))
    }

    /** Space above a section label, and above the first one of a list */
    const val LABEL_TOP_DP = 26f
    const val FIRST_LABEL_TOP_DP = 4f

    /** Space above a card that follows something other than a label (a divider, the Status card) */
    const val CARD_GAP_DP = 12f

    /** The card's border and the dividers between its rows */
    const val BORDER_DP = 1f
}

/**
 * Lays out and draws the section cards of one settings list: the rows of a card are inset by the 1dp border and
 * separated by 1dp dividers (item offsets), and the card is painted under them. The card's accent comes from its rows,
 * so a level repainted in another accent ([SettingsListFragment.applyAccent]) follows; [fallbackAccent] is for rows
 * that carry none.
 */
private class CardDecoration(
    context: Context,
    private val fallbackAccent: Int,
) : RecyclerView.ItemDecoration() {
    private val density = context.resources.displayMetrics.density
    private val border = Math.round(SettingsCards.BORDER_DP * density).coerceAtLeast(1)
    private val labelTop = Math.round(SettingsCards.LABEL_TOP_DP * density)
    private val firstLabelTop = Math.round(SettingsCards.FIRST_LABEL_TOP_DP * density)
    private val cardGap = Math.round(SettingsCards.CARD_GAP_DP * density)
    private val radius = SettingsLook.CARD_RADIUS_DP * density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = border.toFloat()
        }
    private val rect = RectF()
    private val offsets = Rect()

    /** The offsets each row view was last given, to notice rows whose place in a card changed since */
    private val given = WeakHashMap<View, Rect>()
    private val rowViews = ArrayList<View>(16)
    private val rowPositions = ArrayList<Int>(16)
    private val members = ArrayList<View>(12)
    private var refreshPosted = false

    private fun accentOf(pref: Preference): Int =
        when (pref) {
            is SettingsRow -> pref.accent
            is SettingsCategory -> pref.accent
            is SettingsSearchPreference -> pref.accent
            else -> fallbackAccent
        }

    /** Whether [pref] is a row of a card */
    private fun inCard(pref: Preference?): Boolean =
        pref != null &&
            pref !is PreferenceCategory &&
            pref !is SettingsDividerPreference &&
            pref !is SettingsSearchPreference &&
            pref !is SettingsStandalone &&
            SettingsLook.bold(accentOf(pref))

    private fun itemAt(
        adapter: PreferenceGroupAdapter,
        position: Int,
    ): Preference? = if (position in 0 until adapter.itemCount) adapter.getItem(position) else null

    /** The offsets of the item at [position] */
    private fun offsetsFor(
        adapter: PreferenceGroupAdapter,
        position: Int,
        out: Rect,
    ) {
        out.setEmpty()
        val pref = itemAt(adapter, position) ?: return
        if (pref is PreferenceCategory) {
            if (!SettingsLook.bold(accentOf(pref))) return
            // The label's space above it; the label's own padding holds the space below
            out.top =
                when {
                    position == 0 -> if (pref.title.isNullOrEmpty()) 0 else firstLabelTop
                    else -> labelTop
                }
            return
        }
        if (!inCard(pref)) return
        val previous = itemAt(adapter, position - 1)
        val first = !inCard(previous)
        val last = !inCard(itemAt(adapter, position + 1))
        out.left = border
        out.right = border
        out.top =
            when {
                !first -> border
                previous == null || previous is PreferenceCategory -> border
                else -> border + cardGap
            }
        out.bottom = if (last) border else 0
    }

    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State,
    ) {
        val adapter = parent.adapter as? PreferenceGroupAdapter
        val position = parent.getChildAdapterPosition(view)
        if (adapter == null || position == RecyclerView.NO_POSITION) {
            // A row on its way out keeps its place
            given[view]?.let(outRect::set) ?: outRect.setEmpty()
            return
        }
        offsetsFor(adapter, position, outRect)
        given.getOrPut(view, ::Rect).set(outRect)
    }

    override fun onDraw(
        canvas: Canvas,
        parent: RecyclerView,
        state: RecyclerView.State,
    ) {
        val adapter = parent.adapter as? PreferenceGroupAdapter ?: return
        rowViews.clear()
        rowPositions.clear()
        var sorted = true
        var prevPos = Int.MIN_VALUE
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val pos = parent.getChildAdapterPosition(child)
            if (pos == RecyclerView.NO_POSITION) continue
            if (pos < prevPos) sorted = false
            prevPos = pos
            rowViews.add(child)
            rowPositions.add(pos)
        }
        if (!sorted) {
            for (i in 1 until rowPositions.size) {
                val pos = rowPositions[i]
                val view = rowViews[i]
                var j = i - 1
                while (j >= 0 && rowPositions[j] > pos) {
                    rowPositions[j + 1] = rowPositions[j]
                    rowViews[j + 1] = rowViews[j]
                    j--
                }
                rowPositions[j + 1] = pos
                rowViews[j + 1] = view
            }
        }
        var stale = false
        var cardStart = -1
        var cardLeft = 0f
        var cardTop = 0f
        var cardRight = 0f
        var cardBottom = 0f
        var cardAccent = fallbackAccent
        var lastPosition = -2
        members.clear()

        fun drawCard() {
            if (cardStart < 0) return
            rect.set(cardLeft, cardTop, cardRight, cardBottom)
            fill.color = SettingsLook.CARD_FILL
            canvas.drawRoundRect(rect, radius, radius, fill)
            // The 1dp dividers between the rows, across the card inside its border
            fill.color = withAlpha(cardAccent, SettingsLook.CARD_DIVIDER_ALPHA)
            for (m in 1 until members.size) {
                val row = members[m]
                val top = row.top + row.translationY
                canvas.drawRect(cardLeft + border, top - border, cardRight - border, top, fill)
            }
            stroke.color = withAlpha(cardAccent, SettingsLook.CARD_BORDER_ALPHA)
            val half = border / 2f
            rect.inset(half, half)
            canvas.drawRoundRect(rect, radius - half, radius - half, stroke)
            cardStart = -1
            members.clear()
        }

        for (i in 0 until rowViews.size) {
            val child = rowViews[i]
            val position = rowPositions[i]
            offsetsFor(adapter, position, offsets)
            if (given[child]?.equals(offsets) == false) stale = true
            val pref = adapter.getItem(position)
            if (!inCard(pref)) {
                (child.background as? SettingsCardEdges)?.setCardEdges(false, false, false)
                drawCard()
                lastPosition = position
                continue
            }
            val first = !inCard(itemAt(adapter, position - 1))
            val last = !inCard(itemAt(adapter, position + 1))
            (child.background as? SettingsCardEdges)?.setCardEdges(true, first, last)
            val top = child.top + child.translationY
            val bottom = child.bottom + child.translationY
            if (cardStart >= 0 && (first || position != lastPosition + 1)) drawCard()
            if (cardStart < 0) {
                cardStart = position
                cardAccent = accentOf(pref!!)
                cardLeft = child.left + child.translationX - border
                cardRight = child.right + child.translationX + border
                // A card whose first row is not laid out continues past the top of the list
                cardTop = if (first) top - border else minOf(top - border, 0f) - 2 * radius
            }
            members += child
            cardBottom = if (last) bottom + border else maxOf(bottom, parent.height.toFloat()) + 2 * radius
            lastPosition = position
        }
        drawCard()
        if (stale) refreshOffsets(parent)
    }

    /** Rows whose place in a card changed (a row shown or hidden next to them) get new offsets */
    private fun refreshOffsets(parent: RecyclerView) {
        if (refreshPosted) return
        refreshPosted = true
        parent.post {
            refreshPosted = false
            if (parent.isComputingLayout) {
                refreshOffsets(parent)
            } else {
                parent.invalidateItemDecorations()
            }
        }
    }
}

/** A row that draws its own frame (the Status card, release notes): no section card is drawn behind it */
internal interface SettingsStandalone

/** The stroke icons of the phone design (`res/drawable/lb_settings_ic_*.xml`, white, tinted in code) and the crest */
internal object SettingsIcons {
    val HELP = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_help
    val TOUR = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_play_circle
    val INTERFACE = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_tv
    val PLAYBACK = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_play
    val PROFILE = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_person
    val ABOUT = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_info
    val ADVANCED = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_gear
    val GUIDE = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_guide
    val LIST = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_list
    val REFRESH = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_refresh
    val CHEVRON_RIGHT = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_chevron_right
    val CHEVRON_LEFT = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_chevron_left
    val CHECK = com.github.damontecres.wholphin.R.drawable.lb_settings_ic_check

    private val iconStates = java.util.concurrent.ConcurrentHashMap<Int, Drawable.ConstantState>()

    /** A fresh mutable copy of the stroke icon [res], reusing its cached [Drawable.ConstantState] */
    fun drawable(
        context: Context,
        res: Int,
    ): Drawable? {
        iconStates[res]?.let { return it.newDrawable(context.resources).mutate() }
        val loaded = ContextCompat.getDrawable(context, res) ?: return null
        loaded.constantState?.let { iconStates.putIfAbsent(res, it) }
        return loaded.mutate()
    }

    /** A mutable copy of the icon [res], tinted [color] */
    fun tinted(
        context: Context,
        res: Int,
        color: Int,
    ): Drawable? = drawable(context, res)?.also { it.setTint(color) }

    @Volatile
    private var crestResId: Int = -1

    @Volatile
    private var crestState: Drawable.ConstantState? = null

    private fun resolveCrestResId(context: Context): Int {
        var id = crestResId
        if (id == -1) {
            id = context.resources.getIdentifier("weaselplex_mascot", "drawable", context.packageName)
            crestResId = id
        }
        return id
    }

    /** Whether this flavor includes the WeaselPlex mascot crest, without decoding its bitmap */
    fun hasCrest(context: Context): Boolean = resolveCrestResId(context) != 0

    /** The WeaselPlex mascot crest beside the Settings heading (weaselfin flavor only, so resolved by name) */
    fun crest(context: Context): Drawable? {
        val id = resolveCrestResId(context)
        if (id == 0) return null
        crestState?.let { return it.newDrawable(context.resources) }
        val loaded = ContextCompat.getDrawable(context, id) ?: return null
        loaded.constantState?.let { crestState = it }
        return loaded
    }
}
