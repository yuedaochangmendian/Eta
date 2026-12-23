package io.github.mangi.eta.hook.navigation

import java.util.Locale
import kotlin.math.roundToInt

/**
 * 导航小横条外观与不透明度配置。
 *
 * 从 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NavigationAppearance` 移植，保持相同偏好键名与数值校验规则，便于后续同步。
 */
internal data class NavigationAppearance(
    val enabled: Boolean = false,
    val lengthPercent: Int = DEFAULT_PERCENT,
    val thicknessPercent: Int = DEFAULT_PERCENT,
    val bottomOffsetTenths: Int = 0,
    val darkBackgroundTint: Int = 0,
    val lightBackgroundTint: Int = 0,
    val opacityEnabled: Boolean = false,
    val idleOpacity: Int = DEFAULT_IDLE_OPACITY,
    val activeOpacity: Int = DEFAULT_ACTIVE_OPACITY,
    val idleDelayTenths: Int = DEFAULT_IDLE_DELAY,
    val animateOpacity: Boolean = true,
) {
    data class Shape(val top: Float, val bottom: Float, val radius: Float)

    fun changesDrawing(): Boolean =
        opacityEnabled || enabled && (thicknessPercent != DEFAULT_PERCENT || bottomOffsetTenths != 0 || hasTint())

    fun hasTint(): Boolean = darkBackgroundTint != 0 || lightBackgroundTint != 0

    fun shape(
        width: Int,
        height: Int,
        nativeHeight: Int,
        pressedHeight: Float,
        nativeBottom: Int,
        nativeRadius: Int,
        density: Float,
    ): Shape {
        val bottom = (height - nativeBottom - (if (enabled) bottomOffsetTenths * density / 10f else 0f))
            .coerceIn(1f, height.toFloat())
        val thickness = (pressedHeight * (if (enabled) thicknessPercent / 100f else 1f)).coerceIn(1f, bottom)
        val radius = if (nativeHeight > 0) {
            minOf(minOf(width.toFloat(), thickness) / 2f, nativeRadius * thickness / nativeHeight)
        } else {
            minOf(width.toFloat(), thickness) / 2f
        }
        return Shape(bottom - thickness, bottom, radius)
    }

    fun color(nativeColor: Int, darkIntensity: Float): Int {
        if (!enabled || !darkIntensity.isFinite() || !hasTint()) return nativeColor
        // SystemUI 在深色背景上使用浅色横条，随 darkIntensity 升高反向过渡。
        val nearDark = if (darkBackgroundTint == 0) nativeColor else darkBackgroundTint
        val nearLight = if (lightBackgroundTint == 0) nativeColor else lightBackgroundTint
        val rgb = blendArgb(nearDark, nearLight, darkIntensity.coerceIn(0f, 1f))
        return (nativeColor and 0xff000000.toInt()) or (rgb and 0x00ffffff)
    }

    fun opacityColor(current: Int, bright: Int, faded: Int, idle: Boolean, darkIntensity: Float): Int {
        // 原生交互事件不可用时，按系统自身在明亮与淡化颜色之间的进度估算活跃度。
        var projection = 0
        var distance = 0
        for (shift in 0..24 step 8) {
            val start = (faded ushr shift) and 255
            val delta = ((bright ushr shift) and 255) - start
            projection += delta * (((current ushr shift) and 255) - start)
            distance += delta * delta
        }
        val activity = if (distance == 0) {
            if (idle) 0f else 1f
        } else {
            (projection / distance.toFloat()).coerceIn(0f, 1f)
        }
        return opacityAt(bright, darkIntensity, activity)
    }

    fun idleDelayMillis(): Long = idleDelayTenths * 100L

    fun opacityAt(bright: Int, darkIntensity: Float, activity: Float): Int {
        val alpha = ((idleOpacity + (activeOpacity - idleOpacity) * activity) * 255 / 100f).roundToInt()
        return (alpha shl 24) or (color(bright, darkIntensity) and 0x00ffffff)
    }

    fun activeColor(bright: Int, darkIntensity: Float): Int {
        val color = color(bright, darkIntensity)
        if (!opacityEnabled) return color
        return ((activeOpacity * 255 / 100f).roundToInt() shl 24) or (color and 0x00ffffff)
    }

    fun styledWidth(stock: Int): Int =
        if (enabled) maxOf(1, (stock * lengthPercent / 100f).roundToInt()) else stock

    /** 记录系统原始长度，避免自定义比例在重复布局时被逐次叠加。 */
    class Width {
        private var stock = 0
        private var applied = 0

        fun update(width: Int, nativeLayout: Boolean, style: NavigationAppearance): Int {
            if (nativeLayout || width != applied) stock = width
            applied = style.styledWidth(stock)
            return applied
        }
    }

    companion object {
        const val ENABLED = "appearance_enabled"
        const val LENGTH = "handle_length_percent"
        const val THICKNESS = "handle_thickness_percent"
        const val BOTTOM = "handle_bottom_offset_tenths_dp"
        const val DARK_BACKGROUND = "handle_color_on_dark"
        const val LIGHT_BACKGROUND = "handle_color_on_light"
        const val OPACITY_ENABLED = "handle_opacity_enabled"
        const val IDLE_OPACITY = "handle_idle_opacity_percent"
        const val ACTIVE_OPACITY = "handle_active_opacity_percent"
        const val IDLE_DELAY = "handle_idle_delay_tenths_seconds"
        const val OPACITY_ANIMATION = "handle_opacity_animation"

        const val DEFAULT_IDLE_DELAY = 20
        const val MIN_IDLE_DELAY = 5
        const val MAX_IDLE_DELAY = 300
        const val IDLE_DELAY_STEP = 5
        const val DEFAULT_IDLE_OPACITY = 65
        const val DEFAULT_ACTIVE_OPACITY = 100
        const val DEFAULT_PERCENT = 100
        const val MIN_PERCENT = 50
        const val LENGTH_MAX = 180
        const val THICKNESS_MAX = 200
        const val PERCENT_STEP = 5
        const val MIN_BOTTOM = -40
        const val MAX_BOTTOM = 80
        const val BOTTOM_STEP = 5

        private val RGB = Regex("#?[0-9a-fA-F]{6}")

        fun from(values: Map<String, *>): NavigationAppearance {
            val enabled = values[ENABLED] == true
            return NavigationAppearance(
                enabled = enabled,
                lengthPercent = number(values, LENGTH, DEFAULT_PERCENT, MIN_PERCENT, LENGTH_MAX, PERCENT_STEP),
                thicknessPercent = number(
                    values,
                    THICKNESS,
                    DEFAULT_PERCENT,
                    MIN_PERCENT,
                    THICKNESS_MAX,
                    PERCENT_STEP,
                ),
                bottomOffsetTenths = number(values, BOTTOM, 0, MIN_BOTTOM, MAX_BOTTOM, BOTTOM_STEP),
                darkBackgroundTint = tint(storedColor(values, DARK_BACKGROUND)),
                lightBackgroundTint = tint(storedColor(values, LIGHT_BACKGROUND)),
                opacityEnabled = values[OPACITY_ENABLED] == true,
                idleOpacity = number(values, IDLE_OPACITY, DEFAULT_IDLE_OPACITY, 0, 100, 1),
                activeOpacity = number(values, ACTIVE_OPACITY, DEFAULT_ACTIVE_OPACITY, 0, 100, 1),
                idleDelayTenths = number(
                    values,
                    IDLE_DELAY,
                    DEFAULT_IDLE_DELAY,
                    MIN_IDLE_DELAY,
                    MAX_IDLE_DELAY,
                    IDLE_DELAY_STEP,
                ),
                animateOpacity = values[OPACITY_ANIMATION] != false,
            )
        }

        fun normalizeColor(value: String): String? {
            val text = value.trim()
            if (text.isEmpty()) return ""
            if (!RGB.matches(text)) return null
            return (if (text.startsWith("#")) text else "#$text").uppercase(Locale.ROOT)
        }

        fun storedColor(values: Map<String, *>, key: String): String {
            val color = (values[key] as? String)?.let(::normalizeColor)
            return color ?: ""
        }

        fun colorLabel(color: String): String = if (color.isEmpty()) "跟随系统" else color

        private fun tint(color: String): Int =
            if (color.isEmpty()) 0 else 0xff000000.toInt() or color.substring(1).toInt(16)

        private fun number(
            values: Map<String, *>,
            key: String,
            fallback: Int,
            min: Int,
            max: Int,
            step: Int,
        ): Int {
            val value = values[key] as? Int ?: return fallback
            return if (value in min..max && (value - min) % step == 0) value else fallback
        }

        /** 与 AndroidX ColorUtils.blendARGB 等价的纯 JVM 实现，便于单元测试。 */
        internal fun blendArgb(from: Int, to: Int, ratio: Float): Int {
            val fraction = if (ratio.isFinite()) ratio.coerceIn(0f, 1f) else 0f
            val inverse = 1f - fraction
            val a = (((from ushr 24) and 0xff) * inverse + ((to ushr 24) and 0xff) * fraction).roundToInt()
            val r = (((from ushr 16) and 0xff) * inverse + ((to ushr 16) and 0xff) * fraction).roundToInt()
            val g = (((from ushr 8) and 0xff) * inverse + ((to ushr 8) and 0xff) * fraction).roundToInt()
            val b = ((from and 0xff) * inverse + (to and 0xff) * fraction).roundToInt()
            return (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
