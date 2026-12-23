package io.github.mangi.eta.hook.navigation;

import android.app.ActivityManager.RunningTaskInfo;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.concurrent.ForkJoinPool;

/** Tracks Activity identity while the settings picker is open. */
final class NavigationInsetActivities {
    private record Capture(String pkg, long token, long expires) {}

    private final Handler main;
    private final NavigationHomeTask tasks;
    private final ContentObserver observer;
    private final NavigationInsetActivityPicker picker = new NavigationInsetActivityPicker();
    private final Runnable expire = this::clearCapture;
    private WeakReference<View> anchor = new WeakReference<>(null);
    private ContentResolver resolver;
    private Capture capture;
    private Capture completing;
    private boolean keyguardShowing;
    private long captureVersion;
    private long completedToken;
    private ComponentName activity;

    NavigationInsetActivities(NavigationFollowModule module, ClassLoader loader, Handler main)
            throws ReflectiveOperationException {
        this.main = main;
        tasks = new NavigationHomeTask(module, loader, main, this::onFocus, true);
        observer = new ContentObserver(main) {
            @Override public void onChange(boolean selfChange) { refreshCapture(); }
        };
    }

    void attach(View view) {
        boolean newAnchor = anchor.get() != view;
        if (newAnchor) {
            picker.hide();
            anchor = new WeakReference<>(view);
            updatePicker();
        }
        if (resolver != null) return;
        ContentResolver source = view.getContext().getContentResolver();
        try {
            source.registerContentObserver(NavigationInsetMarkerProvider.ACTIVITY_CAPTURE, false, observer);
            resolver = source;
            refreshCapture();
        } catch (RuntimeException unavailable) { /* Explicit recording is unavailable on this build. */ }
    }

    void foregroundChanged(String pkg) {
        if (capture == null) return;
        if (activity == null || !activity.getPackageName().equals(pkg)) tasks.invalidateFocus();
        else tasks.refreshFocus();
    }

    void keyguardChanged(boolean showing) {
        keyguardShowing = showing;
        if (!showing && capture != null) tasks.invalidateFocus();
        updatePicker();
    }

    void observeTaskInfo(RunningTaskInfo info) throws ReflectiveOperationException { tasks.observeActivityInfo(info); }

    private void updateTracking() { tasks.setEnabled(capture != null); }

    private void onFocus(NavigationHomeTask.Focus focus) {
        ComponentName next = focus == null || focus.floating() ? null : focus.activity();
        if (Objects.equals(activity, next)) return;
        activity = next;
        recordActivity();
        updatePicker();
    }

    private void refreshCapture() {
        if (resolver == null) return;
        long version = ++captureVersion;
        var source = resolver;
        ForkJoinPool.commonPool().execute(() -> {
            Capture next = null;
            try {
                Bundle result = source.call(NavigationInsetMarkerProvider.URI, "activity_capture", null, null);
                if (result != null && NavigationInsetRules.validPackage(result.getString("package")))
                    next = new Capture(result.getString("package"), result.getLong("token"), result.getLong("expires"));
            } catch (RuntimeException unavailable) { /* Existing rules still work. */ }
            Capture reply = next;
            main.post(() -> {
                if (captureVersion == version) acceptCapture(reply);
            });
        });
    }

    private void acceptCapture(Capture candidate) {
        if (candidate != null && candidate.token() == completedToken) return;
        long remaining = candidate == null ? 0 : candidate.expires() - SystemClock.elapsedRealtime();
        if (remaining <= 0) {
            clearCapture();
            return;
        }
        if (candidate.equals(capture)) {
            updatePicker();
            return;
        }
        picker.resetPosition();
        capture = candidate;
        main.removeCallbacks(expire);
        main.postDelayed(expire, remaining);
        updateTracking();
        tasks.refreshFocus();
        recordActivity();
        updatePicker();
    }

    private void recordActivity() {
        Capture active = capture;
        ComponentName seen = activity;
        var source = resolver;
        if (active == null || seen == null || source == null
                || !active.pkg().equals(seen.getPackageName()) || SystemClock.elapsedRealtime() >= active.expires())
            return;
        ForkJoinPool.commonPool().execute(() -> {
            var report = new Bundle();
            report.putLong("token", active.token());
            report.putString("activity", seen.getClassName());
            try { source.call(NavigationInsetMarkerProvider.URI, "activity_observed", active.pkg(), report); }
            catch (RuntimeException unavailable) { /* The recording may already have ended. */ }
        });
    }

    private void clearCapture() {
        if (capture == null) return;
        capture = null;
        picker.hide();
        main.removeCallbacks(expire);
        updateTracking();
    }

    private boolean matchesCapture(Capture request, ComponentName component) {
        return request != null && component != null
                && SystemClock.elapsedRealtime() < request.expires()
                && request.pkg().equals(component.getPackageName());
    }

    private void updatePicker() {
        View view = anchor.get();
        if (view == null || keyguardShowing || Objects.equals(completing, capture)
                || !matchesCapture(capture, activity)) {
            picker.hide();
            return;
        }
        picker.show(view, activity, this::completeCapture, () -> completeCapture(null));
    }

    private void completeCapture(ComponentName selected) {
        Capture request = capture;
        View view = anchor.get();
        ContentResolver source = resolver;
        if (view == null || source == null || Objects.equals(completing, request) || keyguardShowing
                || !matchesCapture(request, activity) || !NavigationInsetActivityPicker.interactive(view.getContext())
                || selected != null && !selected.equals(activity)) return;
        completing = request;
        picker.hide();
        var context = view.getContext();
        ForkJoinPool.commonPool().execute(() -> {
            boolean complete = false;
            try {
                var report = new Bundle();
                report.putLong("token", request.token());
                if (selected != null) report.putString("activity", selected.getClassName());
                Bundle result = source.call(NavigationInsetMarkerProvider.URI,
                        selected == null ? "activity_cancelled" : "activity_selected", request.pkg(), report);
                complete = result != null && result.getBoolean("ok");
            } catch (RuntimeException unavailable) {
                Log.d("COSNavigation", "Activity selection service unavailable", unavailable);
            }
            boolean accepted = complete;
            main.post(() -> {
                if (!request.equals(completing)) return;
                completing = null;
                if (capture != null && !request.equals(capture)) return;
                if (!accepted) {
                    refreshCapture();
                    return;
                }
                completedToken = request.token();
                clearCapture();
                if (selected == null || keyguardShowing || !NavigationInsetActivityPicker.interactive(context)) return;
                var intent = new Intent().setClassName("io.github.mangi.eta",
                                "io.github.mangi.eta.ui.navigation.NavigationInsetRulesActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                try { context.startActivity(intent); }
                catch (RuntimeException unavailable) {
                    Toast.makeText(context, "已选取，返回留白设置继续编辑。", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }
}
