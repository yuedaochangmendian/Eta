package io.github.mangi.eta.hook.navigation;

import io.github.mangi.eta.BuildConfig;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import java.util.Objects;
import java.util.ArrayList;
import java.util.List;

/** Exchanges control markers with WindowManager and explicit Activity selections with SystemUI. */
public final class NavigationInsetMarkerProvider extends ContentProvider {
    static final Uri URI = Uri.parse("content://" + BuildConfig.APPLICATION_ID + ".navigation_inset_marker");
    static final Uri ACTIVITY_CAPTURE = URI.buildUpon().appendPath("activity_capture").build();
    static final Uri FOOTER_FILL = URI.buildUpon().appendPath("footer_fill").build();
    private static final long CAPTURE_MS = 120_000;
    private static final int MAX_OBSERVED = 32;
    private record Capture(long token, long expires, String pkg, ArrayList<String> seen) {}
    public record ActivitySelection(String pkg, String activity) {}
    private record Match(IBinder service, String pkg, int windowId, String id) {}
    private static volatile Match current;
    private static Capture capture;
    private static ActivitySelection pickedActivity;
    private static volatile NavigationFooterFill footer;

    static void setFooter(Context context, NavigationFooterFill fill) {
        context.getContentResolver().call(URI, "set_footer_fill", null, fill == null ? null : fill.bundle());
    }

    static void publish(Context context, IBinder service, String pkg, int windowId, String id) {
        Match next = service == null ? null : new Match(service, pkg, windowId, id);
        if (Objects.equals(next, current)) return;
        current = next;
        context.getContentResolver().notifyChange(URI, null);
    }

    public static boolean beginActivityCapture(Context context, String pkg) {
        if (!NavigationInsetRules.validPackage(pkg)) return false;
        synchronized (NavigationInsetMarkerProvider.class) {
            pickedActivity = null;
            capture = new Capture(SystemClock.elapsedRealtimeNanos(), SystemClock.elapsedRealtime() + CAPTURE_MS,
                    pkg, new ArrayList<>());
        }
        context.getContentResolver().notifyChange(ACTIVITY_CAPTURE, null);
        return true;
    }

    public static List<String> finishActivityCapture(Context context, String pkg) {
        List<String> result;
        synchronized (NavigationInsetMarkerProvider.class) {
            if (capture == null || !capture.pkg().equals(pkg)) return List.of();
            result = List.copyOf(capture.seen());
            capture = null;
        }
        context.getContentResolver().notifyChange(ACTIVITY_CAPTURE, null);
        return result;
    }

    public static synchronized ActivitySelection takeActivitySelection() {
        ActivitySelection result = pickedActivity;
        pickedActivity = null;
        return result;
    }

    private static synchronized Bundle readActivityCapture() {
        if (capture == null || SystemClock.elapsedRealtime() >= capture.expires()) return Bundle.EMPTY;
        var reply = new Bundle();
        reply.putString("package", capture.pkg());
        reply.putLong("token", capture.token());
        reply.putLong("expires", capture.expires());
        return reply;
    }

    private static synchronized void reportActivity(String pkg, Bundle extras) {
        if (!matchesCapture(pkg, extras)) return;
        String activity = extras.getString("activity");
        if (!NavigationInsetRules.validActivity(activity)) return;
        capture.seen().remove(activity);
        capture.seen().add(0, activity);
        if (capture.seen().size() > MAX_OBSERVED) capture.seen().remove(capture.seen().size() - 1);
    }

    private static boolean matchesCapture(String pkg, Bundle extras) {
        return capture != null && extras != null && capture.pkg().equals(pkg)
                && capture.token() == extras.getLong("token") && SystemClock.elapsedRealtime() < capture.expires();
    }

    private Bundle completeActivityCapture(String pkg, Bundle extras, boolean select) {
        synchronized (NavigationInsetMarkerProvider.class) {
            if (!matchesCapture(pkg, extras)) return Bundle.EMPTY;
            if (select) {
                String activity = extras.getString("activity");
                if (!NavigationInsetRules.validActivity(activity)) return Bundle.EMPTY;
                pickedActivity = new ActivitySelection(pkg, activity);
            }
            capture = null;
        }
        long caller = Binder.clearCallingIdentity();
        try { getContext().getContentResolver().notifyChange(ACTIVITY_CAPTURE, null); }
        finally { Binder.restoreCallingIdentity(caller); }
        var result = new Bundle();
        result.putBoolean("ok", true);
        return result;
    }

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if ("set_footer_fill".equals(method)) {
            if (Binder.getCallingUid() != Process.SYSTEM_UID) throw new SecurityException("Navigation fill caller denied");
            NavigationFooterFill next = NavigationFooterFill.read(extras);
            synchronized (NavigationInsetMarkerProvider.class) {
                if (Objects.equals(footer, next)) return Bundle.EMPTY;
                footer = next;
            }
            long caller = Binder.clearCallingIdentity();
            try { getContext().getContentResolver().notifyChange(FOOTER_FILL, null, ContentResolver.NOTIFY_UPDATE); }
            finally { Binder.restoreCallingIdentity(caller); }
            return Bundle.EMPTY;
        }
        if ("window_marker".equals(method)) {
            if (Binder.getCallingUid() != Process.SYSTEM_UID) throw new SecurityException("Window marker caller denied");
            Match match = current;
            if (match == null) return Bundle.EMPTY;
            var result = new Bundle();
            result.putBinder("service", match.service());
            result.putInt("window", match.windowId());
            result.putString("package", match.pkg());
            result.putString("id", match.id());
            return result;
        }
        try {
            if (Binder.getCallingUid() !=
                    getContext().getPackageManager().getPackageUid("com.android.systemui", 0))
                throw new SecurityException("Navigation inset marker caller denied");
        } catch (android.content.pm.PackageManager.NameNotFoundException missing) {
            throw new SecurityException("SystemUI unavailable");
        }
        if ("footer_fill".equals(method)) {
            var selected = footer;
            return selected == null ? Bundle.EMPTY : selected.bundle();
        }
        if ("activity_capture".equals(method)) return readActivityCapture();
        if ("activity_observed".equals(method)) {
            reportActivity(arg, extras);
            return Bundle.EMPTY;
        }
        if ("activity_selected".equals(method) || "activity_cancelled".equals(method))
            return completeActivityCapture(arg, extras, "activity_selected".equals(method));
        throw new IllegalArgumentException("Unknown inset request");
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
