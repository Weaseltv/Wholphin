package com.github.damontecres.wholphin.leanback.settings

import android.content.Context
import android.os.Bundle
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.os.bundleOf
import androidx.leanback.preference.BaseLeanbackPreferenceFragmentCompat
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.VerticalGridView
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceScreen
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.dp
import org.xmlpull.v1.XmlPullParser
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * What a [SettingsListFragment] needs from the fragment that hosts it: a settings page ([SettingsPageFragment]) or a
 * view options side panel ([PreferencePanelDialogFragment]).
 */
interface SettingsListHost {
    /** The section accent (Neon focus border, values, rule) */
    val accent: Int

    /** Plain `titleLarge` level headings (Home settings) instead of the panel heading */
    val plainHeadings: Boolean

    /** UP on the first row goes to the last and DOWN on the last to the first */
    val wrapAroundRows: Boolean

    /** Horizontal padding of the rows (the old list content padding) */
    val listHorizontalPaddingDp: Int

    /** Horizontal padding of the choices in Leanback's list panel ([SettingsListDialogFragment]) */
    val choiceListHorizontalPaddingDp: Int get() = if (SettingsLook.neon) 32 else 16

    /** Adds the rows of the level [key] to [screen]; register refreshes with [SettingsListFragment.onRefresh] */
    fun buildScreen(
        fragment: SettingsListFragment,
        key: String,
        screen: PreferenceScreen,
    )

    /** The panel title of the level [key] */
    fun screenTitle(key: String): CharSequence

    /** Called when a level's list exists (eg to observe its selection) */
    fun onListViewCreated(
        fragment: SettingsListFragment,
        grid: VerticalGridView,
    ) {}

    /**
     * Whether the level whose list was just created should take the focus (it replaced the focused level in the
     * panel); answering true uses the request up
     */
    fun takeFocusForNewLevel(): Boolean = false

    /** [takeFocusForNewLevel] for [fragment]: a full-page level has two lists and only one of them takes the focus */
    fun takeFocusForNewLevel(fragment: SettingsListFragment): Boolean = takeFocusForNewLevel()

    /**
     * A full-page level ([SettingsPageFragment.fullScreen]) whose page puts each row in its column itself, reading
     * [SettingsListFragment.column] in [buildScreen]. The other levels' groups are split over the two columns by the
     * lists, balanced by rows and keeping their order.
     */
    fun placesColumns(key: String): Boolean = false

    /** Shared preference theme context for columns on the same page, or null to build one per list */
    fun preferenceThemeContext(activity: Context): Context? = null
}

/**
 * One settings panel level: a Leanback Preference list (`BaseLeanbackPreferenceFragmentCompat`, Leanback's
 * VerticalGridView and preference adapter) under the panel heading. Its rows are built by the page or panel that hosts
 * it ([SettingsListHost.buildScreen]) for [screenKey], and refreshed from the host's state ([refresh]).
 *
 * Like the old preference lists, UP on the first row wraps to the last and DOWN on the last wraps to the first.
 *
 * On a full settings page (Option B, 2026-12-03) a level is two of these side by side, one per [column], under the
 * page's heading: each builds the level and keeps its own column's groups ([placesColumns] or a balanced split).
 */
class SettingsListFragment : BaseLeanbackPreferenceFragmentCompat() {
    private var themedContext: Context? = null
    private val refreshers = mutableListOf<() -> Unit>()
    private var header: SettingsPanelHeader? = null

    /** The key of the screen this level shows, given to [SettingsPageFragment.buildScreen] */
    val screenKey: String get() = requireArguments().getString(ARG_SCREEN).orEmpty()

    /** The column of a full-page level this list shows (0 the start, 1 the end); -1 for a level with its own heading */
    val column: Int get() = arguments?.getInt(ARG_COLUMN, -1) ?: -1

    /** Whether this list shows any row (a level's end column is empty when all its groups fit the start column) */
    val hasRows: Boolean get() = (preferenceScreen?.preferenceCount ?: 0) > 0

    /** This column had the focus last; BACK to its level gives the focus back to it */
    internal var hadFocus = false

