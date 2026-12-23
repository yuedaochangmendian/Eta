package io.github.mangi.eta.hook.navigation;

import android.os.Handler;
import android.app.ActivityManager.RunningTaskInfo;
import android.content.ComponentName;
import android.content.res.Configuration;
import android.util.Log;
import android.view.Display;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Consumer;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Tracks the focus and whether the focused task is above another window. */
final class NavigationHomeTask {
    record Focus(boolean home, int taskId, ComponentName activity, boolean floating) {
        Focus(boolean home, int taskId, ComponentName activity) {
            this(home, taskId, activity, false);
        }

        boolean matches(int task, ComponentName component) {
            return !home && !floating && taskId == task && activity != null && activity.equals(component);
        }

        boolean matchesTask(int task, ComponentName component) {
            return !home && !floating && taskId == task && activity != null && component != null
                    && activity.getPackageName().equals(component.getPackageName());
        }
    }

    private static final String SHARED = "com.android.systemui.shared.system.";
    private static final int ACTIVITY_TYPE_HOME = 2;
    private static final int WINDOWING_MODE_PINNED = 2, WINDOWING_MODE_FREEFORM = 5;
    private static final int COLOROS_FLOATING_SCENARIO = 1;

    private final NavigationFollowModule module;
    private final Handler ui;
    private final Consumer<Focus> changed;
    private final boolean clearWhenMissing;
    private final Method register, unregister, focused, runningTasks, activityType, windowingMode, scenario;
    private final Field displayId, focusedTask, taskId, topActivity, configuration;
    private final Object listeners, listener, taskManager;
    private final Runnable refresh = this::query;
    private volatile boolean registered;
    private boolean querying, changedWhileQuerying, failed;
    private Focus lastFocus;

    NavigationHomeTask(NavigationFollowModule module, ClassLoader loader, Handler ui,
                       Consumer<Focus> changed)
            throws ReflectiveOperationException {
        this(module, loader, ui, changed, false);
    }

    NavigationHomeTask(NavigationFollowModule module, ClassLoader loader, Handler ui,
                       Consumer<Focus> changed, boolean clearWhenMissing)
            throws ReflectiveOperationException {
        this.module = module;
        this.ui = ui;
        this.changed = changed;
        this.clearWhenMissing = clearWhenMissing;
        Class<?> stack = Class.forName(SHARED + "TaskStackChangeListeners", false, loader);
        Class<?> callback = Class.forName(SHARED + "TaskStackChangeListener", false, loader);
        listeners = method(stack, "getInstance", stack).invoke(null);
        register = method(stack, "registerTaskStackListener", void.class, callback);
        unregister = method(stack, "unregisterTaskStackListener", void.class, callback);
        Class<?> task = Class.forName("android.app.TaskInfo", false, loader);
        activityType = method(task, "getActivityType", int.class);
        windowingMode = method(task, "getWindowingMode", int.class);
        scenario = colorOsScenario(loader);
        configuration = taskConfiguration(task);
        displayId = field(task, "displayId", int.class);
        taskId = field(task, "taskId", int.class);
        topActivity = field(task, "topActivity", ComponentName.class);
        Field focusedField;
        try { focusedField = field(task, "isFocused", boolean.class); }
        catch (NoSuchFieldException unavailable) { focusedField = null; }
        focusedTask = focusedField;
        listener = Proxy.newProxyInstance(loader, new Class<?>[]{callback}, (proxy, call, args) -> switch (call.getName()) {
            case "onTaskMovedToFront", "onTaskStackChanged" -> {
                ui.removeCallbacks(refresh);
                // The posted focus query can still be reporting the app we just left.
                if (registered && args != null && args.length == 1 && args[0] instanceof RunningTaskInfo taskInfo
                        && displayId.getInt(taskInfo) == Display.DEFAULT_DISPLAY && focusedTask != null
                        && focusedTask.getBoolean(taskInfo)) {
                    Focus focus = readFocus(taskInfo);
                    if (focus != null) publish(focus);
                    if (querying) changedWhileQuerying = true;
                }
                ui.post(refresh);
                yield null;
            }
            case "equals" -> proxy == args[0];
            case "hashCode" -> System.identityHashCode(proxy);
            case "toString" -> "ColorOS Enhance Home task listener";
            default -> null;
        });
        Class<?> manager = Class.forName("android.app.ActivityTaskManager", false, loader);
        Class<?> service = Class.forName("android.app.IActivityTaskManager", false, loader);
        Class<?> rootTask = Class.forName("android.app.ActivityTaskManager$RootTaskInfo", false, loader);
        taskManager = method(manager, "getService", service).invoke(null);
        focused = method(service, "getFocusedRootTaskInfo", rootTask);
        runningTasks = clearWhenMissing && focusedTask != null ? runningTasks(service) : null;
    }

