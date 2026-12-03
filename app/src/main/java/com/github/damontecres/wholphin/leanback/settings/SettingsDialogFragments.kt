package com.github.damontecres.wholphin.leanback.settings

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.os.bundleOf
import androidx.core.view.children
import androidx.fragment.app.Fragment
import androidx.leanback.preference.LeanbackListPreferenceDialogFragmentCompat
import androidx.leanback.preference.LeanbackPreferenceDialogFragmentCompat
import androidx.leanback.widget.VerticalGridView
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.recyclerview.widget.RecyclerView
import com.github.damontecres.wholphin.R
import com.github.damontecres.wholphin.leanback.theme.AppTheme
import com.github.damontecres.wholphin.leanback.theme.NeonColors
import com.github.damontecres.wholphin.leanback.theme.RailAccents
import com.github.damontecres.wholphin.leanback.theme.dp
import androidx.leanback.preference.R as LeanbackPreferenceR

/** A panel fragment that consumes BACK itself first (eg to confirm discarding a change) */
interface SettingsBackHandler {
    /** @return true when BACK was handled and the panel should stay */
    fun handleBack(): Boolean
}

private fun Fragment.settingsAccent(): Int = (parentFragment as? SettingsListHost)?.accent ?: RailAccents.SETTINGS

private fun Fragment.themedInflater(inflater: LayoutInflater): LayoutInflater =
    inflater.cloneInContext(ContextThemeWrapper(requireActivity(), R.style.lb_settings_PreferenceTheme))

/**
 * The choices of a single or multiple choice row: Leanback's own list panel (`LeanbackListPreferenceDialogFragmentCompat`:
 * a radio button or check box per choice, OK picks), restyled as a WeaselPlex settings panel with the panel heading
 * and the settings row look. A single choice closes the panel; multiple choices apply each toggle at once.
 *
 * In the Settings area's bold look it is the centred card instead (owner's "Option B", 2026-12-03): the row's section
 * and title, then one line per choice with a check beside the saved value (each selected value for multiple
 * choices). The list opens on the saved value and scrolls inside the card when it is taller than the screen.
 */
class SettingsListDialogFragment : LeanbackListPreferenceDialogFragmentCompat() {
    private val choiceRows = mutableListOf<View>()

    /** A single choice was picked and the card is closing (a second OK must not close the level below too) */
    private var closing = false