    /** Whether this list's view was created before (BACK to its level) */
    private var viewCreatedBefore = false
    private var refreshedInCreate = false
    private var selectFirstPosted = false
    private val selectFirstRunnable =
        Runnable {
            selectFirstPosted = false
            (listView as? VerticalGridView)?.let(::selectFirstRowIfNeeded)
        }

    private val page: SettingsListHost get() = requireParentFragment() as SettingsListHost

    /** The panel title shown above the rows */
    var title: CharSequence = ""
        set(value) {
            field = value
            header?.title = value
        }

    /** The rows use the settings preference theme (lb_settings_PreferenceTheme) on top of the activity theme */
    override fun getContext(): Context? {
        themedContext?.let { return it }
        val activity = activity ?: return null
        val shared = (parentFragment as? SettingsListHost)?.preferenceThemeContext(activity)
        return (shared ?: SettingsThemeContext.forActivity(activity)).also { themedContext = it }
    }

    override fun onCreatePreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        val manager = preferenceManager
        // Every settings row sets isPersistent = false so AndroidX never touches SharedPreferences.
        // Leave manager.preferenceDataStore null: assigning a PreferenceDataStore makes Preference.dispatchSetInitialValue
        // call onSetInitialValue(true, null) even on non-persistent rows, which crashes MultiSelectListPreference.setValues(null).
        // Inserted and removed rows keep the focused row (stable preference identities)
        manager.preferenceComparisonCallback = PreferenceManager.SimplePreferenceComparisonCallback()
        val screen = manager.createPreferenceScreen(manager.context).apply { isPersistent = false }
        page.buildScreen(this, screenKey, screen)
        title = page.screenTitle(screenKey)
        refresh()
        refreshedInCreate = true
        if (column >= 0 && requireArguments().getBoolean(ARG_SPLIT) && !page.placesColumns(screenKey)) keepColumn(screen)
        preferenceScreen = screen
        hadFocus = savedInstanceState?.getBoolean(STATE_HAD_FOCUS) ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_HAD_FOCUS, hadFocus)
    }

    /**
     * Keeps this [column]'s share of the level's groups: the start column the first ones, the end column the rest,
     * split where the two hold the most even number of rows. A level of one group stays in the start column. Both
     * lists build the same level at the same moment, so they split it at the same place.
     */
    private fun keepColumn(screen: PreferenceScreen) {
        val items = (0 until screen.preferenceCount).map(screen::getPreference)
        val split = balancedSplit(items) ?: items.size
        val keep = if (column == 0) items.take(split) else items.drop(split)
        items.filter { it !in keep }.forEach(screen::removePreference)
    }

    /** Repaints this level in [accent] (the page's section accent changed) */
    fun applyAccent(accent: Int) {
        header?.accent = accent

        fun walk(group: androidx.preference.PreferenceGroup) {
            for (i in 0 until group.preferenceCount) {
                val pref = group.getPreference(i)
                (pref as? SettingsRow)?.accent = accent
                (pref as? SettingsSearchPreference)?.accent = accent
                (pref as? SettingsCategory)?.accent = accent
                if (pref is androidx.preference.PreferenceGroup) walk(pref)
            }
        }
        preferenceScreen?.let(::walk)
        @Suppress("NotifyDataSetChanged")
        listView?.adapter?.notifyDataSetChanged()
    }

    /** Registers a refresh of some rows from the page's state (values, summaries, visibility) */
    fun onRefresh(block: () -> Unit) {
        refreshers += block
    }

    /** Re-reads every row from the page's state */
    fun refresh() {
        refreshers.forEach { it() }
        // Rows that appear later (state loaded after the level opened) must not leave the focus on a heading; this
        // runs after the preference adapter has applied the visibility changes (posted the same way)
        val v = view
        if (v != null && !selectFirstPosted) {
            selectFirstPosted = true
            v.post(selectFirstRunnable)
        }
    }

    override fun onCreateRecyclerView(
        inflater: LayoutInflater,
        parent: ViewGroup,
        savedInstanceState: Bundle?,
    ): RecyclerView =
        VerticalGridView(parent.context).apply {
            id = androidx.preference.R.id.recycler_view
            setWindowAlignment(BaseGridView.WINDOW_ALIGN_BOTH_EDGE)
            setFocusScrollStrategy(BaseGridView.FOCUS_SCROLL_ALIGNED)
            isFocusable = true
            isFocusableInTouchMode = true
            clipToPadding = false
            layoutParams =
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val content = super.onCreateView(inflater, container, savedInstanceState)
        val ctx = requireContext()
        val root =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }
        // A column of a full-page level sits under the page's heading
        if (column < 0) {
            header =
                SettingsPanelHeader(ctx, page.accent, plain = page.plainHeadings).also {
                    it.title = title
                    root.addView(
                        it,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
                    )
                }
        }
        (content as? ViewGroup)?.clipChildren = false
        root.addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        val grid = listView as? VerticalGridView ?: return
        grid.clipChildren = false
        grid.clipToPadding = false
        SettingsLook.clipToOwnBounds(grid)
        val horizontal = view.context.dp(page.listHorizontalPaddingDp)
        val vertical = view.context.dp(SettingsLook.LIST_EDGE_DP)
        grid.setPadding(horizontal, vertical, horizontal, vertical)
        SettingsCards.install(grid, page.accent)
        // Keep the focused row a little away from the edges, as the old lists brought it into view
        grid.windowAlignment = BaseGridView.WINDOW_ALIGN_BOTH_EDGE
        grid.windowAlignmentOffsetPercent = 35f
        if (page.wrapAroundRows) grid.setOnKeyInterceptListener { event -> wrapAround(grid, event) }
        selectFirstRowIfNeeded(grid)
        page.onListViewCreated(this, grid)
        // Replacing a level removes the focused row with the old level's view and nothing hands the focus on, so a
        // level opened or closed from inside the panel takes it (Home settings' levels were left with no focus)
        // A full-page level takes it in the column that had it (BACK) or in the start column (a new level)
        val wantsFocus = column < 0 || (if (viewCreatedBefore) hadFocus else column == 0)
        viewCreatedBefore = true
        if (wantsFocus && page.takeFocusForNewLevel(this)) {
            view.post { if (isAdded && grid.isAttachedToWindow) grid.requestFocus() }
        }
    }

    override fun onStart() {
        super.onStart()
        if (refreshedInCreate) {
            refreshedInCreate = false
            return
        }
        refresh()
    }

    override fun onDestroyView() {
        view?.removeCallbacks(selectFirstRunnable)
        selectFirstPosted = false
        header = null
        super.onDestroyView()
    }

    private val adapterOrNull: PreferenceGroupAdapter? get() = listView?.adapter as? PreferenceGroupAdapter

    private fun selectableIndices(): List<Int> {
        val adapter = adapterOrNull ?: return emptyList()
        return (0 until adapter.itemCount).filter { i ->
            adapter.getItem(i)?.let { it.isSelectable && it.isVisible } == true
        }
    }

    /** The first time a level shows, focus its first row rather than a heading */
    private fun selectFirstRowIfNeeded(grid: VerticalGridView) {
        val adapter = adapterOrNull ?: return
        val selected = grid.selectedPosition
        val item = adapter.getItem(selected.coerceAtLeast(0))
        if (selected < 0 || item == null || !item.isSelectable) {
            selectableIndices().firstOrNull()?.let { grid.selectedPosition = it }
        }
    }

    /** Selects the row of [key], eg after an inserted row should take over (scrolls to it) */
    fun selectPreference(key: String) {
        val grid = listView as? VerticalGridView ?: return
        val adapter = adapterOrNull ?: return
        val pref = findPreference<androidx.preference.Preference>(key) ?: return
        val index = adapter.getPreferenceAdapterPosition(pref)
        if (index >= 0) grid.setSelectedPositionSmooth(index)
    }

    /** The key of the selected row, if any */
    val selectedKey: String?
        get() {
            val grid = listView as? VerticalGridView ?: return null
            return adapterOrNull?.getItem(grid.selectedPosition.coerceAtLeast(0))?.key
        }

    /** UP on the first row goes to the last, DOWN on the last to the first (the old `lazyListWrapScrolling`) */
    private fun wrapAround(
        grid: VerticalGridView,
        event: KeyEvent,
    ): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val up = event.keyCode == KeyEvent.KEYCODE_DPAD_UP
        val down = event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (!up && !down) return false
        if (!grid.hasFocus()) return false
        val rows = selectableIndices()
        if (rows.size < 2) return false
        val selected = grid.selectedPosition
        return when {
            up && selected == rows.first() -> {
                grid.setSelectedPositionSmooth(rows.last())
                true
            }

            down && selected == rows.last() -> {
                grid.setSelectedPositionSmooth(rows.first())
                true
            }

            else -> {
                false
            }
        }
    }

    companion object {
        private const val ARG_SCREEN = "lb_settings.screen"
        private const val ARG_COLUMN = "lb_settings.column"
        private const val ARG_SPLIT = "lb_settings.split"
        private const val STATE_HAD_FOCUS = "lb_settings.hadFocus"

        /**
         * The list of the level [screenKey]; on a full page, of its [column], which keeps its share of the level's
         * groups when the level is [split] over two columns
         */
        fun newInstance(
            screenKey: String,
            column: Int = -1,
            split: Boolean = false,
        ): SettingsListFragment =
            SettingsListFragment().apply {
                arguments = bundleOf(ARG_SCREEN to screenKey, ARG_COLUMN to column, ARG_SPLIT to split)
            }

        /**
         * Where to split a level's top-level [items] (groups, or rows outside a group) into two columns: the index of
         * the first item of the end column, where the two columns hold the most even number of shown rows (a group
         * counts its heading and its shown rows). Null when there is nothing to split (one item, or the rest is empty).
         */
        internal fun balancedSplit(items: List<androidx.preference.Preference>): Int? {
            if (items.size < 2) return null
            val weights =
                items.map { item ->
                    when {
                        !item.isVisible -> {
                            0
                        }

                        item is androidx.preference.PreferenceGroup -> {
                            1 + (0 until item.preferenceCount).count { item.getPreference(it).isVisible }
                        }

                        else -> {
                            1
                        }
                    }
                }
            val total = weights.sum()
            var best: Int? = null
            var bestDiff = Int.MAX_VALUE
            var left = 0
            for (k in 1 until items.size) {
                left += weights[k - 1]
                val right = total - left
                if (left == 0 || right == 0) continue
                val diff = kotlin.math.abs(left - right)
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = k
                }
            }
            return best
        }
    }
}

