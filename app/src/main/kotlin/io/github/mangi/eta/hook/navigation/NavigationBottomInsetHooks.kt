package io.github.mangi.eta.hook.navigation

import android.content.SharedPreferences
import android.graphics.Insets
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.hook.support.HookRegistrar
import io.github.mangi.eta.hook.support.HookSupport
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.math.roundToInt

/**
 * 手势导航时自定义导航栏底部留白（全局默认）。
 *
 * 移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NativeNavigationInsets` 全局留白部分，未包含按应用/Activity/控件匹配与无障碍取样。
 */
internal class NavigationBottomInsetHooks(
    private val hooks: HookRegistrar,
    private val classLoader: ClassLoader,
) {
    private val main = Handler(Looper.getMainLooper())
    private var navBar = WeakReference<Any>(null)
    private var providers: InsetsProviders? = null
    private var reposition: Method? = null
    private var displayId: Field? = null
    private var frame: Field? = null
    private var mode: Field? = null
    private var imeShowing: Field? = null
    private var layoutsForRotation: Field? = null
    @Volatile
    private var enabled = false

    private var adjusted = false
    private var imeVisible = false

    @Volatile
    private var size = NavigationBottomInset.SYSTEM

    @Volatile
    private var failed = false

    private val refreshLayout = Runnable { refreshLayoutNow() }
    private val reloadRunnable = Runnable { reload() }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || NavigationBottomInset.isGlobalPreference(key)) {
            main.removeCallbacks(reloadRunnable)
            main.post(reloadRunnable)
        }
    }

    fun install() {
        val bar = HookSupport.findClassOrNull(
            classLoader,
            "com.android.systemui.navigationbar.views.NavigationBar",
        ) ?: HookSupport.findClassOrNull(
            classLoader,
            "com.android.systemui.navigationbar.NavigationBar",
        )
        if (bar == null) {
            hooks.skipped(
                id = "systemui.nav-bottom-inset",
                description = "NavigationBar 底部留白",
                detail = "未找到导航栏窗口接口，底部留白不可用",
            )
            return
        }
        val layout = HookSupport.findMethod(
            bar,
            "getBarLayoutParams",
            WindowManager.LayoutParams::class.java,
            Int::class.javaPrimitiveType!!,
        )
        val repositionMethod = HookSupport.findMethod(
            bar,
            "repositionNavigationBar",
            Void.TYPE,
            Int::class.javaPrimitiveType!!,
        )
        val displayIdField = HookSupport.findField(bar, "mDisplayId")
            ?.takeIf { it.type == Int::class.javaPrimitiveType!! }
        val frameField = HookSupport.findField(bar, "mFrame")
            ?.takeIf { View::class.java.isAssignableFrom(it.type) }
        val modeField = HookSupport.findField(bar, "mNavBarMode")
            ?.takeIf { it.type == Int::class.javaPrimitiveType!! }
        val imeField = HookSupport.findField(bar, "mImeVisible")
            ?.takeIf { it.type == Boolean::class.javaPrimitiveType!! }
        val rotationField = HookSupport.findField(WindowManager.LayoutParams::class.java, "paramsForRotation")
            ?.takeIf { it.type.isArray && it.type.componentType == WindowManager.LayoutParams::class.java }
        val resolvedProviders = try {
            InsetsProviders()
        } catch (error: ReflectiveOperationException) {
            null
        } catch (error: RuntimeException) {
            null
        } catch (error: LinkageError) {
            null
        }
        if (layout == null || repositionMethod == null || displayIdField == null || frameField == null ||
            modeField == null || imeField == null || rotationField == null || resolvedProviders == null
        ) {
            hooks.skipped(
                id = "systemui.nav-bottom-inset",
                description = "NavigationBar 底部留白",
                detail = "导航栏窗口或 InsetsFrameProvider 接口不匹配，保留原生留白",
            )
            return
        }
        reposition = repositionMethod
        displayId = displayIdField
        frame = frameField
        mode = modeField
        imeShowing = imeField
        layoutsForRotation = rotationField
        providers = resolvedProviders

        hooks.intercept(
            id = "systemui.nav-bottom-inset-layout",
            executable = layout,
            description = "NavigationBar.getBarLayoutParams",
        ) { chain ->
            val result = chain.proceed()
            if (!failed && Looper.myLooper() == main.looper && result is WindowManager.LayoutParams) {
                try {
                    updateLayout(chain.thisObject, result)
                } catch (error: ReflectiveOperationException) {
                    fail(error)
                } catch (error: RuntimeException) {
                    fail(error)
                } catch (error: LinkageError) {
                    fail(error)
                }
            }
            result
        }
        val imeStatus = HookSupport.findMethod(
            bar,
            "setImeWindowStatus",
            Void.TYPE,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        )
        if (imeStatus != null) {
            hooks.intercept(
                id = "systemui.nav-bottom-inset-ime",
                executable = imeStatus,
                description = "NavigationBar.setImeWindowStatus",
            ) { chain ->
                val result = chain.proceed()
                val owner = chain.thisObject
                if (enabled && !failed && owner === navBar.get() && Looper.myLooper() == main.looper) {
                    try {
                        val visible = imeShowing?.getBoolean(owner) == true
                        if (imeVisible != visible) {
                            imeVisible = visible
                            if (mode?.getInt(owner) == GESTURAL_MODE) requestRelayout()
                        }
                    } catch (error: ReflectiveOperationException) {
                        fail(error)
                    } catch (error: RuntimeException) {
                        fail(error)
                    } catch (error: LinkageError) {
                        fail(error)
                    }
                }
                result
            }
        }
        Prefs.registerRemoteListener(listener)
        reload()
    }

    private fun updateLayout(owner: Any, params: WindowManager.LayoutParams) {
        if (displayId?.getInt(owner) != Display.DEFAULT_DISPLAY) return
        if (navBar.get() !== owner) navBar = WeakReference(owner)
        val currentIme = imeShowing?.getBoolean(owner) ?: false
        imeVisible = currentIme
        var changed = false
        val anchor = frame?.get(owner)
        if (enabled && !currentIme && mode?.getInt(owner) == GESTURAL_MODE && anchor is View) {
            changed = applyGlobalInset(params, anchor)
        }
        if (adjusted != changed) adjusted = changed
    }

    private fun applyGlobalInset(params: WindowManager.LayoutParams, view: View): Boolean {
        val resolved = providers ?: return false
        val density = view.resources.displayMetrics.density
        val current = resolved.replacement(params, size, density)
        val rotated = layoutsForRotation?.get(params) as? Array<*>
        if (rotated != null) {
            val replacements = arrayOfNulls<Array<Any?>>(rotated.size)
            for (index in rotated.indices) {
                val item = rotated[index] as? WindowManager.LayoutParams ?: continue
                replacements[index] = resolved.replacement(item, size, density)
            }
            for (index in rotated.indices) {
                val item = rotated[index] as? WindowManager.LayoutParams ?: continue
                val replacement = replacements[index] ?: continue
                resolved.field.set(item, replacement)
            }
        }
        if (current != null) {
            resolved.field.set(params, current)
            return true
        }
        return false
    }

    private fun reload() {
        if (failed) return
        val values = Prefs.snapshot()
        val nextEnabled = Prefs.isEnabledValue(values, NavigationBottomInset.ENABLED)
        val nextSize = if (nextEnabled) NavigationBottomInset.globalDp(values) else NavigationBottomInset.SYSTEM
        if (enabled == nextEnabled && size == nextSize) return
        enabled = nextEnabled
        size = nextSize
        requestRelayout()
    }

    private fun requestRelayout() {
        main.removeCallbacks(refreshLayout)
        main.post(refreshLayout)
    }

    private fun refreshLayoutNow() {
        if (failed) return
        try {
            val owner = navBar.get() ?: return
            val view = frame?.get(owner) as? View ?: return
            if (!view.isAttachedToWindow) return
            val display = view.display ?: return
            reposition?.invoke(owner, display.rotation)
        } catch (error: ReflectiveOperationException) {
            fail(error)
        } catch (error: RuntimeException) {
            fail(error)
        } catch (error: LinkageError) {
            fail(error)
        }
    }

    private fun fail(error: Throwable) {
        if (failed) return
        failed = true
        adjusted = false
        hooks.logger.warnThrottled("nav_bottom_inset_failure") {
            "自定义导航栏底部留白失败，已回退原生行为: ${error.javaClass.simpleName}"
        }
        main.post {
            try {
                val owner = navBar.get() ?: return@post
                val view = frame?.get(owner) as? View ?: return@post
                if (view.isAttachedToWindow) view.display?.let { reposition?.invoke(owner, it.rotation) }
            } catch (_: ReflectiveOperationException) {
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }
    }

    private class InsetsProviders {
        val field: Field = HookSupport.findField(WindowManager.LayoutParams::class.java, "providedInsets")
            ?: throw NoSuchFieldException("providedInsets")
        private val provider = field.type.componentType
        private val type: Method = provider.getMethod("getType")
        private val size: Method = provider.getMethod("getInsetsSize")
        private val setSize: Method = provider.getMethod("setInsetsSize", Insets::class.java)
        private val creator: Parcelable.Creator<*> =
            provider.getField("CREATOR").get(null) as Parcelable.Creator<*>

        init {
            if (type.returnType != Int::class.javaPrimitiveType ||
                size.returnType != Insets::class.java ||
                setSize.returnType != provider
            ) {
                throw NoSuchMethodException("InsetsFrameProvider")
            }
        }

        fun replacement(
            layout: WindowManager.LayoutParams,
            dp: Int,
            density: Float,
        ): Array<Any?>? {
            val nativeProviders = field.get(layout) as? Array<*> ?: return null
            for (index in nativeProviders.indices) {
                val source = nativeProviders[index] ?: continue
                if (type.invoke(source) as Int != WindowInsets.Type.navigationBars()) continue
                val stock = size.invoke(source) as Insets
                val smaller = smallerInset(layout, stock, dp, density) ?: return null
                val copy = copy(source as Parcelable)
                setSize.invoke(copy, smaller)
                @Suppress("UNCHECKED_CAST")
                val updated = nativeProviders.copyOf() as Array<Any?>
                updated[index] = copy
                return updated
            }
            return null
        }

        private fun copy(source: Parcelable): Any {
            val parcel = Parcel.obtain()
            return try {
                source.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                creator.createFromParcel(parcel)
                    ?: throw IllegalStateException("InsetsFrameProvider copy")
            } finally {
                parcel.recycle()
            }
        }

        private fun smallerInset(
            layout: WindowManager.LayoutParams,
            stock: Insets,
            dp: Int,
            density: Float,
        ): Insets? {
            if (dp < 0 || stock.bottom <= 0 || (stock.left or stock.top or stock.right) != 0) return null
            if ((layout.gravity and Gravity.VERTICAL_GRAVITY_MASK) != Gravity.BOTTOM) return null
            if (layout.width != WindowManager.LayoutParams.MATCH_PARENT || layout.height <= 0) return null
            val pixels = (dp.coerceIn(0, NavigationBottomInset.MAX_DP) * density).roundToInt()
            return if (pixels < stock.bottom) Insets.of(0, 0, 0, pixels) else null
        }
    }

    private companion object {
        const val GESTURAL_MODE = 2
    }
}
