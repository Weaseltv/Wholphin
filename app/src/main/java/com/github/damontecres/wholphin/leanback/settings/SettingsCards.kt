package com.github.damontecres.wholphin.leanback.settings

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.leanback.widget.VerticalGridView

/**
 * WeaselPlex Settings in the phone design (Option B, 2026-12-03): each group of rows sits in a rounded card under its
 * yellow caps label, like the WeaselPlex phone app's Settings. Only the WeaselPlex settings look
 * ([SettingsLook.bold]) draws cards; other accents (view options panels) keep their plain lists.
 */
internal object SettingsCards {
    /** Draws the cards (background, border, dividers) behind the rows of [grid] */
    fun install(
        grid: VerticalGridView,
        accent: Int,
    ) {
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

    /** A mutable copy of the icon [res], tinted [color] */
    fun tinted(
        context: Context,
        res: Int,
        color: Int,
    ): Drawable? =
        ContextCompat.getDrawable(context, res)?.mutate()?.also { it.setTint(color) }

    /** The WeaselPlex mascot crest beside the Settings heading (weaselfin flavor only, so resolved by name) */
    fun crest(context: Context): Drawable? {
        val id = context.resources.getIdentifier("weaselplex_mascot", "drawable", context.packageName)
        return if (id != 0) ContextCompat.getDrawable(context, id) else null
    }
}
