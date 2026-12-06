package com.github.damontecres.wholphin.leanback.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.shell.DestinationFragment
import com.github.damontecres.wholphin.leanback.theme.dp
import kotlinx.coroutines.CoroutineScope
import java.lang.ref.WeakReference

/**
 * Base of every settings destination (no-Compose UI, 2026-11-22): the page background, an optional side pane
 * (release notes, the subtitle preview, the Home preview) and the settings panel, which holds a stack of Leanback
 * Preference levels ([SettingsListFragment]) and Leanback's preference dialogs (choices, text) in its own child
 * fragment back stack. BACK closes the top level or dialog first, then leaves the page (the shell goes back).
 *
 * A page with [fullScreen] in the WeaselPlex settings look ([SettingsLook.bold]) is a whole page in the phone app's
 * design instead (Option B, 2026-12-03): no side pane or stripe, the heading with the crest and the glowing rule
 * ([SettingsPageHeading]), and each level in two columns of section cards ([SettingsColumnsLayout]), one list per
 * column. Choices, text boxes and pages such as Quick Connect open over the level ([openOverlay]), which stays on
 * screen behind them and can't take the focus until they close.
 *
 * Subclasses build each level's rows in [buildScreen] and call [refreshScreens] when their state changes.
 */
abstract class SettingsPageFragment :
    DestinationFragment(),
    PreferenceFragmentCompat.OnPreferenceDisplayDialogCallback,
    SettingsListHost {
    /** The section accent of this page (Neon focus border, values, rule) */
    override val accent: Int get() = pageStyle.sectionAccent

    protected lateinit var root: ViewGroup
        private set

    /** The area beside the panel */
    protected lateinit var sidePane: FrameLayout
        private set

    /** The panel container */
    protected lateinit var panel: SettingsPanelFrame
        private set

    /** Panel width as a fraction of the page (the old `fillMaxWidth(.4f)`), unless [panelWidthDp] is set */
    protected open val panelFraction: Float = .4f

    /** A fixed panel width instead of [panelFraction] (Home settings: 360dp) */
    protected open val panelWidthDp: Int? = null

    /** The panel sits at the end of the page (settings) or at the start (Home settings) */
    protected open val panelAtEnd: Boolean = true

    /** The Neon 5dp accent stripe along the panel's inner edge (the main settings panels only) */
    protected open val panelStripe: Boolean = true

    /**
     * The page is Settings as a whole page in the phone design (Option B) when the WeaselPlex settings look is on
     * ([isFullScreen]); otherwise it keeps the side panel
     */
    protected open val fullScreen: Boolean = false

    private var fullScreenLatch: Boolean? = null

    /** [fullScreen] in the WeaselPlex settings look, fixed for the life of the page */
    val isFullScreen: Boolean
        get() = fullScreenLatch ?: (fullScreen && SettingsLook.bold(accent)).also { fullScreenLatch = it }

    /** Plain `titleLarge` level headings (Home settings) instead of the panel heading */
    override val plainHeadings: Boolean = false

    /** UP on the first row goes to the last and DOWN on the last to the first (the main and subtitle lists did) */
    override val wrapAroundRows: Boolean = false

    /** Horizontal padding of the rows inside the panel (the old list content padding; a full page's columns: 16dp) */
    override val listHorizontalPaddingDp: Int
        get() =
            when {
                isFullScreen -> SettingsPageMetrics.COLUMN_EDGE_DP
                SettingsLook.neon -> 32
                else -> 16
            }

    /** The key of the first level */
    abstract val rootScreenKey: String

    /** Adds the rows of the level [key] to [screen]; register refreshes with [SettingsListFragment.onRefresh] */
    abstract override fun buildScreen(
        fragment: SettingsListFragment,
        key: String,
        screen: PreferenceScreen,
    )

    /** The panel title of the level [key] */
    abstract override fun screenTitle(key: String): CharSequence

    /**
     * How many columns the full-page level [key] has: 2 splits its groups over two columns (one column when it has
     * only one group), 1 builds only the start column (levels whose rows change, eg a filtered language list)
     */
    protected open fun columnCount(key: String): Int = 2

    /** The section accent changed while the page is up: repaint the panel and the rows */
    override fun onPageStyleChanged(style: com.github.damontecres.wholphin.leanback.theme.PageStyle) {
        panel.accent = style.sectionAccent
        heading?.accent = style.sectionAccent
        childFragmentManager.fragments.filterIsInstance<SettingsListFragment>().forEach { it.applyAccent(style.sectionAccent) }
    }

    /** Called when a level's list exists (eg to observe its selection) */
    override fun onListViewCreated(
        fragment: SettingsListFragment,
        grid: VerticalGridView,
    ) {}

    /** The app preferences the shell has now, so the rows show at once (the store's flow follows) */
    protected val initialAppPreferences: com.github.damontecres.wholphin.preferences.AppPreferences?
        get() = (activity as? com.github.damontecres.wholphin.leanback.shell.ScreenHost)?.userPreferences?.value?.appPreferences

    /** The scope for writes that should finish even if a level closes */
    val pageScope: CoroutineScope get() = lifecycleScope

    /** A full page's heading, level and overlay layers */
    private var heading: SettingsPageHeading? = null
    private var columns: SettingsColumnsLayout? = null
    private var levelLayer: LinearLayout? = null
    private var overlayLayer: FrameLayout? = null

    /** Each open overlay with the view that had the focus when it opened (it gets it back when the overlay closes) */
    private val overlayReturns = mutableListOf<Pair<Fragment, WeakReference<View>?>>()

    /** The page had the focus when a level or overlay was opened or closed; the new top takes it */
    private var layerTakesFocus = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before the child fragments restore: their rows depend on it
        if (savedInstanceState?.containsKey(STATE_FULL_SCREEN) == true) {
            fullScreenLatch = savedInstanceState.getBoolean(STATE_FULL_SCREEN)
        }
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        fullScreenLatch?.let { outState.putBoolean(STATE_FULL_SCREEN, it) }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val full = isFullScreen
        sidePane =
            FrameLayout(ctx).apply {
                id = R.id.lb_settings_side
                clipChildren = false
            }
        panel =
            SettingsPanelFrame(ctx, accent, stripeAtStart = panelAtEnd, stripe = panelStripe && !full).apply {
                id = R.id.lb_settings_panel
                if (!full) setBackgroundColor(panelBackground())
                clipChildren = false
            }
        if (full) buildFullPage(ctx)
        root =
            SettingsPageLayout(ctx, panel, sidePane, panelAtEnd) { width ->
                when {
                    full -> width
                    else -> panelWidthDp?.let { ctx.dp(it) } ?: (width * panelFraction).toInt()
                }
            }.apply {
                if (full) background = SettingsPageWash(ctx, accent) else setBackgroundColor(pageBackground())
            }
        return root
    }

    /** The heading and columns of a full page, and the layer above them for overlays */
    private fun buildFullPage(ctx: Context) {
        val margin = ctx.dp(SettingsPageMetrics.PAGE_MARGIN_DP)
        val heading = SettingsPageHeading(ctx, accent, ruleBleed = margin).also { heading = it }
        val columns =
            SettingsColumnsLayout(ctx) { column ->
                columnList(column)?.listView as? VerticalGridView
            }.also { columns = it }
        val columnsMargin = margin - ctx.dp(SettingsPageMetrics.COLUMN_EDGE_DP)
        val level =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(0, ctx.dp(SettingsPageMetrics.PAGE_TOP_DP), 0, 0)
                addView(
                    heading,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = margin
                        marginEnd = margin
                    },
                )
                addView(
                    columns,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                        marginStart = columnsMargin
                        marginEnd = columnsMargin
                    },
                )
            }
        levelLayer = level
        val overlays =
            FrameLayout(ctx).apply {
                id = R.id.lb_settings_overlay
                clipChildren = false
            }
        overlayLayer = overlays
        panel.addView(level, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        panel.addView(overlays, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    /** The colour behind everything (the old page `background`) */
    protected open fun pageBackground(): Int = SettingsLook.pageBackground

    /** The panel colour: Neon `stage` or the 1dp surface (the main settings panels) */
    protected open fun panelBackground(): Int = SettingsLook.panelBackground

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        if (isFullScreen) {
            if (childFragmentManager.findFragmentById(R.id.lb_settings_column_start) == null) {
                val split = columnCount(rootScreenKey) > 1
                val transaction =
                    childFragmentManager
                        .beginTransaction()
                        .setReorderingAllowed(true)
                        .add(R.id.lb_settings_column_start, SettingsListFragment.newInstance(rootScreenKey, 0, split))
                if (split) transaction.add(R.id.lb_settings_column_end, SettingsListFragment.newInstance(rootScreenKey, 1, split))
                transaction.commitNow()
                if (savedInstanceState == null) animatePanelIn()
            }
            childFragmentManager.addOnBackStackChangedListener(layersChanged)
            view.viewTreeObserver.addOnGlobalFocusChangeListener(focusChanged)
            onLayersChanged()
        } else if (childFragmentManager.findFragmentById(R.id.lb_settings_panel) == null) {
            childFragmentManager
                .beginTransaction()
                .setReorderingAllowed(true)
                .add(R.id.lb_settings_panel, SettingsListFragment.newInstance(rootScreenKey))
                .commitNow()
            if (savedInstanceState == null) animatePanelIn()
        }
    }

    override fun onDestroyView() {
        childFragmentManager.removeOnBackStackChangedListener(layersChanged)
        view?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusChanged)
        heading = null
        columns = null
        levelLayer = null
        overlayLayer = null
        super.onDestroyView()
    }

    /** The old panels faded in and slid in from half their width; a full page only fades in */
    private fun animatePanelIn() {
        panel.alpha = 0f
        val slide = !isFullScreen
        androidx.core.view.OneShotPreDrawListener.add(panel) {
            val distance = if (slide) panel.width / 2f else 0f
            panel.translationX = if (panelAtEnd) distance else -distance
            panel
                .animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(PANEL_IN_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    /** Opens the level [key] in the panel (BACK returns to the current one) */
    fun openScreen(key: String) {
        if (!isFullScreen) {
            openPanel(SettingsListFragment.newInstance(key))
            return
        }
        if (childFragmentManager.isStateSaved) return
        levelTakesFocus = panel.hasFocus()
        layerTakesFocus = levelTakesFocus
        val split = columnCount(key) > 1
        val transaction =
            childFragmentManager
                .beginTransaction()
                .setReorderingAllowed(true)
                .setCustomAnimations(
                    android.R.animator.fade_in,
                    android.R.animator.fade_out,
                    android.R.animator.fade_in,
                    android.R.animator.fade_out,
                ).replace(R.id.lb_settings_column_start, SettingsListFragment.newInstance(key, 0, split))
        val end = childFragmentManager.findFragmentById(R.id.lb_settings_column_end)
        if (split) {
            transaction.replace(R.id.lb_settings_column_end, SettingsListFragment.newInstance(key, 1, split))
        } else if (end != null) {
            transaction.remove(end)
        }
        transaction.addToBackStack(null).commit()
    }

    /** A level that replaces the focused one in the panel takes the focus ([SettingsListHost.takeFocusForNewLevel]) */
    private var levelTakesFocus = false

    override fun takeFocusForNewLevel(): Boolean = levelTakesFocus.also { levelTakesFocus = false }

    /** Shows [fragment] in the panel above the current level (a full page: over it, as [openOverlay]) */
    fun openPanel(fragment: Fragment) {
        if (isFullScreen) {
            openOverlay(fragment)
            return
        }
        if (childFragmentManager.isStateSaved) return
        levelTakesFocus = ::panel.isInitialized && panel.hasFocus()
        childFragmentManager
            .beginTransaction()
            .setReorderingAllowed(true)
            .setCustomAnimations(
                android.R.animator.fade_in,
                android.R.animator.fade_out,
                android.R.animator.fade_in,
                android.R.animator.fade_out,
            ).replace(R.id.lb_settings_panel, fragment)
            .addToBackStack(null)
            .commit()
    }

    /**
     * Shows [fragment] (a choice list, a text box, a confirmation, a page such as Quick Connect) over the current
     * level, which stays on screen behind it (the overlay draws its own scrim) and can't take the focus while it is up;
     * BACK closes it like a level and the focus goes back to the row that opened it. The side panel pages show it in
     * the panel instead, as before.
     */
    fun openOverlay(fragment: Fragment) {
        if (!isFullScreen) {
            openPanel(fragment)
            return
        }
        if (childFragmentManager.isStateSaved) return
        val focused = panel.findFocus()
        layerTakesFocus = focused != null
        // The list that had the focus gives it to its selected row again (the row's view may be rebound meanwhile)
        val returnTo = focused?.let { gridAround(it) ?: it }
        overlayReturns += fragment to returnTo?.let(::WeakReference)
        childFragmentManager
            .beginTransaction()
            .setReorderingAllowed(true)
            .setCustomAnimations(
                android.R.animator.fade_in,
                android.R.animator.fade_out,
                android.R.animator.fade_in,
                android.R.animator.fade_out,
            ).add(R.id.lb_settings_overlay, fragment)
            .addToBackStack(null)
            .commit()
    }

    private fun gridAround(view: View): VerticalGridView? {
        var current: View? = view
        while (current != null && current !== panel) {
            if (current is VerticalGridView) return current
            current = current.parent as? View
        }
        return null
    }

    /** Closes the top level or dialog; false when the first level is showing */
    fun closePanel(): Boolean {
        if (childFragmentManager.backStackEntryCount == 0 || childFragmentManager.isStateSaved) return false
        levelTakesFocus = ::panel.isInitialized && panel.hasFocus()
        layerTakesFocus = levelTakesFocus
        childFragmentManager.popBackStack()
        return true
    }

    override fun onBackPressed(): Boolean {
        val top = topFragment
        if (top is SettingsBackHandler && top.handleBack()) return true
        return closePanel()
    }

    /** The overlays of a full page, the top one last */
    private val overlays: List<Fragment>
        get() = childFragmentManager.fragments.filter { it.id == R.id.lb_settings_overlay && !it.isRemoving }

    /** The list of column 0 (start) or 1 (end) of a full page's level */
    private fun columnList(column: Int): SettingsListFragment? =
        childFragmentManager.findFragmentById(
            if (column == 0) R.id.lb_settings_column_start else R.id.lb_settings_column_end,
        ) as? SettingsListFragment

    /**
     * [columnList], but only a list on screen. With an empty column (a one-column level such as Interface or Profile),
     * [columnList] finds the list the level below left there, kept for BACK.
     */
    private fun shownColumnList(column: Int): SettingsListFragment? = columnList(column)?.takeIf { it.isAdded && !it.isRemoving }

    /** What is on top: the top overlay, else the level (a full page: its start column) */
    val topFragment: Fragment?
        get() =
            if (isFullScreen) {
                overlays.lastOrNull() ?: columnList(0)
            } else {
                childFragmentManager.findFragmentById(R.id.lb_settings_panel)
            }

    /** The level currently in the panel, if the top is a level (a full page: the column with the focus, else the start) */
    val topList: SettingsListFragment?
        get() =
            if (isFullScreen) {
                if (overlays.isNotEmpty()) {
                    null
                } else {
                    columns?.columnOf(panel.findFocus())?.let(::columnList) ?: columnList(0)
                }
            } else {
                childFragmentManager.findFragmentById(R.id.lb_settings_panel) as? SettingsListFragment
            }

    /** The list on screen that has the row [key], if any */
    fun listWith(key: String): SettingsListFragment? =
        childFragmentManager.fragments
            .filterIsInstance<SettingsListFragment>()
            .firstOrNull { it.findPreference<Preference>(key) != null }

    /** Re-reads the rows of every level that is on screen; the others refresh when they show again */
    fun refreshScreens() {
        if (!isAdded) return
        childFragmentManager.fragments.filterIsInstance<SettingsListFragment>().forEach { it.refresh() }
    }

    private val layersChanged = FragmentManager.OnBackStackChangedListener { onLayersChanged() }

    /**
     * Which column has the focus, so BACK to a level gives it back to that column. Only the lists on screen count: on
     * a one-column level, the main page's end list (kept for BACK) lost its mark at every move, so BACK from Interface or
     * Profile left the main page with no focused row (v1.2.53, found by the guide capture on 2026-12-06).
     */
    private val focusChanged =
        ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
            val column = columns?.columnOf(newFocus) ?: return@OnGlobalFocusChangeListener
            shownColumnList(0)?.hadFocus = column == 0
            shownColumnList(1)?.hadFocus = column == 1
        }

    /**
     * A full page's level or overlays changed: the heading names the level, the columns show one or two lists, and
     * only the top layer can take the focus. A closed overlay gives the focus back to the row that opened it.
     */
    private fun onLayersChanged() {
        val level = levelLayer ?: return
        val start = columnList(0)
        start?.let { heading?.title = it.title }
        columns?.twoColumns = columnList(1)?.hasRows == true
        val shown = overlays
        val closed = overlayReturns.filter { (fragment, _) -> fragment !in shown }
        overlayReturns.removeAll(closed)
        val levelHadFocus = level.hasFocus()
        blockFocus(level, shown.isNotEmpty())
        shown.forEachIndexed { index, fragment -> fragment.view?.let { blockFocus(it, index != shown.lastIndex) } }
        val top: View = shown.lastOrNull()?.view ?: level
        val takeFocus = layerTakesFocus
        layerTakesFocus = false
        when {
            // An overlay that didn't take the focus itself
            shown.isNotEmpty() && levelHadFocus -> {
                top.requestFocus()
            }

            closed.isNotEmpty() && takeFocus -> {
                val target = closed.first().second?.get()
                if (target != null && target.isAttachedToWindow && isInside(target, top)) {
                    target.requestFocus()
                } else {
                    // The level under it changed too (eg Seerr's sign-in closed both): its list takes the focus first
                    top.post { focusShownLayer(top) }
                }
            }

            takeFocus -> {
                top.post { focusShownLayer(top) }
            }
        }
    }

    /**
     * After a change that should keep the focus on the page: unless a list or overlay now on screen has it, its column
     * that had it last (else the start column) takes it. The closed level's rows fade out and can hold the focus
     * meanwhile, so the panel having the focus isn't enough.
     */
    private fun focusShownLayer(top: View) {
        if (!isAdded) return
        val focused = panel.findFocus()
        val overlay = overlays.lastOrNull()
        if (overlay != null) {
            val view = overlay.view ?: return
            if (focused == null || !isInside(focused, view)) view.requestFocus()
            return
        }
        val lists = listOfNotNull(shownColumnList(0), shownColumnList(1))
        if (focused != null && lists.any { list -> list.view?.let { isInside(focused, it) } == true }) return
        val list = lists.firstOrNull { it.hadFocus } ?: lists.firstOrNull()
        if (list?.listView?.requestFocus() != true) top.requestFocus()
    }

    private fun isInside(
        view: View,
        ancestor: View,
    ): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    /** Blocks or restores the focus of the layer [view] (keeping the focusability it had) */
    private fun blockFocus(
        view: View,
        block: Boolean,
    ) {
        val group = view as? ViewGroup ?: return
        val saved = group.getTag(R.id.lb_settings_saved_focusability) as? Int
        if (block && saved == null) {
            group.setTag(R.id.lb_settings_saved_focusability, group.descendantFocusability)
            group.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } else if (!block && saved != null) {
            group.setTag(R.id.lb_settings_saved_focusability, null)
            group.descendantFocusability = saved
        }
    }

    /** First show: the panel's selected row. Back from a page above: the row that had focus (base behaviour) */
    override fun onScreenFocus(restoring: Boolean) {
        if (restoring) {
            super.onScreenFocus(true)
            return
        }
        if (!panel.requestFocus()) super.onScreenFocus(false)
    }

    /** Choices and text open in the panel as Leanback's preference dialogs (styled for WeaselPlex) */
    override fun onPreferenceDisplayDialog(
        caller: PreferenceFragmentCompat,
        pref: Preference,
    ): Boolean {
        val fragment: Fragment =
            when (pref) {
                is ListPreference, is MultiSelectListPreference -> SettingsListDialogFragment.newInstance(pref.key)
                is EditTextPreference -> SettingsEditTextFragment.newInstance(pref.key)
                else -> return false
            }
        // The caller list is a child of this page like the dialog (a target must share the fragment manager)
        @Suppress("DEPRECATION")
        fragment.setTargetFragment(caller, 0)
        openOverlay(fragment)
        return true
    }

    /** A short message, as the old screens showed with `Toast` */
    fun toast(
        message: CharSequence,
        long: Boolean = false,
    ) {
        Toast.makeText(requireContext(), message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val PANEL_IN_MS = 300L
        private const val STATE_FULL_SCREEN = "lb_settings.fullScreen"
    }
}

/**
 * The settings panel's frame: the panel background and, on the WeaselTV theme, the 5dp accent stripe along the
 * panel's inner edge, drawn over the content as the old panel did.
 */
class SettingsPanelFrame(
    context: Context,
    accent: Int,
    private val stripeAtStart: Boolean,
    private val stripe: Boolean,
) : FrameLayout(context) {
    private val stripePaint = Paint().apply { color = accent }

    /** The page accent (the Neon stripe) */
    var accent: Int = accent
        set(value) {
            field = value
            stripePaint.color = value
            invalidate()
        }

    private val stripeWidth = context.dp(5).toFloat()

    init {
        setWillNotDraw(false)
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (stripe && SettingsLook.neon) {
            if (stripeAtStart) {
                canvas.drawRect(0f, 0f, stripeWidth, height.toFloat(), stripePaint)
            } else {
                canvas.drawRect(width - stripeWidth, 0f, width.toFloat(), height.toFloat(), stripePaint)
            }
        }
    }
}

/**
 * A settings page's layout: the panel at a fixed width or a fraction of the page, at the start or the end, and the
 * side pane in the rest of the width.
 */
internal class SettingsPageLayout(
    context: Context,
    private val panel: View,
    private val side: View,
    private val panelAtEnd: Boolean,
    private val panelWidth: (pageWidth: Int) -> Int,
) : ViewGroup(context) {
    init {
        clipChildren = false
        addView(side)
        addView(panel)
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val panelPx = panelWidth(width).coerceIn(0, width)
        panel.measure(
            MeasureSpec.makeMeasureSpec(panelPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        side.measure(
            MeasureSpec.makeMeasureSpec(width - panelPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(width, height)
    }

    override fun onLayout(
        changed: Boolean,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
    ) {
        val width = r - l
        val height = b - t
        val panelPx = panel.measuredWidth
        if (panelAtEnd) {
            side.layout(0, 0, width - panelPx, height)
            panel.layout(width - panelPx, 0, width, height)
        } else {
            panel.layout(0, 0, panelPx, height)
            side.layout(panelPx, 0, width, height)
        }
    }
}
