package io.github.mangi.eta.hook.navigation

import android.animation.ValueAnimator
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.WindowManager
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.hook.support.HookRegistrar
import io.github.mangi.eta.hook.support.HookSupport
import java.lang.ref.WeakReference

/**
 * 导航小横条显示场景控制：桌面、下拉面板、最近任务隐藏与锁屏显示。
 *
 * 移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NativeNavigationOverview` 可见性部分；不包含其应用转场/最近任务动画接管逻辑。
 */
internal class NavigationVisibilityHooks(
    private val hooks: HookRegistrar,
    private val classLoader: ClassLoader,
) {
    private val main = Handler(Looper.getMainLooper())
    private var handle = WeakReference<View>(null)
    private var locked = false
    private var atHome = false
    private var overviewRequested = false
    private var notificationFlag = false
    private var controlsFlag = false
    private var imeVisible = false
    private var hideHome = false
    private var hidePanel = false
    private var hideRecents = false
    private var showLockscreen = false
    private var appliedAlpha = Float.NaN
    private var hiddenApplied = false
    private var alphaAnimator: ValueAnimator? = null
    private var animatingTo = Float.NaN
    private var homeTask: NavigationHomeTask? = null
    private var lockscreen: NavigationLockscreen? = null

    private val reloadRunnable = Runnable { reload() }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in VISIBILITY_KEYS) {
            main.removeCallbacks(reloadRunnable)
            main.post(reloadRunnable)
        }
    }

    fun install() {
        val handleClass = HookSupport.findClassOrNull(classLoader, HANDLE_CLASS)
        if (handleClass == null || !View::class.java.isAssignableFrom(handleClass)) {
            hooks.missing(
                id = "systemui.nav-visibility-handle",
                description = "OplusNavigationHandle",
                detail = "未找到 ColorOS 手势小横条视图",
            )
            return
        }
        val keyguardField = declaredField(handleClass, "isKeyguardShowing", Boolean::class.javaPrimitiveType!!)
        val layout = declaredMethod(
            handleClass,
            "onLayout",
            Boolean::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        if (layout != null) {
            hooks.intercept(
                id = "systemui.nav-visibility-layout",
                executable = layout,
                description = "OplusNavigationHandle.onLayout",
            ) { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                if (view != null && Looper.myLooper() == main.looper) {
                    if (isPrimaryHandle(view)) {
                        if (keyguardField != null) {
                            runCatching { locked = keyguardField.getBoolean(view) }
                        }
                        trackHandle(view)
                    }
                }
                result
            }
        }
        val setKeyguard = declaredMethod(
            handleClass,
            "setKeyguardState",
            Boolean::class.javaPrimitiveType!!,
        )
        if (setKeyguard != null) {
            hooks.intercept(
                id = "systemui.nav-visibility-keyguard",
                executable = setKeyguard,
                description = "OplusNavigationHandle.setKeyguardState",
            ) { chain ->
                val result = chain.proceed()
                val showing = chain.getArg(0) as Boolean
                runOnMain {
                    locked = showing
                    lockscreen?.refresh()
                    updateAlpha()
                }
                result
            }
        }
        installOverviewHook()
        installPanelHooks()
        installKeyguardObserver()
        installLockscreenHooks()
        installHomeTask()

        Prefs.registerRemoteListener(listener)
        reload()
    }

    private fun installOverviewHook() {
        val command = HookSupport.findClassOrNull(classLoader, "com.android.systemui.statusbar.CommandQueue")
            ?: return
        val setDisabled = HookSupport.findMethod(
            command,
            "setDisabled",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        if (setDisabled == null) {
            hooks.skipped(
                id = "systemui.nav-visibility-overview",
                description = "CommandQueue.setDisabled",
                detail = "未找到 CommandQueue.setDisabled(int,int,int)，最近任务隐藏不可用",
            )
            return
        }
        hooks.intercept(
            id = "systemui.nav-visibility-overview",
            executable = setDisabled,
            description = "CommandQueue.setDisabled",
        ) { chain ->
            if (chain.getArg(0) as Int == Display.DEFAULT_DISPLAY) {
                val requested = chain.getArg(1) as Int == OVERVIEW_FLAGS && chain.getArg(2) as Int == 0
                runOnMain {
                    if (overviewRequested != requested) {
                        overviewRequested = requested
                        updateAlpha()
                    }
                }
            }
            chain.proceed()
        }
    }

    private fun installPanelHooks() {
        val stateClass = HookSupport.findClassOrNull(
            classLoader,
            "com.android.systemui.model.SysUiStateImpl",
        )
        val commit = stateClass?.let { HookSupport.findMethod(it, "commitUpdate") }
        val getDisplayId = stateClass?.let { HookSupport.findMethod(it, "getDisplayId") }
        val getFlags = stateClass?.let { HookSupport.findMethod(it, "getFlags") }
        if (stateClass != null && commit != null && getDisplayId != null && getFlags != null) {
            hooks.intercept(
                id = "systemui.nav-visibility-panel-state",
                executable = commit,
                description = "SysUiStateImpl.commitUpdate",
            ) { chain ->
                val result = chain.proceed()
                val owner = chain.thisObject
                try {
                    if (getDisplayId.invoke(owner) as Int == Display.DEFAULT_DISPLAY) {
                        val flags = getFlags.invoke(owner) as Long
                        runOnMain {
                            notificationFlag = (flags and NOTIFICATIONS) != 0L
                            controlsFlag = (flags and CONTROLS) != 0L
                            imeVisible = (flags and IME) != 0L
                            updateAlpha()
                        }
                    }
                } catch (_: ReflectiveOperationException) {
                } catch (_: RuntimeException) {
                }
                result
            }
        } else {
            hooks.skipped(
                id = "systemui.nav-visibility-panel-state",
                description = "SysUiStateImpl.commitUpdate",
                detail = "未找到 SysUiStateImpl 面板状态接口",
            )
        }
        val window = HookSupport.findClassOrNull(
            classLoader,
            "com.android.systemui.shade.NotificationShadeWindowControllerImpl",
        ) ?: return
        val panelVisible = HookSupport.findMethod(window, "setPanelVisible", Boolean::class.javaPrimitiveType!!)
        val qsVisible = HookSupport.findMethod(window, "setQSPanelVisible", Boolean::class.javaPrimitiveType!!)
        panelVisible?.let { method ->
            hooks.intercept(
                id = "systemui.nav-visibility-panel-close",
                executable = method,
                description = "NotificationShadeWindowControllerImpl.setPanelVisible",
            ) { chain ->
                val result = chain.proceed()
                if (chain.getArg(0) == false) {
                    runOnMain {
                        notificationFlag = false
                        updateAlpha()
                    }
                }
                result
            }
        }
        qsVisible?.let { method ->
            hooks.intercept(
                id = "systemui.nav-visibility-qs-close",
                executable = method,
                description = "NotificationShadeWindowControllerImpl.setQSPanelVisible",
            ) { chain ->
                val result = chain.proceed()
                if (chain.getArg(0) == false) {
                    runOnMain {
                        controlsFlag = false
                        updateAlpha()
                    }
                }
                result
            }
        }
    }

    private fun installKeyguardObserver() {
        val type = HookSupport.findClassOrNull(
            classLoader,
            "com.android.systemui.statusbar.policy.KeyguardStateControllerImpl",
        ) ?: return
        val notify = HookSupport.findMethod(
            type,
            "notifyKeyguardState",
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        ) ?: return
        hooks.intercept(
            id = "systemui.nav-visibility-keyguard-state",
            executable = notify,
            description = "KeyguardStateControllerImpl.notifyKeyguardState",
        ) { chain ->
            val showing = (chain.getArg(0) as Boolean) && !(chain.getArg(1) as Boolean)
            runOnMain {
                if (locked != showing) {
                    locked = showing
                    lockscreen?.refresh()
                    updateAlpha()
                }
            }
            chain.proceed()
        }
    }

    private fun installLockscreenHooks() {
        lockscreen = NavigationLockscreen.install(
            hooks = hooks,
            classLoader = classLoader,
            ui = main,
            locked = { locked },
            enabled = { showLockscreen },
        )
        val screen = HookSupport.findClassOrNull(classLoader, "com.android.systemui.keyguard.ScreenLifecycle")
        val turnedOn = screen?.let { HookSupport.findMethod(it, "dispatchScreenTurnedOn") }
        if (turnedOn != null) {
            hooks.intercept(
                id = "systemui.nav-visibility-screen-on",
                executable = turnedOn,
                description = "ScreenLifecycle.dispatchScreenTurnedOn",
            ) { chain ->
                val result = chain.proceed()
                runOnMain { lockscreen?.onScreenOn() }
                result
            }
        }
    }

    private fun installHomeTask() {
        homeTask = try {
            NavigationHomeTask(
                logger = hooks.logger,
                classLoader = classLoader,
                ui = main,
                changed = { focus ->
                    runOnMain {
                        if (atHome != focus.home) {
                            atHome = focus.home
                            updateAlpha()
                        }
                    }
                },
            )
        } catch (error: ReflectiveOperationException) {
            hooks.logger.debug { "导航小横条桌面任务接口不可用: ${error.javaClass.simpleName}" }
            null
        } catch (error: RuntimeException) {
            hooks.logger.debug { "导航小横条桌面任务接口不可用: ${error.javaClass.simpleName}" }
            null
        } catch (error: LinkageError) {
            hooks.logger.debug { "导航小横条桌面任务接口不可用: ${error.javaClass.simpleName}" }
            null
        }
    }

    private fun reload() {
        hideHome = Prefs.isEnabled(Prefs.Keys.NAV_HIDE_HOME)
        hidePanel = Prefs.isEnabled(Prefs.Keys.NAV_HIDE_PANEL)
        hideRecents = Prefs.isEnabled(Prefs.Keys.NAV_HIDE_RECENTS)
        showLockscreen = Prefs.isEnabled(Prefs.Keys.NAV_SHOW_LOCKSCREEN)
        if (!hideRecents) overviewRequested = false
        if (!hidePanel) {
            notificationFlag = false
            controlsFlag = false
        }
        homeTask?.setEnabled(hideHome)
        lockscreen?.refresh()
        updateAlpha()
    }

    private fun trackHandle(view: View) {
        val previous = handle.get()
        if (previous === view) {
            updateAlpha()
            return
        }
        if (previous != null && hiddenApplied) previous.transitionAlpha = 1f
        handle = WeakReference(view)
        appliedAlpha = Float.NaN
        hiddenApplied = false
        cancelAlphaAnimator()
        updateAlpha()
    }

    private fun updateAlpha() {
        if (Looper.myLooper() != main.looper) {
            main.post { updateAlpha() }
            return
        }
        val view = handle.get() ?: return
        val manage = hideHome || hidePanel || hideRecents
        if (!manage) {
            cancelAlphaAnimator()
            if (hiddenApplied) {
                view.transitionAlpha = 1f
                hiddenApplied = false
            }
            appliedAlpha = Float.NaN
            return
        }
        val hidden = (hideHome && !locked && atHome && !imeVisible) ||
            (hideRecents && !locked && overviewRequested) ||
            (hidePanel && !imeVisible && (notificationFlag || controlsFlag))
        // 未由本功能隐藏时完全不触碰原生 transitionAlpha，避免与系统转场动画冲突。
        if (!hidden && !hiddenApplied) {
            appliedAlpha = Float.NaN
            return
        }
        if (hidden) hiddenApplied = true
        val target = if (hidden) 0f else 1f
        if (alphaAnimator != null) {
            if (animatingTo == target) return
            cancelAlphaAnimator()
        }
        val current = if (appliedAlpha.isFinite()) appliedAlpha else view.transitionAlpha
        if (current == target) {
            if (target == 1f) {
                hiddenApplied = false
                appliedAlpha = Float.NaN
            } else {
                appliedAlpha = 0f
            }
            return
        }
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.transitionAlpha = target
            if (target == 1f) {
                hiddenApplied = false
                appliedAlpha = Float.NaN
            } else {
                appliedAlpha = 0f
            }
            return
        }
        val animator = ValueAnimator.ofFloat(current, target)
        animatingTo = target
        animator.duration = if (target > current) FADE_IN_MS else FADE_OUT_MS
        animator.addUpdateListener { frame ->
            val value = frame.animatedValue as Float
            appliedAlpha = value
            handle.get()?.transitionAlpha = value
        }
        animator.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (alphaAnimator === animation) {
                    alphaAnimator = null
                    animatingTo = Float.NaN
                    handle.get()?.transitionAlpha = target
                    if (target == 1f) {
                        hiddenApplied = false
                        appliedAlpha = Float.NaN
                    } else {
                        appliedAlpha = 0f
                    }
                }
            }
        })
        alphaAnimator = animator
        animator.start()
    }

    private fun cancelAlphaAnimator() {
        val animator = alphaAnimator
        alphaAnimator = null
        animatingTo = Float.NaN
        animator?.cancel()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == main.looper) block() else main.post(block)
    }

    private fun isPrimaryHandle(view: View): Boolean {
        val display = view.display ?: return false
        if (display.displayId != Display.DEFAULT_DISPLAY) return false
        val params = view.rootView.layoutParams as? WindowManager.LayoutParams ?: return false
        return params.title?.contentEquals("NavigationBar_displayId_0") == true
    }

    private companion object {
        const val HANDLE_CLASS = "com.oplus.systemui.navigationbar.gesture.sidegesture.OplusNavigationHandle"
        const val OVERVIEW_FLAGS = 0x00920000
        const val NOTIFICATIONS = 4L or 1073741824L
        const val CONTROLS = 2048L
        const val IME = 262144L
        const val FADE_OUT_MS = 96L
        const val FADE_IN_MS = 160L
        val VISIBILITY_KEYS = setOf(
            Prefs.Keys.NAV_HIDE_HOME,
            Prefs.Keys.NAV_HIDE_PANEL,
            Prefs.Keys.NAV_HIDE_RECENTS,
            Prefs.Keys.NAV_SHOW_LOCKSCREEN,
        )
    }
}