/**
 * Preference theme wrapper shared across a settings page's columns that supplies [SettingsLayoutInflater] so hot
 * section-card row/category/switch layouts are constructed in code without XML pull-parsing or reflection.
 */
internal class SettingsThemeContext(
    base: Context,
) : ContextThemeWrapper(base, R.style.lb_settings_PreferenceTheme) {
    private var inflater: LayoutInflater? = null

    override fun getSystemService(name: String): Any? {
        if (LAYOUT_INFLATER_SERVICE == name) {
            return inflater ?: SettingsLayoutInflater(LayoutInflater.from(baseContext), this).also { inflater = it }
        }
        return super.getSystemService(name)
    }

    companion object {
        // The value is weak too: it holds its activity, so a strong one would keep a closed activity in memory
        private val byActivity = WeakHashMap<Context, WeakReference<SettingsThemeContext>>()

        fun forActivity(activity: Context): SettingsThemeContext =
            byActivity[activity]?.get() ?: SettingsThemeContext(activity).also { byActivity[activity] = WeakReference(it) }
    }
}

private class SettingsLayoutInflater(
    original: LayoutInflater,
    newContext: Context,
) : LayoutInflater(original, newContext) {
    // Delegate XML fallbacks to a cloned platform PhoneLayoutInflater so unqualified framework tags
    // (<LinearLayout>, <FrameLayout>, <EditText>, etc.) resolve android.widget.* normally.
    private val delegate: LayoutInflater = original.cloneInContext(newContext)

    override fun cloneInContext(newContext: Context): LayoutInflater = SettingsLayoutInflater(delegate, newContext)

    override fun inflate(
        resource: Int,
        root: ViewGroup?,
        attachToRoot: Boolean,
    ): View =
        when (resource) {
            R.layout.lb_settings_row_card -> {
                attachOrReturn(
                    buildRowCard(context),
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    root,
                    attachToRoot,
                )
            }

            R.layout.lb_settings_category -> {
                attachOrReturn(
                    buildCategory(context),
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    root,
                    attachToRoot,
                )
            }

            R.layout.settings_standalone_card -> {
                attachOrReturn(
                    buildStandaloneCard(context),
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    root,
                    attachToRoot,
                )
            }

            R.layout.lb_settings_widget_switch -> {
                attachOrReturn(
                    buildSwitchWidget(context),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    root,
                    attachToRoot,
                )
            }

            else -> {
                delegate.inflate(resource, root, attachToRoot)
            }
        }

    override fun inflate(
        parser: XmlPullParser,
        root: ViewGroup?,
        attachToRoot: Boolean,
    ): View = delegate.inflate(parser, root, attachToRoot)

    private fun attachOrReturn(
        view: View,
        params: ViewGroup.LayoutParams,
        root: ViewGroup?,
        attachToRoot: Boolean,
    ): View {
        if (root != null && attachToRoot) {
            root.addView(view, params)
            return root
        }
        view.layoutParams = params
        return view
    }

    /** Matches `res/layout/lb_settings_row_card.xml` */
    private fun buildRowCard(ctx: Context): View {
        val padH = ctx.dp(15)
        val padV = ctx.dp(11)
        val iconBox = ctx.dp(30)
        val iconSize = ctx.dp(19)
        val gap = ctx.dp(13)
        val root =
            SettingsCardRowLayout(ctx).apply {
                isClickable = true
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                isFocusable = true
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dp(60)
                orientation = LinearLayout.HORIZONTAL
                setPadding(padH, padV, padH, padV)
            }
        val iconFrame =
            FrameLayout(ctx).apply {
                id = androidx.preference.R.id.icon_frame
                isDuplicateParentStateEnabled = true
                visibility = View.GONE
                addView(
                    ImageView(ctx).apply {
                        id = android.R.id.icon
                        isDuplicateParentStateEnabled = true
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    },
                    FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER),
                )
            }
        root.addView(
            iconFrame,
            LinearLayout.LayoutParams(iconBox, iconBox).apply { marginEnd = gap },
        )
        val textColumn =
            LinearLayout(ctx).apply {
                isDuplicateParentStateEnabled = true
                orientation = LinearLayout.VERTICAL
                addView(
                    AppCompatTextView(ctx).apply {
                        id = android.R.id.title
                        isDuplicateParentStateEnabled = true
                        ellipsize = TextUtils.TruncateAt.END
                        maxLines = 3
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                addView(
                    AppCompatTextView(ctx).apply {
                        id = android.R.id.summary
                        isDuplicateParentStateEnabled = true
                        ellipsize = TextUtils.TruncateAt.END
                        maxLines = 6
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = ctx.dp(2)
                    },
                )
            }
        root.addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val widgetFrame =
            LinearLayout(ctx).apply {
                id = android.R.id.widget_frame
                isDuplicateParentStateEnabled = true
                gravity = Gravity.CENTER_VERTICAL
                orientation = LinearLayout.HORIZONTAL
            }
        root.addView(
            widgetFrame,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                marginStart = gap
            },
        )
        return root
    }

    /** Matches `res/layout/lb_settings_category.xml` */
    private fun buildCategory(ctx: Context): View =
        FrameLayout(ctx).apply {
            isFocusable = false
            addView(
                AppCompatTextView(ctx).apply {
                    id = android.R.id.title
                    textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

    /** Matches `res/layout/settings_standalone_card.xml` */
    private fun buildStandaloneCard(ctx: Context): View =
        FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
            isFocusable = false
        }

    /** Matches `res/layout/lb_settings_widget_switch.xml` */
    private fun buildSwitchWidget(ctx: Context): View =
        SettingsSwitchView(ctx).apply {
            id = androidx.preference.R.id.switchWidget
            background = null
            isClickable = false
            isDuplicateParentStateEnabled = true
            isFocusable = false
        }
}
