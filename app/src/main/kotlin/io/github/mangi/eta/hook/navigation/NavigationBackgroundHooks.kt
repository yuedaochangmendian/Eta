package io.github.mangi.eta.hook.navigation

import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.hook.support.HookRegistrar
import io.github.mangi.eta.hook.support.HookSupport
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/**
 * 手势导航时隐藏系统绘制的导航栏底色。
 *
 * 移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NativeNavigationBackground`，保留原生底色动画推进，仅裁剪其绘制。
 */
internal class NavigationBackgroundHooks(
    private val hooks: HookRegistrar,
    private val classLoader: ClassLoader,
) {
    private val main = Handler(Looper.getMainLooper())
    private val owners = WeakHashMap<Drawable, Owner>()
    private val drawHooks = HashSet<Method>()
    @Volatile
    private var enabled = false

    @Volatile
    private var failed = false

    private val reloadRunnable = Runnable { reload() }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == Prefs.Keys.NAV_TRANSPARENT_BACKGROUND) {
            main.removeCallbacks(reloadRunnable)
            main.post(reloadRunnable)
        }
    }

    fun install() {
        val transitions = HookSupport.findClassOrNull(
            classLoader,
            "com.android.systemui.navigationbar.views.NavigationBarTransitions",
        ) ?: HookSupport.findClassOrNull(
            classLoader,
            "com.android.systemui.navigationbar.NavigationBarTransitions",
        )
        if (transitions == null) {
            hooks.skipped(
                id = "systemui.nav-background",
                description = "NavigationBarTransitions",
                detail = "未找到导航栏背景过渡接口，透明背景不可用",
            )
            return
        }
        val background = HookSupport.findField(transitions, "mBarBackground")
            ?.takeIf { Drawable::class.java.isAssignableFrom(it.type) }
        val mode = HookSupport.findField(transitions, "mNavBarMode")
            ?.takeIf { it.type == Int::class.javaPrimitiveType!! }
        val navigationView = HookSupport.findField(transitions, "mView")
            ?.takeIf { View::class.java.isAssignableFrom(it.type) }
        if (background == null || mode == null || navigationView == null) {
            hooks.skipped(
                id = "systemui.nav-background",
                description = "NavigationBarTransitions",
                detail = "导航栏背景字段不匹配，透明背景不可用",
            )
            return
        }
        val viewClass = navigationView.type
        val setMode = HookSupport.findMethod(
            viewClass,
            "setNavBarMode",
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        ) ?: HookSupport.findMethod(viewClass, "setNavBarMode", Int::class.javaPrimitiveType!!)
        if (setMode != null) {
            hooks.intercept(
                id = "systemui.nav-background-mode",
                executable = setMode,
                description = "NavigationBarView.setNavBarMode",
            ) { chain ->
                val result = chain.proceed()
                val drawable = (chain.thisObject as? View)?.background
                val owner = drawable?.let { owners[it] }
                owner?.let { invalidate(it) }
                result
            }
        }
        for ((index, constructor) in transitions.declaredConstructors.withIndex()) {
            hooks.intercept(
                id = "systemui.nav-background-init-$index",
                executable = constructor,
                description = "NavigationBarTransitions.<init>",
            ) { chain ->
                val result = chain.proceed()
                bind(chain.thisObject, background, mode, navigationView)
                result
            }
        }
        Prefs.registerRemoteListener(listener)
        reload()
    }

    private fun bind(transitions: Any, background: Field, mode: Field, navigationView: Field) {
        try {
            val drawable = background.get(transitions) as? Drawable ?: return
            val view = navigationView.get(transitions) as? View ?: return
            val draw = drawable.javaClass.getMethod("draw", Canvas::class.java)
            if (draw.returnType != Void.TYPE || Modifier.isAbstract(draw.modifiers) ||
                draw.declaringClass == Drawable::class.java
            ) {
                return
            }
            if (drawHooks.add(draw)) {
                hooks.intercept(
                    id = "systemui.nav-background-draw-${drawHooks.size}",
                    executable = draw,
                    description = "NavigationBarBackground.draw",
                ) { chain ->
                    if (Looper.myLooper() != main.looper || failed) return@intercept chain.proceed()
                    val owner = owners[chain.thisObject as? Drawable] ?: return@intercept chain.proceed()
                    if (!owner.gestural() || !enabled) return@intercept chain.proceed()
                    val canvas = chain.getArg(0) as Canvas
                    val save = canvas.save()
                    return@intercept try {
                        // 保留原生绘制动画状态，仅裁剪最终像素。
                        canvas.clipRect(0, 0, 0, 0)
                        chain.proceed()
                    } finally {
                        canvas.restoreToCount(save)
                    }
                }
            }
            val owner = Owner(transitions, drawable, view, mode)
            owners[drawable] = owner
        } catch (error: ReflectiveOperationException) {
            reportUnavailable(error)
        } catch (error: RuntimeException) {
            reportUnavailable(error)
        } catch (error: LinkageError) {
            reportUnavailable(error)
        }
    }

    private fun reload() {
        if (failed) return
        val next = Prefs.isEnabled(Prefs.Keys.NAV_TRANSPARENT_BACKGROUND)
        if (enabled == next) return
        enabled = next
        for (drawable in owners.keys.toList()) drawable?.invalidateSelf()
    }

    private fun invalidate(owner: Owner) {
        owner.drawable.get()?.invalidateSelf()
    }

    private fun reportUnavailable(error: Throwable) {
        if (failed) return
        failed = true
        hooks.logger.warnThrottled("nav_background_unavailable") {
            "透明导航栏背景不可用: ${error.javaClass.simpleName}"
        }
    }

    private inner class Owner(
        transitions: Any,
        drawable: Drawable,
        view: View,
        private val mode: Field,
    ) {
        private val transitionsRef = WeakReference(transitions)
        val drawable = WeakReference(drawable)

        init {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = drawable.invalidateSelf()
                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }

        fun gestural(): Boolean {
            val value = transitionsRef.get() ?: return false
            return try {
                mode.getInt(value) == GESTURAL_MODE
            } catch (_: IllegalAccessException) {
                false
            }
        }
    }

    private companion object {
        const val GESTURAL_MODE = 2
    }
}
