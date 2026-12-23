package io.github.mangi.eta.hook.navigation;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.UserHandle;
import android.util.Log;
import android.view.Display;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.function.Function;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Retains an already hidden gesture handle while a trusted SystemUI entry dispatches a launch. */
final class NavigationLaunchEntry {
    private static final String PHONE = "com.android.systemui.statusbar.phone.";
    private static final String OPLUS_PHONE = "com.oplus.systemui.statusbar.phone.";
    private static final String SEEDLING = "com.oplus.systemui.notification.lockscreen.";

    record Request(Object action, String packageName, int taskId) {
        boolean matches(int task, String pkg) {
            if (taskId >= 0 && task >= 0)
                return task == taskId && (packageName == null || pkg == null || packageName.equals(pkg));
            return packageName != null && packageName.equals(pkg);
        }

        boolean sameAction(Object candidate) {
            return action != null && (action == candidate
                    || action instanceof PendingIntent && action.equals(candidate));
        }
    }

    static void install(NavigationFollowModule module, ClassLoader loader, ArrayList<HookHandle> hooks,
                        NativeNavigationOverview overview) {
        var launch = new NavigationLaunchEntry(module, loader, hooks, overview);
        launch.installActivityIntentSend();
        launch.installNotification();
        launch.installCapsule();
        launch.installQueuedSeedling();
        launch.installSeedlingHost();
        launch.installSeedlingIntent();
    }

    private final NavigationFollowModule module;
    private final ClassLoader loader;
    private final ArrayList<HookHandle> hooks;
    private final NativeNavigationOverview overview;
    private final Method pendingActivity;

    private NavigationLaunchEntry(NavigationFollowModule module, ClassLoader loader, ArrayList<HookHandle> hooks,
                                  NativeNavigationOverview overview) {
        this.module = module;
        this.loader = loader;
        this.hooks = hooks;
        this.overview = overview;
        pendingActivity = optional(PendingIntent.class, "getIntent", Intent.class);
    }

    private void installNotification() {
        try {
            var starter = type(PHONE + "StatusBarNotificationActivityStarter");
            var entry = type("com.android.systemui.statusbar.notification.collection.NotificationEntry");
            var row = type("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow");
            var start = method(starter, "startNotificationIntent", void.class, PendingIntent.class, Intent.class,
                    entry, row, boolean.class, boolean.class, boolean.class);
            observePending(start, 0, 1);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            logUnavailable("notification dispatch", unavailable);
        }
    }

    private void installCapsule() {
        try {
            var starter = type(SEEDLING + "launch.CapsuleActivityStarterImpl");
            var row = type("com.android.systemui.statusbar.notification.row.ExpandableView");
            var start = method(starter, "startViewIntent", void.class, PendingIntent.class, Intent.class,
                    row, boolean.class, boolean.class);
            observePending(start, 0, 1);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            logUnavailable("capsule dispatch", unavailable);
        }
    }