    override fun onGetLayoutInflater(savedInstanceState: Bundle?): LayoutInflater =
        themedInflater(super.onGetLayoutInflater(savedInstanceState))

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? {
        val accent = settingsAccent()
        val pref = preference
        if (!SettingsLook.bold(accent) || pref == null || (pref !is ListPreference && pref !is MultiSelectListPreference)) {
            return super.onCreateView(inflater, container, savedInstanceState)
        }
        val ctx = inflater.context
        val frame = SettingsDialogFrame(ctx, accent)
        frame.card.addView(
            settingsDialogHeader(ctx, accent, pref.sectionTitle(), pref.dialogTitle ?: pref.title ?: ""),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        pref.dialogMessage?.takeIf { it.isNotBlank() }?.let { message ->
            frame.card.addView(
                AppCompatTextView(ctx).apply {
                    styleCardBody()
                    text = message
                    val side = ctx.dp(SettingsDialogLook.SIDE_PADDING_DP)
                    setPadding(side, 0, side, ctx.dp(SettingsDialogLook.HEADER_BOTTOM_DP))
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        }
        val list =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
        choiceRows.clear()
        val labels = (pref as? ListPreference)?.entries ?: (pref as MultiSelectListPreference).entries ?: emptyArray()
        val values = (pref as? ListPreference)?.entryValues ?: (pref as MultiSelectListPreference).entryValues ?: emptyArray()
        values.forEachIndexed { index, value ->
            val row =
                choiceRow(ctx, accent, labels.getOrNull(index) ?: value, isChosen(value.toString())) {
                    onChoice(value.toString())
                }
            list.addView(settingsDialogDivider(ctx, accent))
            list.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            choiceRows += row
        }
        frame.card.addView(
            ScrollView(ctx).apply {
                isFocusable = false
                isVerticalScrollBarEnabled = false
                addView(list)
            },
            // Wraps the choices, and shrinks (weight) to scroll inside the card when they would not fit
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        return frame
    }

    /** Whether [value] is the saved value (single) or one of the saved values (multiple) */
    private fun isChosen(value: String): Boolean =
        when (val pref = preference) {
            is ListPreference -> pref.value == value
            is MultiSelectListPreference -> value in pref.values
            else -> false
        }

    /**
     * OK on a choice, as Leanback's list did: a single choice saves the value and closes; a multiple choice toggles
     * the value and saves the set at once, staying open
     */
    private fun onChoice(value: String) {
        when (val pref = preference) {
            is ListPreference -> {
                if (closing) return
                closing = true
                if (pref.callChangeListener(value)) pref.value = value
                close()
            }

            is MultiSelectListPreference -> {
                val selected = pref.values.toMutableSet()
                if (!selected.remove(value)) selected += value
                if (pref.callChangeListener(selected)) pref.values = selected
                refreshChecks()
            }
        }
    }

    private fun refreshChecks() {
        val values = (preference as? MultiSelectListPreference)?.entryValues ?: return
        choiceRows.forEachIndexed { index, row ->
            values.getOrNull(index)?.let { setChoiceChecked(row, isChosen(it.toString())) }
        }
    }

    private fun close() {
        (parentFragment as? SettingsPageFragment)?.closePanel() ?: parentFragmentManager.popBackStack()
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        if (view is SettingsDialogFrame) {
            // Open on the saved value (the first selected one for multiple choices)
            val values = (preference as? ListPreference)?.entryValues ?: (preference as? MultiSelectListPreference)?.entryValues
            val start = values?.indexOfFirst { isChosen(it.toString()) }?.takeIf { it >= 0 } ?: 0
            choiceRows.getOrNull(start)?.let { row ->
                row.requestFocus()
                row.post { if (isAdded && !row.hasFocus()) row.requestFocus() }
            }
            return
        }
        val accent = settingsAccent()
        val frame = view.findViewById<LinearLayout>(LeanbackPreferenceR.id.main_frame) ?: view as? LinearLayout ?: return
        frame.background = null
        frame.elevation = 0f
        frame.clipChildren = false
        val titleContainer = view.findViewById<View>(LeanbackPreferenceR.id.decor_title_container)
        val title = view.findViewById<TextView>(LeanbackPreferenceR.id.decor_title)?.text ?: preference?.dialogTitle ?: ""
        titleContainer?.visibility = View.GONE
        val header = SettingsPanelHeader(requireContext(), accent).apply { this.title = title }
        frame.addView(header, 0, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        view.findViewById<TextView>(android.R.id.message)?.let { SettingsLook.styleBody(it) }
        val grid = view.findViewById<VerticalGridView>(android.R.id.list) ?: return
        val horizontal =
            view.context.dp((parentFragment as? SettingsListHost)?.choiceListHorizontalPaddingDp ?: if (SettingsLook.neon) 32 else 16)
        val vertical = view.context.dp(SettingsLook.LIST_EDGE_DP)
        grid.setPadding(horizontal, vertical, horizontal, vertical)
        grid.clipToPadding = false
        grid.clipChildren = false
        SettingsLook.clipToOwnBounds(grid)
        grid.addOnChildAttachStateChangeListener(
            object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(child: View) = styleChoice(child, accent)

                override fun onChildViewDetachedFromWindow(child: View) {}
            },
        )
        // Open on the current value, as the old choice dialogs marked it
        (preference as? ListPreference)?.let { pref ->
            val index = pref.findIndexOfValue(pref.value)
            if (index >= 0) grid.selectedPosition = index
        }
    }

    private fun styleChoice(
        item: View,
        accent: Int,
    ) {
        item.background = SettingsLook.rowBackground(item.context, accent)
        item.minimumHeight = item.context.dp(48)
        item.findViewById<TextView>(android.R.id.title)?.let { SettingsLook.styleTitle(it, accent) }
        (item as? ViewGroup)?.children?.filterIsInstance<CompoundButton>()?.forEach { button ->
            val on = if (SettingsLook.neon) accent else AppTheme.palette.primary
            val off = if (SettingsLook.neon) NeonColors.MID else AppTheme.palette.onSurfaceVariant
            button.buttonTintList =
                android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(on, off),
                )
        }
    }

    override fun onDestroyView() {
        choiceRows.clear()
        super.onDestroyView()
    }

    companion object {
        fun newInstance(key: String): SettingsListDialogFragment =
            SettingsListDialogFragment().apply { arguments = bundleOf(LeanbackPreferenceDialogFragmentCompat.ARG_KEY to key) }
    }
}

/** The title of the section (the nearest [PreferenceCategory]) holding this row, for the bold card's eyebrow */
private fun Preference.sectionTitle(): CharSequence? =
    generateSequence(parent as Preference?) { it.parent }
        .filterIsInstance<PreferenceCategory>()
        .firstOrNull()
        ?.title
        ?.takeIf { it.isNotBlank() }

/**
 * A choice in the bold card (`.tv-choice`): the check column (the accent check on a chosen value) and the label.
 * Focused, the line fills with the accent and its check and label turn dark.
 */
private fun choiceRow(
    context: Context,
    accent: Int,
    label: CharSequence,
    checked: Boolean,
    onClick: () -> Unit,
): LinearLayout =
    LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        isClickable = true
        minimumHeight = context.dp(SettingsDialogLook.CHOICE_MIN_HEIGHT_DP)
        val h = context.dp(SettingsDialogLook.CHOICE_PADDING_H_DP)
        val v = context.dp(SettingsDialogLook.CHOICE_PADDING_V_DP)
        setPadding(h, v, h, v)
        background =
            StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), ColorDrawable(accent))
                addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(accent))
                addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
            }
        val onDark =
            { rest: Int ->
                ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                    intArrayOf(SettingsLook.ON_FILL, SettingsLook.ON_FILL, rest),
                )
            }
        addView(
            ImageView(context).apply {
                setImageResource(SettingsIcons.CHECK)
                imageTintList = onDark(accent)
                isDuplicateParentStateEnabled = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(context.dp(SettingsDialogLook.CHECK_DP), context.dp(SettingsDialogLook.CHECK_DP)),
        )
        addView(
            AppCompatTextView(context).apply {
                with(SettingsLook) { setFont(17f, 500, 1.2f) }
                setTextColor(onDark(NeonColors.TEXT))
                isDuplicateParentStateEnabled = true
                text = label
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(SettingsDialogLook.CHOICE_GAP_DP)
            },
        )
        setChoiceChecked(this, checked)
        setOnClickListener { onClick() }
    }

