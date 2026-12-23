package io.github.mangi.eta.hook.navigation;

import android.app.Activity;
import android.app.BroadcastOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.provider.Settings;
import io.github.mangi.eta.hook.navigation.NavigationAssist.Result;
import java.util.HexFormat;

/** The request carries only a gesture time. The framework chooses and verifies the target. */
final class GoogleSearchRequest {
    static final String ACTION = "io.github.mangi.eta.hook.navigation.GOOGLE_CONTEXTUAL_SEARCH";
    static final String TIME = "elapsed";
    static final String HELPER = "com.android.contextualsearch.LAUNCH";
    private static final String SERVICE = "android.app.contextualsearch.action.LAUNCH_CONTEXTUAL_SEARCH";
    static final int UNAVAILABLE = Activity.RESULT_FIRST_USER;
    static final int DENIED = UNAVAILABLE + 1;

    // Google app signing lineage, including the Android 13+ rotated key.
    private static final byte[] ORIGINAL = HexFormat.of().parseHex(
            "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83");
    private static final byte[] ROTATED = HexFormat.of().parseHex(
            "7ce83c1b71f3d572fed04c8d40c5cb10ff75e6d87d9df6fbd53f0468c2905053");

    private GoogleSearchRequest() {}

    static boolean googleInstalled(Context context) {
        var pm = context.getPackageManager();
        return pm.hasSigningCertificate(NavigationAssist.GOOGLE, ORIGINAL, PackageManager.CERT_INPUT_SHA256)
                || pm.hasSigningCertificate(NavigationAssist.GOOGLE, ROTATED, PackageManager.CERT_INPUT_SHA256);
    }

    static boolean searchEnabled(Context context) {
        // Contextual search is a separate system feature. The assistant's access
        // controls belong to its voice session and are never modified here.
        return Settings.Secure.getInt(context.getContentResolver(), "search_all_entrypoints_enabled", 1) != 0;
    }

    static boolean googleProvider(Context context) {
        if (!NavigationAssist.GOOGLE.equals(Settings.Secure.getString(
                context.getContentResolver(), "contextual_search_package"))) return false;
        var result = context.getPackageManager().resolveActivity(
                new Intent(SERVICE).setPackage(NavigationAssist.GOOGLE), PackageManager.MATCH_ALL);
        return result != null && result.activityInfo != null && result.activityInfo.enabled
                && NavigationAssist.GOOGLE.equals(result.activityInfo.packageName);
    }

    static Result send(Context context) {
        var options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true);
        var request = new Intent(ACTION).setPackage("android")
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY | Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(TIME, SystemClock.elapsedRealtime());
        context.sendOrderedBroadcast(request, null, options.toBundle(), new BroadcastReceiver() {
            @Override public void onReceive(Context receiver, Intent intent) {
                Result result = switch (getResultCode()) {
                    case Activity.RESULT_OK -> Result.STARTED;
                    case Activity.RESULT_CANCELED -> Result.FRAMEWORK_MISSING;
                    case DENIED -> Result.BLOCKED;
                    default -> Result.GOOGLE_UNAVAILABLE;
                };
                try { NativeNavigationOcrAction.complete(context, result); }
                catch (RuntimeException | LinkageError unavailable) { /* A stale toast must not restart SystemUI. */ }
            }
        }, null, Activity.RESULT_CANCELED, null, null);
        return Result.PENDING;
    }
}
