package io.github.mangi.eta.hook.navigation

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.hook.support.HookRegistrar
import io.github.mangi.eta.hook.support.HookSupport
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/**
 * 自定义长按小横条触发时间。
 *
 * 移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NativeNavigationOcrHold`，仅在系统识别到长按小横条手势时临时替换手势检测器阈值。
 */
internal class NavigationOcrHoldHooks(
    private val hooks: HookRegistrar,
    private val classLoader: ClassLoader,
) {
    private val main = Handler(Looper.getMainLooper())
    private val presses = WeakHashMap<Any, Press>()
    @Volatile
    private var configured = 0

    @Volatile
    private var failed = false

    private val reloadRunnable = Runnable { reload() }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == Prefs.Keys.NAV_OCR_HOLD_ENABLED || key == Prefs.Keys.NAV_OCR_HOLD_MS) {
            main.removeCallbacks(reloadRunnable)
            main.post(reloadRunnable)
        }
    }

    private data class Press(val downTime: Long, val timeout: Int)
    private data class SavedThreshold(val detector: Any, val timeout: Int)
    private data class Contract(
        val touch: Method,
        val ocrEnabled: Method,
        val threshold: Field,
        val detectors: List<Field>,
    )

    fun install() {
        val handle = HookSupport.findClassOrNull(classLoader, HANDLE_CLASS)
        val detector = HookSupport.findClassOrNull(classLoader, DETECTOR_CLASS)
        val utils = HookSupport.findClassOrNull(classLoader, UTILS_CLASS)
        if (handle == null || detector == null || utils == null || !View::class.java.isAssignableFrom(handle)) {
            hooks.skipped(
                id = "systemui.nav-ocr-hold",
                description = "OplusNavigationHandle 长按计时",
                detail = "未找到导航小横条长按计时接口，保留系统长按时间",
            )
            return
        }
        val contract = try {
            val touch = declaredMethod(handle, "handleValidTouchEvent", MotionEvent::class.java)
                ?.takeIf { !Modifier.isStatic(it.modifiers) }
                ?: return missing("handleValidTouchEvent")
            val ocrEnabled = HookSupport.findMethod(utils, "isEnableOcrScreen")
                ?.takeIf { Modifier.isStatic(it.modifiers) && it.returnType == Boolean::class.javaPrimitiveType!! }
                ?: return missing("OplusNavBarUtils.isEnableOcrScreen")
            val threshold = declaredField(detector, "mLongPressThreshold")
                ?.takeIf {
                    it.type == Int::class.javaPrimitiveType!! &&
                        !Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers)
                }
                ?: return missing("NavigationGestureDetector.mLongPressThreshold")
            val detectors = handle.declaredFields
                .filter { it.type == detector && !Modifier.isStatic(it.modifiers) }
                .onEach { it.isAccessible = true }
            if (detectors.isEmpty()) return missing("OplusNavigationHandle.gestureDetector")
            Contract(touch, ocrEnabled, threshold, detectors)
        } catch (error: RuntimeException) {
            return missing(error.javaClass.simpleName)
        } catch (error: LinkageError) {
            return missing(error.javaClass.simpleName)
        }
        hooks.intercept(
            id = "systemui.nav-ocr-hold-touch",
            executable = contract.touch,
            description = "OplusNavigationHandle.handleValidTouchEvent(长按时间)",
        ) { chain ->
            if (failed) return@intercept chain.proceed()
            val handleObject = chain.thisObject
            val event = chain.getArg(0) as MotionEvent
            val action = event.actionMasked
            val press: Press
            if (action == MotionEvent.ACTION_DOWN) {
                presses.remove(handleObject)
                val timeout = configured
                if (timeout == 0 || !ocrEnabled(contract)) return@intercept chain.proceed()
                press = Press(event.downTime, timeout)
                presses[handleObject] = press
            } else if (action == MotionEvent.ACTION_MOVE &&
                event.classification == MotionEvent.CLASSIFICATION_AMBIGUOUS_GESTURE
            ) {
                // ColorOS 在移动被判定为模糊手势时可能重新计时。
                val existing = presses[handleObject]
                if (existing == null || existing.downTime != event.downTime) return@intercept chain.proceed()
                press = existing
            } else {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                    action == MotionEvent.ACTION_POINTER_DOWN
                ) {
                    presses.remove(handleObject)
                }
                return@intercept chain.proceed()
            }
            val original = ArrayList<SavedThreshold>(contract.detectors.size)
            try {
                for (field in contract.detectors) {
                    val detector = field.get(handleObject) ?: continue
                    original.add(SavedThreshold(detector, contract.threshold.getInt(detector)))
                    contract.threshold.setInt(detector, press.timeout)
                }
            } catch (error: IllegalAccessException) {
                restore(contract.threshold, original)
                presses.remove(handleObject)
                reportFailure(error)
                return@intercept chain.proceed()
            } catch (error: RuntimeException) {
                restore(contract.threshold, original)
                presses.remove(handleObject)
                reportFailure(error)
                return@intercept chain.proceed()
            }
            return@intercept try {
                chain.proceed()
            } finally {
                // 检测器已完成本次消息排队，恢复 OEM 原阈值避免影响其他调用方。
                restore(contract.threshold, original)
            }
        }
        Prefs.registerRemoteListener(listener)
        reload()
    }

    private fun missing(detail: String) {
        hooks.skipped(
            id = "systemui.nav-ocr-hold",
            description = "OplusNavigationHandle 长按计时",
            detail = "缺少 $detail，保留系统长按时间",
        )
    }

    private fun reload() {
        if (failed) return
        val enabled = Prefs.isEnabled(Prefs.Keys.NAV_OCR_HOLD_ENABLED)
        val raw = Prefs.getInt(Prefs.Keys.NAV_OCR_HOLD_MS, DEFAULT_MS)
        configured = if (enabled && raw in MIN_MS..MAX_MS && (raw - MIN_MS) % STEP_MS == 0) raw else 0
        if (configured == 0) presses.clear()
    }

    private fun ocrEnabled(contract: Contract): Boolean {
        return try {
            contract.ocrEnabled.invoke(null) == true
        } catch (error: ReflectiveOperationException) {
            reportFailure(error)
            false
        } catch (error: RuntimeException) {
            reportFailure(error)
            false
        }
    }

    private fun restore(threshold: Field, original: List<SavedThreshold>) {
        for (index in original.indices.reversed()) {
            val saved = original[index]
            try {
                threshold.setInt(saved.detector, saved.timeout)
            } catch (error: IllegalAccessException) {
                reportFailure(error)
            } catch (error: RuntimeException) {
                reportFailure(error)
            }
        }
    }

    private fun reportFailure(error: Throwable) {
        if (failed) return
        failed = true
        hooks.logger.warnThrottled("nav_ocr_hold_failure") {
            "自定义小横条长按时间失败，已回退系统行为: ${error.javaClass.simpleName}"
        }
    }

    private companion object {
        const val HANDLE_CLASS = "com.oplus.systemui.navigationbar.gesture.sidegesture.OplusNavigationHandle"
        const val DETECTOR_CLASS =
            "com.oplus.systemui.navigationbar.gesture.sidegesture.NavigationGestureDetector"
        const val UTILS_CLASS = "com.oplus.systemui.navigationbar.utils.OplusNavBarUtils"
        const val DEFAULT_MS = 800
        const val MIN_MS = 400
        const val MAX_MS = 2000
        const val STEP_MS = 50
    }
}
