package io.github.mangi.eta.hook.navigation;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.UserManager;
import android.provider.Settings;
import android.service.voice.VoiceInteractionSession;
import android.view.Display;
import java.lang.reflect.Method;

/** Runs in SystemUI. Android owns the interaction session and all access to screen content. */
final class NavigationAssist {
    static final String GOOGLE = "com.google.android.googlequicksearchbox";
    private static final int NAV_HANDLE_ENTRYPOINT = 1;
    private static final int NAV_HANDLE_INVOCATION = 8;

    enum Result {
        STARTED(null), BLOCKED(null), PENDING(null),
        GOOGLE_UNAVAILABLE("未找到可用的 Google 即圈即搜入口"),
        SEARCH_DISABLED("系统已关闭即圈即搜"),
        SCREEN_DISABLED("请在长按小横条设置中允许向 Google 提供屏幕内容"),
        FRAMEWORK_MISSING("请勾选系统框架作用域并完整重启手机"),
        SEARCH_UNAVAILABLE("即圈即搜不可用，请检查设备支持和默认数字助理"),
        ASSIST_UNAVAILABLE("无法唤起数字助理，请检查默认数字助理设置");

        final String message;
        Result(String message) { this.message = message; }
    }

    private NavigationAssist() {}

    static boolean handleEnabled(Context context) {
        var resolver = context.getContentResolver();
        // The three-button Home key shares the OCR listener. Leave it and the initial
        // ColorOS consent dialog alone, even if they would also pass isEnableOcrScreen().
        return Settings.Secure.getInt(resolver, "navigation_mode", -1) == 2
                && Settings.Secure.getInt(resolver, "oplus_home_handle_wake_up_ocr_enable", 0) == 1;
    }

    static boolean canStart(Context context) {
        var users = context.getSystemService(UserManager.class);
        var keyguard = context.getSystemService(KeyguardManager.class);
        var power = context.getSystemService(PowerManager.class);
        var activity = context.getSystemService(ActivityManager.class);
        return users != null && users.isUserUnlocked() && users.isUserForeground()
                && power != null && power.isInteractive()
                && keyguard != null && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked()
                && activity != null && activity.getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_NONE
                && Settings.Secure.getInt(context.getContentResolver(), "user_setup_complete", 0) == 1;
    }

    static Result start(Context context, int action, boolean googleAuthorized) throws ReflectiveOperationException {
        if ((action != NavigationLongPress.SEARCH && action != NavigationLongPress.ASSIST
                && action != NavigationLongPress.GOOGLE_SEARCH)
                || !handleEnabled(context) || !canStart(context))
            return Result.BLOCKED;
        if (action == NavigationLongPress.GOOGLE_SEARCH) {
            if (!googleAuthorized) return Result.SCREEN_DISABLED;
            if (!GoogleSearchRequest.searchEnabled(context)) return Result.SEARCH_DISABLED;
            if (!GoogleSearchRequest.googleInstalled(context)) return Result.GOOGLE_UNAVAILABLE;
            if (GoogleSearchRequest.googleProvider(context)
                    && (contextualSearch(searchManager(context)) || directContextualSearch()))
                return Result.STARTED;
            return GoogleSearchRequest.send(context);
        }
        boolean search = action == NavigationLongPress.SEARCH;
        if (search) {
            if (!GoogleSearchRequest.searchEnabled(context))
                return Result.SEARCH_UNAVAILABLE;
            if (contextualSearch(searchManager(context)) || directContextualSearch()) return Result.STARTED;
        }

        String setting = Settings.Secure.getString(context.getContentResolver(), "assistant");
        ComponentName assistant = setting == null ? null : ComponentName.unflattenFromString(setting);
        if (search && (assistant == null || !GOOGLE.equals(assistant.getPackageName())))
            return Result.SEARCH_UNAVAILABLE;
        if (assistant != null && voiceSession(context, assistant, search)) return Result.STARTED;
        if (search) return Result.SEARCH_UNAVAILABLE;

        // Activity-only assistants and the platform resolver when no role holder is set.
        Intent intent = new Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (assistant != null) {
            intent.setPackage(assistant.getPackageName());
            boolean offered = context.getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    .stream().anyMatch(info -> info.activityInfo != null && info.activityInfo.exported
                            && assistant.getClassName().equals(info.activityInfo.name));
            if (!offered) return Result.ASSIST_UNAVAILABLE;
            intent.setComponent(assistant);
        }
        context.startActivity(intent);
        return Result.STARTED;
    }