    private void observePending(Method start, int pendingIndex, int fillInIndex) {
        hooks.add(module.hook(start).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            var pending = (PendingIntent) chain.getArg(pendingIndex);
            Request request = pendingRequest(pending, (Intent) chain.getArg(fillInIndex));
            if (request != null) overview.beginExternalOpening(request);
            boolean returned = false;
            try {
                Object result = chain.proceed();
                returned = true;
                return result;
            } finally {
                if (!returned && request != null) overview.failExternalOpening(request.action);
            }
        }));
    }

    private void installActivityIntentSend() {
        try {
            var send = method(PendingIntent.class, "sendAndReturnResult", int.class, Context.class, int.class,
                    Intent.class, PendingIntent.OnFinished.class, Handler.class, String.class, Bundle.class);
            hooks.add(module.hook(send).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object action = chain.getThisObject();
                boolean accepted = false;
                try {
                    Object result = chain.proceed();
                    accepted = (int) result >= 0;
                    return result;
                } finally {
                    if (!accepted) overview.failExternalOpening(action);
                }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            logUnavailable("launch result", unavailable);
        }
    }

    private void installQueuedSeedling() {
        try {
            var starter = type(OPLUS_PHONE + "OplusStatusBarNotificationActivityStarterExImpl");
            var params = type(PHONE + "UbiquitousClickAfterDismissedParams");
            var start = method(starter, "handleUbiquitousClickAfterKeyguardDismissed", boolean.class,
                    params, boolean.class, boolean.class);
            hooks.add(module.hook(start).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Request request = seedlingRequest(chain.getArg(0));
                if (request != null) overview.beginExternalOpening(request);
                boolean accepted = false;
                try {
                    Object result = chain.proceed();
                    accepted = Boolean.TRUE.equals(result);
                    return result;
                } finally {
                    if (!accepted && request != null) overview.failExternalOpening(request.action);
                }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            logUnavailable("launch after panel collapse", unavailable);
        }
    }

    private void installSeedlingHost() {
        try {
            var api = type("com.android.systemui.plugins.statusbar.SeedlingPlugin$IStub");
            var host = type("com.oplus.systemui.statusbar.seeding.SeedlingPluginManager$SeedlingHost");
            if (!api.isAssignableFrom(host)) return;
            var call = method(host, "call", Bundle.class, Bundle.class);
            hooks.add(module.hook(call).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Request request = seedlingHostRequest((Bundle) chain.getArg(0), pending -> pendingRequest(pending, null));
                if (request == null) return chain.proceed();
                overview.beginExternalOpening(request);
                boolean returned = false;
                try {
                    Object result = chain.proceed();
                    returned = true;
                    return result;
                } finally {
                    if (!returned) overview.failExternalOpening(request.action);
                }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            logUnavailable("seedling host dispatch", unavailable);
        }
    }

    static Request seedlingHostRequest(Bundle data, Function<PendingIntent, Request> activityRequest) {
        if (data == null || data.getInt("displayid", Display.DEFAULT_DISPLAY) != Display.DEFAULT_DISPLAY) return null;
        String action = data.getString("method");
        if (action == null) return null;
        String entry = data.getString("entryType");
        boolean capsule = "statusBar".equals(entry) || "notification".equals(entry);
        try {
            return switch (action) {
                case "startPendingIntent" -> capsule
                        ? activityRequest.apply(data.getParcelable("startIntent", PendingIntent.class)) : null;
                case "startTask" -> capsule
                        ? intentRequest(data, data.getParcelable("startIntent", Intent.class), data.getInt("taskId", -1))
                        : null;
                case "startActivityAsUser" -> intentRequest(data, data.getParcelable("startIntent", Intent.class), -1);
                default -> null;
            };
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private static Request intentRequest(Object origin, Intent intent, int taskId) {
        String pkg = destination(intent);
        if (pkg == null && taskId < 0) return null;
        return new Request(intent == null ? origin : intent, pkg, taskId);
    }

    private void installSeedlingIntent() {
        try {
            var starter = type(SEEDLING + "seedling.SeedingActivityStarter");
            var start = method(starter, "startActivityAsUser", void.class, Context.class, Intent.class, UserHandle.class,
                    String.class, boolean.class, type("kotlin.jvm.functions.Function0"));
            hooks.add(module.hook(start).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Intent intent = (Intent) chain.getArg(1);
                String pkg = destination(intent);
                if (pkg == null) return chain.proceed();
                overview.beginExternalOpening(new Request(intent, pkg, -1));
                boolean returned = false;
                try {
                    Object result = chain.proceed();
                    returned = true;
                    return result;
                } finally {
                    if (!returned) overview.failExternalOpening(intent);
                }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            logUnavailable("seedling activity dispatch", unavailable);
        }
    }

    private Request seedlingRequest(Object params) {
        if (params == null) return null;
        var owner = params.getClass();
        try {
            Method pending = optional(owner, "getPendingIntent", PendingIntent.class);
            if (pending != null) return pendingRequest((PendingIntent) pending.invoke(params), null);
            Method task = optional(owner, "getTaskId", int.class);
            Method intent = optional(owner, task == null ? "getIntent" : "getBaseIntent", Intent.class);
            Intent target = intent == null ? null : (Intent) intent.invoke(params);
            int taskId = task == null ? -1 : (int) task.invoke(params);
            return intentRequest(params, target, taskId);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private Request pendingRequest(PendingIntent pending, Intent fillIn) {
        if (pending == null || !pending.isActivity()) return null;
        String pkg = null;
        try {
            if (pendingActivity != null) pkg = destination((Intent) pendingActivity.invoke(pending));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { }
        if (pkg == null) pkg = destination(fillIn);
        if (pkg == null) pkg = pending.getCreatorPackage();
        return pkg == null ? null : new Request(pending, pkg, -1);
    }

    private static String destination(Intent intent) {
        if (intent == null) return null;
        return intent.getComponent() == null ? intent.getPackage() : intent.getComponent().getPackageName();
    }

    private static Method optional(Class<?> owner, String name, Class<?> result) {
        try { return method(owner, name, result); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return null; }
    }

    private Class<?> type(String name) throws ClassNotFoundException { return Class.forName(name, false, loader); }

    private void logUnavailable(String route, Throwable unavailable) {
        module.log(Log.DEBUG, "COSNavigation", "Navigation opening entry unavailable: " + route, unavailable);
    }
}
