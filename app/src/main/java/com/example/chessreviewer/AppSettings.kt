package com.example.chessreviewer

import android.content.Context
import android.graphics.Color

object AppSettings {
    private const val PREFS_NAME = "chess_app_prefs"
    private const val KEY_DARK_THEME = "dark_theme"
    private const val KEY_ARROW_COLOR = "arrow_color"

    data class ArrowColorOption(val name: String, val color: Int)

    val arrowColorOptions = listOf(
        ArrowColorOption("Emerald", Color.rgb(46, 204, 113)),
        ArrowColorOption("Sky Blue", Color.rgb(52, 152, 219)),
        ArrowColorOption("Amber", Color.rgb(241, 196, 15)),
        ArrowColorOption("Coral Red", Color.rgb(231, 76, 60)),
        ArrowColorOption("Violet", Color.rgb(155, 89, 182)),
        ArrowColorOption("Cyan", Color.rgb(26, 188, 156)),
        ArrowColorOption("Crisp White", Color.rgb(245, 247, 250))
    )

    fun defaultArrowColor(): Int = arrowColorOptions.first().color

    fun isDarkTheme(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DARK_THEME, true)
    }

    fun setDarkTheme(context: Context, dark: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DARK_THEME, dark)
            .apply()
    }

    fun arrowColor(context: Context): Int {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_ARROW_COLOR, defaultArrowColor())
    }

    fun setArrowColor(context: Context, color: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_ARROW_COLOR, color)
            .apply()
    }
}
