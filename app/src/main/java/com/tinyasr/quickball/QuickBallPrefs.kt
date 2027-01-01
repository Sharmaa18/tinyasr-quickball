package com.tinyasr.quickball

import android.content.Context

enum class AsrLanguage(val code: String, val badge: String, val displayName: String) {
    ENGLISH("en", "EN", "English"),
    HINDI("hi", "HI", "Hindi (हिन्दी)");

    fun toggled(): AsrLanguage = if (this == ENGLISH) HINDI else ENGLISH

    companion object {
        fun fromCode(code: String?): AsrLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ENGLISH
    }
}

class QuickBallPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("tinyasr_quickball_prefs", Context.MODE_PRIVATE)

    var activeLanguage: AsrLanguage
        get() = AsrLanguage.fromCode(prefs.getString(KEY_LANG, AsrLanguage.ENGLISH.code))
        set(value) {
            prefs.edit().putString(KEY_LANG, value.code).apply()
        }

    var ballX: Int
        get() = prefs.getInt(KEY_BALL_X, -1)
        set(value) {
            prefs.edit().putInt(KEY_BALL_X, value).apply()
        }

    var ballY: Int
        get() = prefs.getInt(KEY_BALL_Y, 280)
        set(value) {
            prefs.edit().putInt(KEY_BALL_Y, value).apply()
        }

    var autoInsertEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_INSERT, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_INSERT, value).apply()
        }

    var useParagraphModel: Boolean
        get() = prefs.getBoolean(KEY_USE_PARA, true)
        set(value) {
            prefs.edit().putBoolean(KEY_USE_PARA, value).apply()
        }

    var beamWidth: Int
        get() = prefs.getInt(KEY_BEAM, 4)
        set(value) {
            prefs.edit().putInt(KEY_BEAM, value.coerceIn(1, 8)).apply()
        }

    companion object {
        private const val KEY_LANG = "active_lang"
        private const val KEY_BALL_X = "ball_x"
        private const val KEY_BALL_Y = "ball_y"
        private const val KEY_AUTO_INSERT = "auto_insert"
        private const val KEY_USE_PARA = "use_para"
        private const val KEY_BEAM = "beam_width"
    }
}