/** Shows or hides the check of a [choiceRow] (the column keeps its width) and tells accessibility services */
private fun setChoiceChecked(
    row: View,
    checked: Boolean,
) {
    // The check is the row's first child
    (row as? ViewGroup)?.getChildAt(0)?.visibility = if (checked) View.VISIBLE else View.INVISIBLE
    row.accessibilityDelegate =
        object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: android.view.accessibility.AccessibilityNodeInfo,
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.isCheckable = true
                info.isChecked = checked
            }
        }
}

/**
 * The text editor of a text row (the old `StringInputDialog`), in the settings panel: the title, the field (up to
 * [SettingsEditTextPreference.maxLines] lines) and Cancel / Save. Done on the keyboard saves a one-line field. With
 * [SettingsEditTextPreference.confirmDiscard], leaving with changes asks to discard them.
 */
class SettingsEditTextFragment :
    LeanbackPreferenceDialogFragmentCompat(),
    SettingsBackHandler {
    private var field: EditText? = null
    private var initial: String = ""

    private val editPreference: SettingsEditTextPreference? get() = preference as? SettingsEditTextPreference

    override fun onGetLayoutInflater(savedInstanceState: Bundle?): LayoutInflater =
        themedInflater(super.onGetLayoutInflater(savedInstanceState))

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = inflater.context
        val accent = settingsAccent()
        val bold = SettingsLook.bold(accent)
        val pref = editPreference
        initial = pref?.text.orEmpty()
        val title = pref?.dialogTitle ?: pref?.title ?: ""
        val maxLines = pref?.maxLines ?: 1
        val edit =
            settingsDialogEditText(ctx, accent).apply {
                setText(initial)
                inputType =
                    (pref?.inputType ?: InputType.TYPE_CLASS_TEXT).let {
                        if (maxLines > 1) it or InputType.TYPE_TEXT_FLAG_MULTI_LINE else it
                    }
                if (maxLines > 1) {
                    isSingleLine = false
                    setLines(maxLines.coerceAtMost(10))
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    imeOptions = EditorInfo.IME_ACTION_NONE
                    isVerticalScrollBarEnabled = true
                } else {
                    isSingleLine = true
                    imeOptions = EditorInfo.IME_ACTION_DONE
                    setOnEditorActionListener { _, actionId, event ->
                        if (actionId == EditorInfo.IME_ACTION_DONE ||
                            (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP)
                        ) {
                            save()
                            true
                        } else {
                            false
                        }
                    }
                }
            }
        field = edit
        val cancelButton = settingsButton(ctx, ctx.getString(R.string.cancel), accent) { cancel() }
        val saveButton = settingsButton(ctx, ctx.getString(R.string.save), accent) { save() }
        val body =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                if (bold) {
                    val side = ctx.dp(SettingsDialogLook.SIDE_PADDING_DP)
                    setPadding(side, 0, side, side)
                } else {
                    val pad = ctx.dp(if (SettingsLook.neon) 32 else 16)
                    setPadding(pad, ctx.dp(16), pad, ctx.dp(16))
                }
            }
        body.addView(edit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val buttons =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER
            }
        if (bold) {
            addCardButtons(ctx, buttons, cancelButton, saveButton)
        } else {
            buttons.addView(
                cancelButton,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = ctx.dp(8) },
            )
            buttons.addView(
                saveButton,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ctx.dp(8) },
            )
        }
        body.addView(
            buttons,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(if (bold) SettingsDialogLook.SECTION_GAP_DP else 16)
            },
        )
        val scroll =
            android.widget.ScrollView(ctx).apply {
                isFillViewport = false
                addView(body)
            }
        if (bold) {
            // The bold look: the centred card over the dimmed page, the field and buttons under the card's heading
            val frame = SettingsDialogFrame(ctx, accent)
            frame.card.addView(
                settingsDialogHeader(ctx, accent, pref?.sectionTitle(), title),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            scroll.isFocusable = false
            frame.card.addView(
                scroll,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            return frame
        }
        val column =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
            }
        column.addView(
            SettingsPanelHeader(ctx, accent).apply { this.title = title },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        column.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return column
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        field?.requestFocus()
    }

    private fun save() {
        val pref = editPreference ?: return close()
        val text = field?.text?.toString().orEmpty()
        if (pref.callChangeListener(text)) pref.text = text
        close()
    }

    private fun cancel() {
        if (!handleBack()) close()
    }

    private fun close() {
        (parentFragment as? SettingsPageFragment)?.closePanel() ?: parentFragmentManager.popBackStack()
    }

    override fun handleBack(): Boolean {
        val pref = editPreference
        val changed = field?.text?.toString().orEmpty() != initial
        if (pref?.confirmDiscard == true && changed) {
            showConfirmDialog(
                requireContext(),
                settingsAccent(),
                getString(R.string.discard_change),
                null,
                onConfirm = { close() },
            )
            return true
        }
        return false
    }

    override fun onDestroyView() {
        field = null
        super.onDestroyView()
    }

    companion object {
        fun newInstance(key: String): SettingsEditTextFragment =
            SettingsEditTextFragment().apply {
                arguments =
                    bundleOf(LeanbackPreferenceDialogFragmentCompat.ARG_KEY to key)
            }
    }
}

