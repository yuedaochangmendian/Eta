package io.github.mangi.eta.ui.state

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.eta.config.PowerAssistantTarget
import io.github.mangi.eta.config.Prefs

/** 只用于断连后的界面展示；从不作为 Hook 配置来源，也不接收离线配置修改。 */
internal class EnhancementSettingsHistory(context: Context) {
    private val snapshot = context.applicationContext.getSharedPreferences("eta_enhancement_ui_history", Context.MODE_PRIVATE)

    val hasConnected: Boolean get() = snapshot.getBoolean("has_connected", false)

    fun captureConnected(preferences: SharedPreferences) {
        snapshot.edit().apply {
            putBoolean("has_connected", true)
            Prefs.Keys.BOOLEAN_DEFAULTS.filterKeys { it !in Prefs.Keys.LOCAL_AGENT_KEYS }.forEach { (key, default) ->
                putBoolean(key, preferences.getBoolean(key, default))
            }
            NAV_INT_DEFAULTS.forEach { (key, default) ->
                putInt(key, preferences.getInt(key, default))
            }
            NAV_STRING_KEYS.forEach { key ->
                putString(key, preferences.getString(key, "").orEmpty())
            }
            putString(Prefs.Keys.POWER_KEY_ASSISTANT_TARGET, Prefs.powerAssistantTarget(preferences).persistedValue)
        }.apply()
    }

    fun checked(key: String, default: Boolean): Boolean = snapshot.getBoolean(key, default)

    fun powerTarget(): PowerAssistantTarget = Prefs.powerAssistantTarget(snapshot)

    fun recordCommittedBoolean(key: String, value: Boolean) {
        if (key !in Prefs.Keys.LOCAL_AGENT_KEYS) snapshot.edit().putBoolean(key, value).apply()
    }

    fun recordCommittedTarget(target: PowerAssistantTarget) {
        snapshot.edit().putString(Prefs.Keys.POWER_KEY_ASSISTANT_TARGET, target.persistedValue).apply()
    }

    fun intValue(key: String, default: Int): Int = snapshot.getInt(key, default)

    fun stringValue(key: String, default: String): String = snapshot.getString(key, default) ?: default

    fun recordCommittedInt(key: String, value: Int) {
        snapshot.edit().putInt(key, value).apply()
    }

    fun recordCommittedString(key: String, value: String) {
        snapshot.edit().putString(key, value).apply()
    }

    private companion object {
        val NAV_INT_DEFAULTS = mapOf(
            Prefs.Keys.NAV_LENGTH to 100,
            Prefs.Keys.NAV_THICKNESS to 100,
            Prefs.Keys.NAV_BOTTOM_OFFSET to 0,
            Prefs.Keys.NAV_IDLE_OPACITY to 65,
            Prefs.Keys.NAV_ACTIVE_OPACITY to 100,
            Prefs.Keys.NAV_IDLE_DELAY to 20,
            Prefs.Keys.NAV_BOTTOM_INSET_MODE to 0,
            Prefs.Keys.NAV_BOTTOM_INSET_DP to 0,
            Prefs.Keys.NAV_OCR_HOLD_MS to 800,
            Prefs.Keys.NAV_OCR_ACTION to 1,
            Prefs.Keys.NAV_HANDLE_OPEN_START to 45,
            Prefs.Keys.NAV_HANDLE_OPEN_END to 90,
            Prefs.Keys.NAV_HANDLE_CLOSE_START to 90,
            Prefs.Keys.NAV_HANDLE_CLOSE_END to 35,
            Prefs.Keys.NAV_HANDLE_OPEN_CURVE to 1,
            Prefs.Keys.NAV_HANDLE_CLOSE_CURVE to 1,
            Prefs.Keys.NAV_HANDLE_OPEN_STRENGTH to 100,
            Prefs.Keys.NAV_HANDLE_CLOSE_STRENGTH to 100,
            Prefs.Keys.NAV_SIDE_BACK_MATERIAL to 0,
            Prefs.Keys.NAV_SIDE_BACK_BLUR_RADIUS to 22,
            Prefs.Keys.NAV_SIDE_BACK_BLUR_TINT to 24,
            Prefs.Keys.NAV_SIDE_BACK_MATERIAL_RADIUS to 100,
            Prefs.Keys.NAV_SIDE_BACK_MATERIAL_OPACITY to 100,
        )
        val NAV_STRING_KEYS = listOf(
            Prefs.Keys.NAV_COLOR_ON_DARK,
            Prefs.Keys.NAV_COLOR_ON_LIGHT,
        )
    }
}
