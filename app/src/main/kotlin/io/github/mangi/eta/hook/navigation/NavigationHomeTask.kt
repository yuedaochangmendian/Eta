package io.github.mangi.eta.hook.navigation

import android.app.ActivityManager.RunningTaskInfo
import android.content.ComponentName
import android.content.res.Configuration
import android.os.Handler
import android.view.Display
import io.github.mangi.eta.hook.support.HookSupport
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ForkJoinPool

/**
 * 跟踪前台焦点任务是否为桌面。
 *
 * 移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NavigationHomeTask`，用于桌面隐藏小横条与最近任务判断。
 */
internal class NavigationHomeTask(
    private val logger: io.github.mangi.eta.core.ModuleLogger,
    classLoader: ClassLoader,
    private val ui: Handler,
    private val changed: (Focus) -> Unit,
) {
    data class Focus(
        val home: Boolean,
        val taskId: Int,
        val activity: ComponentName?,
        val floating: Boolean,
    )

    private val listeners: Any
    private val register: Method
    private val unregister: Method
    private val listener: Any
    private val taskManager: Any
    private val focused: Method
    private val runningTasks: Method?
    private val activityType: Method
    private val windowingMode: Method
    private val scenario: Method?
    private val configuration: Field?
    private val displayId: Field
    private val taskId: Field
    private val topActivity: Field
    private val focusedTask: Field?

    private val refresh = Runnable { query() }
    private var registered = false
    private var querying = false
    private var changedWhileQuerying = false
    private var failed = false
    private var lastFocus: Focus? = null

    init {
        val stack = Class.forName(SHARED + "TaskStackChangeListeners", false, classLoader)
        val callback = Class.forName(SHARED + "TaskStackChangeListener", false, classLoader)
        listeners = HookSupport.findMethod(stack, "getInstance")?.invoke(null)
            ?: throw ReflectiveOperationException("TaskStackChangeListeners.getInstance")
        register = HookSupport.findMethod(stack, "registerTaskStackListener", callback)
            ?: throw ReflectiveOperationException("registerTaskStackListener")
        unregister = HookSupport.findMethod(stack, "unregisterTaskStackListener", callback)
            ?: throw ReflectiveOperationException("unregisterTaskStackListener")
        val task = Class.forName("android.app.TaskInfo", false, classLoader)
        activityType = HookSupport.findMethod(task, "getActivityType")
            ?: throw ReflectiveOperationException("TaskInfo.getActivityType")
        windowingMode = HookSupport.findMethod(task, "getWindowingMode")
            ?: throw ReflectiveOperationException("TaskInfo.getWindowingMode")
        scenario = colorOsScenario(classLoader)
        configuration = HookSupport.findField(task, "configuration")?.takeIf { it.type == Configuration::class.java }
        displayId = HookSupport.findField(task, "displayId")?.takeIf { it.type == Int::class.javaPrimitiveType!! }
            ?: throw ReflectiveOperationException("TaskInfo.displayId")
        taskId = HookSupport.findField(task, "taskId")?.takeIf { it.type == Int::class.javaPrimitiveType!! }
            ?: throw ReflectiveOperationException("TaskInfo.taskId")
        topActivity = HookSupport.findField(task, "topActivity")?.takeIf { it.type == ComponentName::class.java }
            ?: throw ReflectiveOperationException("TaskInfo.topActivity")
        focusedTask = HookSupport.findField(task, "isFocused")?.takeIf { it.type == Boolean::class.javaPrimitiveType!! }

        listener = Proxy.newProxyInstance(classLoader, arrayOf(callback)) { proxy, call, args ->
            when (call.name) {
                "onTaskMovedToFront", "onTaskStackChanged" -> {
                    ui.removeCallbacks(refresh)
                    if (registered && args != null && args.size == 1 && args[0] is RunningTaskInfo &&
                        focusedTask != null
                    ) {
                        val info = args[0] as RunningTaskInfo
                        try {
                            if (displayId.getInt(info) == Display.DEFAULT_DISPLAY && focusedTask.getBoolean(info)) {
                                readFocus(info)?.let(::publish)
                            }
                        } catch (_: ReflectiveOperationException) {
                        } catch (_: RuntimeException) {
                        }
                    }
                    if (querying) changedWhileQuerying = true
                    ui.post(refresh)
                    null
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "Eta Home task listener"
                else -> null
            }
        }
        val manager = Class.forName("android.app.ActivityTaskManager", false, classLoader)
        val service = Class.forName("android.app.IActivityTaskManager", false, classLoader)
        val rootTask = Class.forName("android.app.ActivityTaskManager\$RootTaskInfo", false, classLoader)
        taskManager = HookSupport.findMethod(manager, "getService", service)?.invoke(null)
            ?: throw ReflectiveOperationException("ActivityTaskManager.getService")
        focused = HookSupport.findMethod(service, "getFocusedRootTaskInfo", rootTask)
            ?: throw ReflectiveOperationException("getFocusedRootTaskInfo")
        runningTasks = if (focusedTask != null) {
            HookSupport.findMethod(
                service,
                "getTasks",
                List::class.java,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            )
        } else {
            null
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (registered == enabled || enabled && failed) return
        try {
            if (enabled) {
                register.invoke(listeners, listener)
                registered = true
                query()
            } else {
                unregister.invoke(listeners, listener)
                registered = false
                ui.removeCallbacks(refresh)
                publish(null)
            }
        } catch (error: ReflectiveOperationException) {
            logger.warnThrottled("navigation_home_task_toggle") {
                "导航小横条桌面任务监听不可用: ${error.javaClass.simpleName}"
            }
        } catch (error: RuntimeException) {
            logger.warnThrottled("navigation_home_task_toggle") {
                "导航小横条桌面任务监听不可用: ${error.javaClass.simpleName}"
            }
        }
    }

    private fun query() {
        if (!registered) return
        if (querying) {
            changedWhileQuerying = true
            return
        }
        querying = true
        ForkJoinPool.commonPool().execute {
            var focus: Focus? = null
            try {
                focus = focusedActivityTask()
                if (focus == null) {
                    val current = focused.invoke(taskManager)
                    if (current != null && displayId.getInt(current) == Display.DEFAULT_DISPLAY) {
                        focus = readFocus(current)
                    }
                }
            } catch (error: ReflectiveOperationException) {
                markFailed(error)
            } catch (error: RuntimeException) {
                markFailed(error)
            } catch (error: LinkageError) {
                markFailed(error)
            }
            val result = focus
            ui.post {
                querying = false
                if (changedWhileQuerying) {
                    changedWhileQuerying = false
                    query()
                } else if (registered && result != null) {
                    publish(result)
                }
            }
        }
    }

    private fun markFailed(error: Throwable) {
        logger.warnThrottled("navigation_home_task_query") {
            "读取导航小横条前台任务失败: ${error.javaClass.simpleName}"
        }
        ui.post {
            failed = true
            setEnabled(false)
        }
    }

    private fun focusedActivityTask(): Focus? {
        val tasksMethod = runningTasks ?: return null
        return try {
            val tasks = tasksMethod.invoke(
                taskManager,
                4,
                false,
                false,
                Display.DEFAULT_DISPLAY,
            ) as? List<*>
            tasks?.firstNotNullOfOrNull { task ->
                if (task !is RunningTaskInfo || displayId.getInt(task) != Display.DEFAULT_DISPLAY ||
                    focusedTask?.getBoolean(task) != true
                ) {
                    null
                } else {
                    readFocus(task)?.takeIf { it.activity != null }
                }
            }
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private fun readFocus(info: Any): Focus? {
        val type = activityType.invoke(info) as Int
        if (type == 0) return null
        return Focus(
            home = type == ACTIVITY_TYPE_HOME,
            taskId = taskId.getInt(info),
            activity = topActivity.get(info) as ComponentName?,
            floating = isFloating(info),
        )
    }

    private fun publish(focus: Focus?) {
        if (lastFocus == focus) return
        lastFocus = focus
        if (focus == null) changed(Focus(false, -1, null, false)) else changed(focus)
    }

    private fun isFloating(info: Any): Boolean {
        return try {
            val mode = windowingMode.invoke(info) as Int
            if (mode == WINDOWING_MODE_FREEFORM || mode == WINDOWING_MODE_PINNED) return true
            val scenarioMethod = scenario ?: return false
            val config = configuration?.get(info) as? Configuration ?: return false
            scenarioMethod.invoke(null, config) as Int == COLOROS_FLOATING_SCENARIO
        } catch (_: ReflectiveOperationException) {
            false
        } catch (_: RuntimeException) {
            false
        } catch (_: LinkageError) {
            false
        }
    }

    fun refreshFocus() {
        ui.removeCallbacks(refresh)
        query()
    }

    private companion object {
        const val SHARED = "com.android.systemui.shared.system."
        const val ACTIVITY_TYPE_HOME = 2
        const val WINDOWING_MODE_PINNED = 2
        const val WINDOWING_MODE_FREEFORM = 5
        const val COLOROS_FLOATING_SCENARIO = 1

        fun colorOsScenario(classLoader: ClassLoader): Method? {
            return try {
                val util = Class.forName(
                    "com.android.wm.shell.transition.TransitionAnimationUtil",
                    false,
                    classLoader,
                )
                HookSupport.findMethod(util, "getScenario", Configuration::class.java)
                    ?.takeIf { Modifier.isStatic(it.modifiers) && it.returnType == Int::class.javaPrimitiveType!! }
            } catch (_: ClassNotFoundException) {
                null
            } catch (_: LinkageError) {
                null
            }
        }
    }
}