/**
 * A custom page inside the settings panel (Quick Connect, PIN, release notes, license text, Seerr server forms):
 * the panel heading over [onCreateContent]. Leanback Preference has no widget for these, so they are plain
 * fragments in the panel's stack, like Leanback's own preference dialogs.
 *
 * In the Settings area's bold look the page is the centred card over the dimmed page instead ([SettingsDialogFrame],
 * [cardWidthDp] wide), with the card's heading; the content scrolls inside the card when it is taller than the screen.
 */
abstract class SettingsPanelPage : Fragment() {
    protected val accent: Int get() = settingsAccent()

    protected val page: SettingsPageFragment? get() = parentFragment as? SettingsPageFragment

    /** Whether the page is the bold look's centred card */
    protected val bold: Boolean get() = SettingsLook.bold(accent)

    /** The heading */
    abstract fun title(context: Context): CharSequence

    /** The small accent line over the heading in the bold card (eg the section); none by default */
    open fun eyebrow(context: Context): CharSequence? = null

    /** The bold card's width; wider for forms with long values, up to [SettingsDialogLook.WIDE_CARD_WIDTH_DP] */
    open val cardWidthDp: Int get() = SettingsDialogLook.CARD_WIDTH_DP

    /** The content under the heading */
    abstract fun onCreateContent(
        context: Context,
        container: LinearLayout,
    )

    final override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        if (bold) {
            val frame = SettingsDialogFrame(ctx, accent, cardWidthDp.coerceAtMost(SettingsDialogLook.WIDE_CARD_WIDTH_DP))
            frame.card.addView(
                settingsDialogHeader(ctx, accent, eyebrow(ctx), title(ctx)),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            val content =
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    val side = ctx.dp(SettingsDialogLook.SIDE_PADDING_DP)
                    setPadding(side, 0, side, side)
                }
            onCreateContent(ctx, content)
            frame.card.addView(
                ScrollView(ctx).apply {
                    isFocusable = false
                    addView(content)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            return frame
        }
        val column =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
            }
        column.addView(
            SettingsPanelHeader(ctx, accent).apply { title = title(ctx) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        val content =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val pad = ctx.dp(if (SettingsLook.neon) 32 else 16)
                setPadding(pad, ctx.dp(16), pad, ctx.dp(16))
                clipChildren = false
                clipToPadding = false
            }
        onCreateContent(ctx, content)
        column.addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return column
    }

    /** Closes this page */
    fun close() {
        page?.closePanel() ?: parentFragmentManager.popBackStack()
    }
}
