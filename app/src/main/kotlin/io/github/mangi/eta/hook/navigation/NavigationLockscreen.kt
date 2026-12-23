package io.github.mangi.eta.hook.navigation

import android.animation.ValueAnimator
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import io.github.mangi.eta.hook.support.HookRegistrar
import io.github.mangi.eta.hook.support.HookSupport
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 锁屏显示小横条：通过系统原有的导航栏可见性 Runnable 请求导航栏 inset。
 *
 * 移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NativeNavigationLockscreen`，移除全景息屏联动，保留锁屏显示规则。
 */
internal class NavigationLockscreen private constructor(
    private val ui: Handler,
    private val locked: () -> Boolean,
    private val enabled: () -> Boolean,
    private val shadeController: Field,
    private val rootView: Method,
    private val nativeShow: Field,
    private val dozing: Field,
    private val screenOffAnimation: Field,
    private val gestural: Field,
    private val bouncerShowing: Method,
) {
    private var manager = WeakReference<Any>(null)
    private var requestedController = WeakReference<WindowInsetsController>(null)
    private val retry = Runnable { refresh(retryRequest = true) }

    fun update(owner: Any) {
        if (manager.get() !== owner) manager = WeakReference(owner)
        refresh(retryRequest = false)
    }

    fun onScreenOn() {
        ui.removeCallbacks(retry)
        if (!enabled() || !locked()) return
        refresh(retryRequest = false)
        // 导航栏 inset 控制器可能晚于锁屏亮屏就绪。
        ui.postDelayed(retry, INSETS_RETRY_MS)
    }

    fun refresh() {
        if (Looper.myLooper() == ui.looper) {
            refresh(retryRequest = false)
        } else {
            ui.post { refresh(retryRequest = false) }
        }
    }

    private fun refresh(retryRequest: Boolean) {
        val previous = requestedController.get()
        if (!enabled()) {
            ui.removeCallbacks(retry)
            requestedController.clear()
            if (previous != null) runCatching { previous.hide(NAV_BAR) }
            return
        }
        if (!locked()) {
            ui.removeCallbacks(retry)
            requestedController.clear()
            return
        }
        val owner = manager.get() ?: return
        try {
            val bouncer = bouncerShowing.invoke(owner) as Boolean
            if (bouncer) {
                ui.removeCallbacks(retry)
                requestedController.clear()
                if (previous != null) runCatching { previous.hide(NAV_BAR) }
                return
            }
            if (!retryRequest && (dozing.getBoolean(owner) || screenOffAnimation.getBoolean(owner))) {
                requestedController.clear()
                return
            }
            val shade = shadeController.get(owner)
            val root = shade?.let { rootView.invoke(it) as? ViewGroup }
            if (root == null || !root.isAttachedToWindow) return
            val display = root.display
            if (display == null || display.displayId != Display.DEFAULT_DISPLAY) return
            val context = root.context
            val power = context.getSystemService(PowerManager::class.java)
            val interactive = power?.isInteractive == true
            val gestures = gestural.getBoolean(owner) ||
                Settings.Secure.getInt(context.contentResolver, "navigation_mode", -1) == GESTURAL_NAVIGATION
            if (display.state != Display.STATE_ON || !interactive || !gestures) return
            val controller = root.windowInsetsController ?: return
            val insets = root.rootWindowInsets
            val visible = insets != null && insets.isVisible(NAV_BAR)
            if (!retryRequest && (controller === previous || visible)) return
            val show = nativeShow.get(owner) as? Runnable ?: return
            if (!visible) requestedController = WeakReference(controller)
            // 系统原有 Runnable 会让导航视图可见并请求主导航栏 inset。
            show.run()
        } catch (error: ReflectiveOperationException) {
            requestedController.clear()
            if (retryRequest) Log.d(TAG, "lockscreen navigation inset request failed", error)
        } catch (error: RuntimeException) {
            requestedController.clear()
            if (retryRequest) Log.d(TAG, "lockscreen navigation inset request failed", error)
        } catch (error: LinkageError) {
            requestedController.clear()
            if (retryRequest) Log.d(TAG, "lockscreen navigation inset request failed", error)
        }
    }

    companion object {
        private const val TAG = "EtaNavLockscreen"
        private val NAV_BAR = WindowInsets.Type.navigationBars()
        private const val INSETS_RETRY_MS = 360L
        private const val GESTURAL_NAVIGATION = 2

        fun install(
            hooks: HookRegistrar,
            classLoader: ClassLoader,
            ui: Handler,
            locked: () -> Boolean,
            enabled: () -> Boolean,
        ): NavigationLockscreen? {
            return try {
                val owner = Class.forName(
                    "com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager",
                    false,
                    classLoader,
                )
                val shade = Class.forName(
                    "com.android.systemui.statusbar.NotificationShadeWindowController",
                    false,
                    classLoader,
                )
                val shadeController = HookSupport.findField(owner, "mNotificationShadeWindowController")
                    ?.takeIf { it.type == shade }
                    ?: return null
                val rootView = HookSupport.findMethod(shade, "getWindowRootView")
                    ?.takeIf { it.returnType == ViewGroup::class.java }
                    ?: return null
                val nativeShow = HookSupport.findField(owner, "mMakeNavigationBarVisibleRunnable")
                    ?.takeIf { Runnable::class.java.isAssignableFrom(it.type) }
                    ?: return null
                val dozing = HookSupport.findField(owner, "mDozing")
                    ?.takeIf { it.type == Boolean::class.javaPrimitiveType!! }
                    ?: return null
                val screenOffAnimation = HookSupport.findField(owner, "mScreenOffAnimationPlaying")
                    ?.takeIf { it.type == Boolean::class.javaPrimitiveType!! }
                    ?: return null
                val gestural = HookSupport.findField(owner, "mGesturalNav")
                    ?.takeIf { it.type == Boolean::class.javaPrimitiveType!! }
                    ?: return null
                val bouncerShowing = HookSupport.findMethod(owner, "isBouncerShowing")
                    ?.takeIf { it.returnType == Boolean::class.javaPrimitiveType!! }
                    ?: return null
                val lockscreen = NavigationLockscreen(
                    ui = ui,
                    locked = locked,
                    enabled = enabled,
                    shadeController = shadeController,
                    rootView = rootView,
                    nativeShow = nativeShow,
                    dozing = dozing,
                    screenOffAnimation = screenOffAnimation,
                    gestural = gestural,
                    bouncerShowing = bouncerShowing,
                )
                val update = HookSupport.findMethod(owner, "updateStates") ?: return null
                hooks.intercept(
                    id = "systemui.nav-lockscreen-update",
                    executable = update,
                    description = "StatusBarKeyguardViewManager.updateStates",
                ) { chain ->
                    val result = chain.proceed()
                    val instance = chain.thisObject
                    if (ui.looper.isCurrentThread) {
                        lockscreen.update(instance)
                    } else {
                        ui.post { lockscreen.update(instance) }
                    }
                    result
                }
                lockscreen
            } catch (error: ReflectiveOperationException) {
                hooks.logger.debug {
                    "锁屏小横条接口不可用: ${error.javaClass.simpleName}"
                }
                null
            } catch (error: RuntimeException) {
                hooks.logger.debug {
                    "锁屏小横条接口不可用: ${error.javaClass.simpleName}"
                }
                null
            } catch (error: LinkageError) {
                hooks.logger.debug {
                    "锁屏小横条接口不可用: ${error.javaClass.simpleName}"
                }
                null
            }
        }
    }
}