    void setEnabled(boolean enabled) {
        if (registered == enabled || (enabled && failed)) return;
        try {
            if (enabled) {
                register.invoke(listeners, listener);
                registered = true;
                query();
            } else {
                unregister.invoke(listeners, listener);
                registered = false;
                ui.removeCallbacks(refresh);
                publish(null);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            module.log(Log.WARN, "COSNavigation", "Home task listener unavailable", error);
        }
    }

    private void query() {
        if (!registered) return;
        if (querying) {
            changedWhileQuerying = true;
            return;
        }
        querying = true;
        ForkJoinPool.commonPool().execute(() -> {
            Focus focus = null;
            try {
                focus = focusedActivityTask();
                if (focus == null) {
                    Object current = focused.invoke(taskManager);
                    if (current != null && displayId.getInt(current) == Display.DEFAULT_DISPLAY)
                        focus = readFocus(current);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                module.log(Log.WARN, "COSNavigation", "Could not read the focused Home task", error);
                ui.post(() -> {
                    failed = true;
                    setEnabled(false);
                });
            }
            Focus result = focus;
            ui.post(() -> {
                querying = false;
                if (changedWhileQuerying) {
                    changedWhileQuerying = false;
                    query();
                } else if (registered && (result != null || clearWhenMissing)) publish(result);
            });
        });
    }

    private Focus focusedActivityTask() {
        if (runningTasks == null) return null;
        try {
            if (runningTasks.invoke(taskManager, 4, false, false, Display.DEFAULT_DISPLAY) instanceof List<?> tasks) {
                for (Object task : tasks) {
                    if (!(task instanceof RunningTaskInfo)
                            || displayId.getInt(task) != Display.DEFAULT_DISPLAY || !focusedTask.getBoolean(task)) continue;
                    Focus focus = readFocus(task);
                    if (focus != null && focus.activity() != null) return focus;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // The focused root remains available when the firmware restricts the leaf list.
        }
        return null;
    }

    private static Method runningTasks(Class<?> service) {
        try {
            return method(service, "getTasks", List.class, int.class, boolean.class, boolean.class, int.class);
        } catch (NoSuchMethodException unavailable) {
            return null;
        }
    }

    private Focus readFocus(Object info) throws ReflectiveOperationException {
        int type = (int) activityType.invoke(info);
        return type == 0 ? null : new Focus(type == ACTIVITY_TYPE_HOME, taskId.getInt(info),
                (ComponentName) topActivity.get(info), isFloating(info));
    }

    private void publish(Focus focus) {
        if (Objects.equals(lastFocus, focus)) return;
        lastFocus = focus;
        changed.accept(focus);
    }

    void observeTaskInfo(RunningTaskInfo info) throws ReflectiveOperationException {
        observeTaskInfo(info, false);
    }

    void observeActivityInfo(RunningTaskInfo info) throws ReflectiveOperationException {
        if (registered) observeTaskInfo(info, true);
    }

    private void observeTaskInfo(RunningTaskInfo info, boolean trackActivity) throws ReflectiveOperationException {
        if (displayId.getInt(info) != Display.DEFAULT_DISPLAY || focusedTask == null || !focusedTask.getBoolean(info))
            return;
        Focus focus = readFocus(info);
        if (focus == null) return;
        ui.post(() -> {
            // Maximizing a ColorOS float can keep the same focus and windowing mode.
            if (!registered || lastFocus == null || lastFocus.taskId() != focus.taskId()) return;
            if (lastFocus.floating() == focus.floating()
                    && (!trackActivity || Objects.equals(lastFocus.activity(), focus.activity()))) return;
            if (querying) changedWhileQuerying = true;
            publish(focus);
        });
    }

    boolean isFloating(Object info) {
        try {
            int mode = (int) windowingMode.invoke(info);
            if (mode == WINDOWING_MODE_FREEFORM || mode == WINDOWING_MODE_PINNED) return true;
            return scenario != null && configuration != null
                    && (int) scenario.invoke(null, configuration.get(info)) == COLOROS_FLOATING_SCENARIO;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private static Field taskConfiguration(Class<?> task) {
        try { return field(task, "configuration", Configuration.class); }
        catch (NoSuchFieldException unavailable) { return null; }
    }

    private static Method colorOsScenario(ClassLoader loader) {
        try {
            var util = Class.forName("com.android.wm.shell.transition.TransitionAnimationUtil", false, loader);
            var read = method(util, "getScenario", int.class, Configuration.class);
            return java.lang.reflect.Modifier.isStatic(read.getModifiers()) ? read : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    void refreshFocus() {
        ui.removeCallbacks(refresh);
        query();
    }

    void invalidateFocus() {
        if (!registered) return;
        publish(null);
        refreshFocus();
    }
}
