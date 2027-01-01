package com.example.vanish.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import androidx.annotation.AttrRes
import com.example.vanish.CustomizationStorage
import com.example.vanish.R
import com.google.android.material.color.MaterialColors

/** The theme picked in the main settings, for every screen that shows it. */
object VanishTheme {
    private fun styleOf(theme: Int) = when (theme) {
        1 -> R.style.Theme_Vanish_Deep
        2 -> R.style.Theme_Vanish_Vibrating
        3 -> R.style.Theme_Vanish_LowContrast
        4 -> R.style.Theme_Vanish_Colorblind
        5 -> R.style.Theme_Vanish_Neon
        6 -> R.style.Theme_Vanish_Pastel
        else -> R.style.Theme_Vanish
    }

    /** Call before the screen creates its views. Returns the theme now in use. */
    fun apply(activity: Activity): Int {
        val theme = CustomizationStorage.getTheme(activity)
        activity.setTheme(styleOf(theme))
        return theme
    }

    fun color(context: Context, @AttrRes attr: Int): Int = MaterialColors.getColor(context, attr, Color.BLACK)
}
