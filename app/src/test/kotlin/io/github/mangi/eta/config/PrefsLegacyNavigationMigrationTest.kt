package io.github.mangi.eta.config

import android.content.Context
import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 旧版 ColorOS++ 导航长按动作偏好迁移到 Eta 原圈定即搜实现。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PrefsLegacyNavigationMigrationTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private lateinit var preferences: SharedPreferences

    @Before
    fun setUp() {
        preferences = context.getSharedPreferences("test_legacy_navigation", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
    }

    @After
    fun tearDown() {
        Prefs.attachRemote(null)
    }

    @Test
    fun legacyNonSearchActionNoLongerDisablesGestureBarCircleToSearch() {
        preferences.edit()
            .putInt("ocr_handle_action", 0)
            .putBoolean(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH, false)
            .putBoolean("ocr_handle_google_screen", true)
            .commit()
        Prefs.attachRemote(preferences)
        // UI 迁移前：旧版「跟随系统（小布识屏）」残留的 false 不应继续关闭 Eta 的手势条长按。
        assertTrue(Prefs.isEnabled(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH))

        Prefs.migrateLegacyNavigationPreferences(preferences)

        assertFalse(preferences.contains("ocr_handle_action"))
        assertFalse(preferences.contains("ocr_handle_google_screen"))
        assertTrue(preferences.getBoolean(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH, false))
        assertTrue(Prefs.isEnabled(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH))
    }

    @Test
    fun legacySearchActionKeepsExplicitOffPreference() {
        preferences.edit()
            .putInt("ocr_handle_action", 1)
            .putBoolean(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH, false)
            .commit()
        Prefs.attachRemote(preferences)
        Prefs.migrateLegacyNavigationPreferences(preferences)

        assertFalse(preferences.contains("ocr_handle_action"))
        assertFalse(Prefs.isEnabled(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH))
    }

    @Test
    fun explicitCircleToSearchOffWithoutLegacyKeyIsRespected() {
        preferences.edit()
            .putBoolean(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH, false)
            .commit()
        Prefs.attachRemote(preferences)
        assertFalse(Prefs.isEnabled(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH))
        Prefs.migrateLegacyNavigationPreferences(preferences)
        assertFalse(Prefs.isEnabled(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH))
    }
}
