package io.github.mangi.eta.hook.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationAppearanceTest {

    @Test
    fun defaultsFollowStockWhenNothingEnabled() {
        val style = NavigationAppearance.from(emptyMap<String, Any>())
        assertFalse(style.enabled)
        assertEquals(100, style.lengthPercent)
        assertEquals(100, style.thicknessPercent)
        assertEquals(0, style.bottomOffsetTenths)
        assertEquals(65, style.idleOpacity)
        assertEquals(100, style.activeOpacity)
        assertEquals(20, style.idleDelayTenths)
        assertTrue(style.animateOpacity)
        assertFalse(style.changesDrawing())
    }

    @Test
    fun invalidNumbersAndColorsFallBackToDefaults() {
        val style = NavigationAppearance.from(
            mapOf(
                NavigationAppearance.ENABLED to true,
                NavigationAppearance.LENGTH to 151,
                NavigationAppearance.THICKNESS to 10,
                NavigationAppearance.BOTTOM to 3,
                NavigationAppearance.DARK_BACKGROUND to "#12",
                NavigationAppearance.LIGHT_BACKGROUND to "aabbcc",
                NavigationAppearance.IDLE_OPACITY to 101,
                NavigationAppearance.ACTIVE_OPACITY to 40,
                NavigationAppearance.IDLE_DELAY to 12,
                NavigationAppearance.OPACITY_ANIMATION to false,
            ),
        )
        assertEquals(100, style.lengthPercent)
        assertEquals(100, style.thicknessPercent)
        assertEquals(0, style.bottomOffsetTenths)
        assertEquals(0, style.darkBackgroundTint)
        assertEquals(0xffaabbcc.toInt(), style.lightBackgroundTint)
        assertEquals(65, style.idleOpacity)
        assertEquals(40, style.activeOpacity)
        assertEquals(20, style.idleDelayTenths)
        assertFalse(style.animateOpacity)
    }

    @Test
    fun colorNormalizationAndLabels() {
        assertEquals("#A1B2C3", NavigationAppearance.normalizeColor("a1b2c3"))
        assertEquals("#A1B2C3", NavigationAppearance.normalizeColor(" #A1B2C3 "))
        assertEquals("", NavigationAppearance.normalizeColor("  "))
        assertNull(NavigationAppearance.normalizeColor("#GGGGGG"))
        assertEquals("跟随系统", NavigationAppearance.colorLabel(""))
        assertEquals("#A1B2C3", NavigationAppearance.colorLabel("#A1B2C3"))
    }

    @Test
    fun shapeAppliesLengthThicknessOffsetAndClamps() {
        val style = NavigationAppearance(
            enabled = true,
            thicknessPercent = 150,
            bottomOffsetTenths = 20,
        )
        val shape = style.shape(
            width = 300,
            height = 100,
            nativeHeight = 10,
            pressedHeight = 10f,
            nativeBottom = 20,
            nativeRadius = 5,
            density = 3f,
        )
        // bottom = 100 - 20 - 20*3/10 = 74; thickness = 15; radius = min(150, 15)/2? native 5*15/10=7.5
        assertEquals(59f, shape.top, 0.001f)
        assertEquals(74f, shape.bottom, 0.001f)
        assertEquals(7.5f, shape.radius, 0.001f)
    }

    @Test
    fun disabledAppearanceKeepsNativeGeometry() {
        val style = NavigationAppearance(enabled = false, thicknessPercent = 200, bottomOffsetTenths = 80)
        val shape = style.shape(300, 100, 10, 10f, 20, 5, 3f)
        assertEquals(70f, shape.top, 0.001f)
        assertEquals(80f, shape.bottom, 0.001f)
        assertEquals(5f, shape.radius, 0.001f)
    }

    @Test
    fun colorBlendsDarkAndLightTints() {
        val style = NavigationAppearance(
            enabled = true,
            darkBackgroundTint = 0xff000000.toInt(),
            lightBackgroundTint = 0xffffffff.toInt(),
        )
        assertEquals(0xff000000.toInt(), style.color(0xff00ff00.toInt(), 0f))
        assertEquals(0xffffffff.toInt(), style.color(0xff00ff00.toInt(), 1f))
        assertEquals(0xff808080.toInt(), style.color(0xff00ff00.toInt(), 0.5f))
    }

    @Test
    fun opacityInterpolatesBetweenIdleAndActive() {
        val style = NavigationAppearance(
            enabled = true,
            opacityEnabled = true,
            idleOpacity = 0,
            activeOpacity = 100,
        )
        val bright = 0xff112233.toInt()
        assertEquals(0x00112233, style.opacityAt(bright, 0f, 0f))
        assertEquals(0xff112233.toInt(), style.opacityAt(bright, 0f, 1f))
        assertEquals(0x80112233.toInt(), style.opacityAt(bright, 0f, 0.5f))
    }

    @Test
    fun bottomInsetGlobalModeAndSizeValidation() {
        assertEquals(0, NavigationBottomInset.globalDp(emptyMap<String, Any>()))
        assertEquals(24, NavigationBottomInset.globalDp(mapOf(NavigationBottomInset.SIZE to 24)))
        assertEquals(48, NavigationBottomInset.globalDp(mapOf(NavigationBottomInset.SIZE to 100)))
        assertEquals(-1, NavigationBottomInset.globalDp(mapOf(NavigationBottomInset.GLOBAL_MODE to 1)))
        assertTrue(NavigationBottomInset.isGlobalPreference(NavigationBottomInset.ENABLED))
        assertTrue(NavigationBottomInset.isGlobalPreference(NavigationBottomInset.SIZE))
        assertFalse(NavigationBottomInset.isGlobalPreference("handle_length_percent"))
    }

    @Test
    fun blendArgbIgnoresNonFiniteRatio() {
        assertEquals(0xff112233.toInt(), NavigationAppearance.blendArgb(0xff112233.toInt(), 0xffffffff.toInt(), Float.NaN))
    }

    @Test
    fun styledWidthPreservesOriginalStockWidth() {
        val style = NavigationAppearance(enabled = true, lengthPercent = 50)
        val width = NavigationAppearance.Width()
        assertEquals(60, width.update(120, nativeLayout = true, style))
        // 同一原始宽度重复布局不会继续减半。
        assertEquals(60, width.update(60, nativeLayout = false, style))
        // 系统布局变更时重新记录原始宽度。
        assertEquals(80, width.update(160, nativeLayout = false, style))
    }
}
