package io.github.mangi.eta.hook.navigation

import android.animation.ValueAnimator
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.hook.support.HookRegistrar
import io.github.mangi.eta.hook.support.HookSupport
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * 自定义 ColorOS 手势导航小横条的尺寸、位置、颜色与不透明度。
 *
 * 移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NativeNavigationAppearance`，移除了其转场/概览联动部分，仅保留常驻小横条外观控制。
 */
internal class NavigationHandleHooks(
    private val hooks: HookRegistrar,
    private val classLoader: ClassLoader,
) {
    private val main = Handler(Looper.getMainLooper())
    private val handles = WeakHashMap<View, HandleState>()
    private val paint = Paint()

    private var style = NavigationAppearance.from(emptyMap<String, Any>())
    private var feedback: FeedbackPaint? = null
    private var heightField: Field? = null
    private var bottomField: Field? = null
    private var radiusField: Field? = null
    private var paintField: Field? = null
    private var pressField: Field? = null
    private var growthField: Field? = null
    private var opacityEvents = false

    @Volatile
    private var failed = false

    private val reloadRunnable = Runnable { reload() }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in APPEARANCE_KEYS) {
            main.removeCallbacks(reloadRunnable)
            main.post(reloadRunnable)
        }
    }

    fun install() {
        val handleClass = HookSupport.findClassOrNull(classLoader, HANDLE_CLASS)
        if (handleClass == null || !View::class.java.isAssignableFrom(handleClass)) {
            hooks.missing(
                id = "systemui.nav-appearance-handle",
                description = "OplusNavigationHandle",
                detail = "未找到 ColorOS 手势小横条视图",
            )
            return
        }
        val layout = declaredMethod(
            handleClass,
            "onLayout",
            Boolean::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        val vertical = declaredMethod(
            handleClass,
            "setVertical",
            Boolean::class.javaPrimitiveType!!,
        )
        val setIntensity = declaredMethod(
            handleClass,
            "setDarkIntensity",
            Float::class.javaPrimitiveType!!,
        )
        val draw = declaredMethod(handleClass, "onDraw", Canvas::class.java)
        val height = field(handleClass, "mHeight", Int::class.javaPrimitiveType!!)
        val bottom = field(handleClass, "mHandleBottom", Int::class.javaPrimitiveType!!)
        val radius = field(handleClass, "mRadius", Int::class.javaPrimitiveType!!)
        val nativePaint = field(handleClass, "mPaint", Paint::class.java)
        if (layout == null || vertical == null || setIntensity == null || draw == null ||
            height == null || bottom == null || radius == null || nativePaint == null
        ) {
            hooks.missing(
                id = "systemui.nav-appearance-contract",
                description = "OplusNavigationHandle 外观接口",
                detail = "当前固件缺少小横条布局或绘制字段，保留原生外观",
            )
            return
        }
        heightField = height
        bottomField = bottom
        radiusField = radius
        paintField = nativePaint
        pressField = field(handleClass, "longPressAnimProgress", Float::class.javaPrimitiveType!!)
        growthField = field(handleClass, "mAdditionalHeightForAnimation", Float::class.javaPrimitiveType!!)
        feedback = FeedbackPaint.resolve(handleClass)

        installOpacityEvents(handleClass)

        hooks.intercept(
            id = "systemui.nav-appearance-layout",
            executable = layout,
            description = "OplusNavigationHandle.onLayout",
        ) { chain ->
            val result = chain.proceed()
            if (Looper.myLooper() == main.looper) {
                (chain.thisObject as? View)?.let { applyWidth(it, nativeLayout = false) }
            }
            result
        }
        hooks.intercept(
            id = "systemui.nav-appearance-vertical",
            executable = vertical,
            description = "OplusNavigationHandle.setVertical",
        ) { chain ->
            val result = chain.proceed()
            if (Looper.myLooper() == main.looper) {
                (chain.thisObject as? View)?.let { applyWidth(it, nativeLayout = true) }
            }
            result
        }
        hooks.intercept(
            id = "systemui.nav-appearance-intensity",
            executable = setIntensity,
            description = "OplusNavigationHandle.setDarkIntensity",
        ) { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View
            if (view != null && Looper.myLooper() == main.looper) {
                val state = handles.getOrPut(view) { HandleState(view) }
                val intensity = chain.getArg(0) as Float
                if (state.darkIntensity != intensity) {
                    state.darkIntensity = intensity
                    if (!failed && style.enabled && style.hasTint()) view.invalidate()
                }
            }
            result
        }
        hooks.intercept(
            id = "systemui.nav-appearance-draw",
            executable = draw,
            description = "OplusNavigationHandle.onDraw",
        ) { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.getArg(0) as? Canvas
            if (view != null && canvas != null && !failed && Looper.myLooper() == main.looper &&
                drawCustom(view, canvas)
            ) {
                null
            } else {
                chain.proceed()
            }
        }

        Prefs.registerRemoteListener(listener)
        reload()
    }

    private fun installOpacityEvents(handleClass: Class<*>) {
        declaredMethod(handleClass, "postBrightColorTask")?.let { brighten ->
            hooks.intercept(
                id = "systemui.nav-appearance-brighten",
                executable = brighten,
                description = "OplusNavigationHandle.postBrightColorTask",
            ) { chain ->
                val result = chain.proceed()
                (chain.thisObject as? View)?.let { onInteraction(it, -1) }
                result
            }
            opacityEvents = true
        }
        declaredMethod(handleClass, "handleValidTouchEvent", MotionEvent::class.java)?.let { touch ->
            hooks.intercept(
                id = "systemui.nav-appearance-touch",
                executable = touch,
                description = "OplusNavigationHandle.handleValidTouchEvent",
            ) { chain ->
                val action = (chain.getArg(0) as MotionEvent).actionMasked
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP ||
                    action == MotionEvent.ACTION_CANCEL
                ) {
                    (chain.thisObject as? View)?.let { onInteraction(it, action) }
                }
                chain.proceed()
            }
            opacityEvents = true
        }
        declaredMethod(handleClass, "onDetachedFromWindow")?.let { detach ->
            hooks.intercept(
                id = "systemui.nav-appearance-detach",
                executable = detach,
                description = "OplusNavigationHandle.onDetachedFromWindow",
            ) { chain ->
                (chain.thisObject as? View)?.let { handles[it]?.resetOpacity() }
                chain.proceed()
            }
        }
    }

    private fun drawCustom(view: View, canvas: Canvas): Boolean {
        val current = style
        if (!current.changesDrawing() || view.width <= 0 || view.height <= 0) return false
        return try {
            val base = heightField?.getInt(view) ?: return false
            if (base <= 0) return false
            val press = pressField?.getFloat(view) ?: 0f
            val growth = growthField?.getFloat(view) ?: 0f
            val pressed = base + growth * press
            if (!pressed.isFinite() || pressed <= 0f) return false
            val stockPaint = paintField?.get(view) as? Paint ?: return false
            val state = handles.getOrPut(view) { HandleState(view) }
            if (current.opacityEnabled && opacityEvents && !state.initialized && view.isAttachedToWindow) {
                state.interact()
            }
            val activity = if (current.opacityEnabled && opacityEvents) state.activity else Float.NaN
            val shape = current.shape(
                width = view.width,
                height = view.height,
                nativeHeight = base,
                pressedHeight = pressed,
                nativeBottom = bottomField?.getInt(view) ?: return false,
                nativeRadius = radiusField?.getInt(view) ?: return false,
                density = view.resources.displayMetrics.density,
            )
            val nativeIntensity = feedback?.nativeIntensity(view) ?: Float.NaN
            val intensity = if (nativeIntensity.isFinite()) nativeIntensity else state.darkIntensity
            val color = when {
                current.opacityEnabled && feedback != null ->
                    feedback!!.color(view, current, stockPaint.color, false, activity, nativeIntensity)
                current.opacityEnabled ->
                    current.opacityAt(
                        stockPaint.color,
                        intensity,
                        if (activity.isFinite()) activity else 0f,
                    )
                current.enabled && current.hasTint() -> current.color(stockPaint.color, intensity)
                else -> stockPaint.color
            }
            paint.set(stockPaint)
            paint.color = color
            canvas.drawRoundRect(
                0f,
                shape.top,
                view.width.toFloat(),
                shape.bottom,
                shape.radius,
                shape.radius,
                paint,
            )
            true
        } catch (error: Exception) {
            deferFailure(error)
            false
        } catch (error: LinkageError) {
            deferFailure(error)
            false
        }
    }

    private fun applyWidth(view: View, nativeLayout: Boolean) {
        try {
            val params = view.layoutParams ?: return
            if (params.width <= 0) return
            val state = handles.getOrPut(view) { HandleState(view) }
            val next = state.width.update(params.width, nativeLayout, style)
            if (params.width != next) {
                params.width = next
                view.layoutParams = params
            }
        } catch (error: Exception) {
            deferFailure(error)
        } catch (error: LinkageError) {
            deferFailure(error)
        }
    }

    private fun onInteraction(view: View, action: Int) {
        if (Looper.myLooper() != main.looper) {
            main.post { onInteraction(view, action) }
            return
        }
        if (failed || !style.opacityEnabled || !view.isAttachedToWindow) return
        val state = handles.getOrPut(view) { HandleState(view) }
        if (action >= 0) state.touching = action == MotionEvent.ACTION_DOWN
        state.interact()
    }

    private fun reload() {
        if (failed) return
        val next = runCatching { NavigationAppearance.from(Prefs.snapshot()) }
            .getOrDefault(NavigationAppearance.from(emptyMap<String, Any>()))
        if (style == next) return
        if (style.opacityEnabled != next.opacityEnabled ||
            style.idleDelayTenths != next.idleDelayTenths ||
            style.animateOpacity != next.animateOpacity
        ) {
            handles.values.forEach { it.resetOpacity() }
        }
        style = next
        repaint()
    }

    private fun repaint() {
        for (view in handles.keys.toList()) {
            if (view != null) {
                applyWidth(view, nativeLayout = false)
                view.invalidate()
            }
        }
    }

    private fun deferFailure(error: Throwable) {
        if (failed) return
        failed = true
        style = NavigationAppearance.from(emptyMap<String, Any>())
        main.post {
            handles.values.forEach { it.resetOpacity() }
            repaint()
        }
        hooks.logger.warnThrottled("nav_appearance_runtime_failure") {
            "导航小横条外观绘制失败，已回退原生外观: ${error.javaClass.simpleName}"
        }
    }

    private inner class HandleState(view: View) {
        val width = NavigationAppearance.Width()
        private val viewRef = WeakReference(view)
        private val idle = Runnable { fadeTo(0f) }
        var darkIntensity = Float.NaN
        var activity = 1f
        private var fadeTarget = 0f
        private var fade: ValueAnimator? = null
        var initialized = false
        var touching = false

        fun interact() {
            initialized = true
            main.removeCallbacks(idle)
            fadeTo(1f)
            if (!touching) main.postDelayed(idle, style.idleDelayMillis())
        }

        fun resetOpacity() {
            main.removeCallbacks(idle)
            fade?.cancel()
            fade = null
            activity = 1f
            touching = false
            initialized = false
        }

        fun fadeTo(target: Float) {
            val handle = viewRef.get()
            if (handle == null || !handle.isAttachedToWindow) {
                resetOpacity()
                return
            }
            if (fade != null) {
                if (target == fadeTarget) return
                fade?.cancel()
                fade = null
            }
            if (activity == target) return
            if (!style.animateOpacity || !ValueAnimator.areAnimatorsEnabled() ||
                style.idleOpacity == style.activeOpacity
            ) {
                activity = target
                handle.invalidate()
                return
            }
            val animator = ValueAnimator.ofFloat(activity, target)
            fadeTarget = target
            animator.duration = if (target > activity) BRIGHTEN_MS else DIM_MS
            animator.addUpdateListener { frame ->
                activity = frame.animatedValue as Float
                viewRef.get()?.invalidate()
                if (frame.animatedFraction >= 1f) fade = null
            }
            fade = animator
            animator.start()
        }
    }

    private class FeedbackPaint(
        private val intensity: Field,
        private val idle: Field,
        private val brightLight: Field,
        private val brightDark: Field,
        private val fadedLight: Field,
        private val fadedDark: Field,
    ) {
        fun nativeIntensity(handle: View): Float {
            val value = intensity.getFloat(handle)
            return if (value.isFinite()) value.coerceIn(0f, 1f) else Float.NaN
        }

        fun color(
            handle: View,
            style: NavigationAppearance,
            stock: Int,
            active: Boolean,
            activity: Float,
            dark: Float,
        ): Int {
            val tone = if (dark.isFinite()) dark.coerceIn(0f, 1f) else 0f
            val bright = NavigationAppearance.blendArgb(
                brightLight.getInt(handle),
                brightDark.getInt(handle),
                tone,
            )
            if (active) return style.activeColor(bright, tone)
            if (activity.isFinite()) return style.opacityAt(bright, tone, activity)
            val faded = NavigationAppearance.blendArgb(
                fadedLight.getInt(handle),
                fadedDark.getInt(handle),
                tone,
            )
            return style.opacityColor(stock, bright, faded, idle.getBoolean(handle), tone)
        }

        companion object {
            fun resolve(type: Class<*>): FeedbackPaint? {
                val intensity = field(type, "mLastIntensity", Float::class.javaPrimitiveType!!) ?: return null
                val idle = field(type, "mLastFadedColorState", Boolean::class.javaPrimitiveType!!) ?: return null
                val brightLight = field(type, "mBrightLightColor", Int::class.javaPrimitiveType!!) ?: return null
                val brightDark = field(type, "mBrightDarkColor", Int::class.javaPrimitiveType!!) ?: return null
                val fadedLight = field(type, "mFadedLightColor", Int::class.javaPrimitiveType!!) ?: return null
                val fadedDark = field(type, "mFadedDarkColor", Int::class.javaPrimitiveType!!) ?: return null
                return FeedbackPaint(intensity, idle, brightLight, brightDark, fadedLight, fadedDark)
            }
        }
    }

    private companion object {
        const val HANDLE_CLASS = "com.oplus.systemui.navigationbar.gesture.sidegesture.OplusNavigationHandle"
        const val BRIGHTEN_MS = 140L
        const val DIM_MS = 240L
        val APPEARANCE_KEYS = setOf(
            NavigationAppearance.ENABLED,
            NavigationAppearance.LENGTH,
            NavigationAppearance.THICKNESS,
            NavigationAppearance.BOTTOM,
            NavigationAppearance.DARK_BACKGROUND,
            NavigationAppearance.LIGHT_BACKGROUND,
            NavigationAppearance.OPACITY_ENABLED,
            NavigationAppearance.IDLE_OPACITY,
            NavigationAppearance.ACTIVE_OPACITY,
            NavigationAppearance.IDLE_DELAY,
            NavigationAppearance.OPACITY_ANIMATION,
        )

        fun field(owner: Class<*>, name: String, type: Class<*>?): Field? =
            declaredField(owner, name, type)
    }
}