    private static Object searchManager(Context context) {
        if (context.checkSelfPermission("android.permission.ACCESS_CONTEXTUAL_SEARCH")
                != PackageManager.PERMISSION_GRANTED) return null;
        try {
            return context.getSystemService(Class.forName("android.app.contextualsearch.ContextualSearchManager"));
        } catch (ClassNotFoundException unavailable) {
            return null;
        }
    }

    /** Eta 兼容兜底：SystemUI 直接调用系统 contextual_search binder，避免 OEM 分发与权限差异。 */
    private static boolean directContextualSearch() {
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            Object binder = serviceManager.getDeclaredMethod("getService", String.class)
                    .invoke(null, "contextual_search");
            if (!(binder instanceof IBinder)) return false;
            Class<?> stub = Class.forName("android.app.contextualsearch.IContextualSearchManager$Stub");
            Object service = stub.getDeclaredMethod("asInterface", IBinder.class).invoke(null, binder);
            if (service == null) return false;
            Class<?> type = Class.forName("android.app.contextualsearch.IContextualSearchManager");
            try {
                Class<?> config = Class.forName("android.app.contextualsearch.ContextualSearchConfig");
                type.getDeclaredMethod("startContextualSearch", int.class, config)
                        .invoke(service, NAV_HANDLE_ENTRYPOINT, null);
            } catch (NoSuchMethodException olderFramework) {
                type.getDeclaredMethod("startContextualSearch", int.class)
                        .invoke(service, NAV_HANDLE_ENTRYPOINT);
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    static boolean contextualSearch(Object manager) throws ReflectiveOperationException {
        if (manager == null) return false;
        Class<?> type = manager.getClass();
        try {
            Method available = type.getMethod("isContextualSearchAvailable");
            if (!Boolean.TRUE.equals(available.invoke(manager))) return false;
        } catch (NoSuchMethodException olderFramework) {
            // Early Android 16 builds only expose the integer entrypoint.
        }
        type.getMethod("startContextualSearch", int.class).invoke(manager, NAV_HANDLE_ENTRYPOINT);
        return true;
    }

    @SuppressLint("PrivateApi") // Same framework helper used by SystemUI's AssistManager.
    private static boolean voiceSession(Context context, ComponentName assistant, boolean search)
            throws ReflectiveOperationException {
        Class<?> type = Class.forName("com.android.internal.app.AssistUtils");
        Object utils = type.getConstructor(Context.class).newInstance(context);
        if (!assistant.equals(type.getMethod("getActiveServiceComponentName").invoke(utils))) return false;
        Class<?> callback = Class.forName("com.android.internal.app.IVoiceInteractionSessionShowCallback");
        Bundle args = sessionArgs(search);
        int flags = VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE;
        try {
            Method show = type.getMethod("showSessionForActiveService", Bundle.class, int.class,
                    String.class, callback, IBinder.class);
            return Boolean.TRUE.equals(show.invoke(utils, args, flags, context.getAttributionTag(), null, null));
        } catch (NoSuchMethodException olderFramework) {
            Method show = type.getMethod("showSessionForActiveService", Bundle.class, int.class, callback, IBinder.class);
            return Boolean.TRUE.equals(show.invoke(utils, args, flags, null, null));
        }
    }

    static Bundle sessionArgs(boolean search) {
        Bundle args = new Bundle();
        args.putInt("invocation_type", NAV_HANDLE_INVOCATION);
        if (Build.VERSION.SDK_INT >= 37) args.putInt(Intent.EXTRA_ASSIST_DISPLAY_ID, Display.DEFAULT_DISPLAY);
        if (search) args.putInt("omni.entry_point", NAV_HANDLE_ENTRYPOINT);
        return args;
    }
}
