package io.github.mangi.eta.hook.navigation;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Android's legacy contextual search helper lives in system_server, independently of
 * the user's active VoiceInteractionService. Never dispatch a voice session from here. */
final class NativeGoogleSearch extends BroadcastReceiver {
    private static final String SERVICE = "com.android.server.voiceinteraction.VoiceInteractionManagerService";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String PERMISSION = "android.permission.ACCESS_VOICE_INTERACTION_SERVICE";
    private static final String PROVIDER = "config_defaultContextualSearchPackageName";
    private static final int SYSTEM_USER = 0;
    private static final long MAX_AGE_MS = 1500;
    private final NavigationFollowModule module;
    private final SharedPreferences prefs;
    private final Context context;
    private final Object stub;
    private final Contract contract;
    private final AtomicBoolean running = new AtomicBoolean();

    record Contract(Method prepare, Method launch, Field disabled) {}

    static Contract resolve(Class<?> type) throws ReflectiveOperationException {
        return new Contract(NavigationFollowModule.method(type, "getContextualSearchIntent", Intent.class, Bundle.class),
                NavigationFollowModule.method(type, "startContextualSearch", boolean.class, Intent.class, int.class),
                NavigationFollowModule.field(type, "mTemporarilyDisabled", boolean.class));
    }

    static void install(NavigationFollowModule module, ClassLoader loader) {
        try {
            Class<?> service = Class.forName(SERVICE, false, loader);
            Class<?> stub = Class.forName(SERVICE + "$VoiceInteractionManagerServiceStub", false, loader);
            Contract contract = resolve(stub);
            Field serviceContext = NavigationFollowModule.field(service, "mContext", Context.class);
            Field binder = NavigationFollowModule.field(service, "mServiceStub", stub);
            Method boot = NavigationFollowModule.method(service, "onBootPhase", void.class, int.class);
            module.hook(boot).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                if ((int) chain.getArg(0) == 1000) { // PHASE_BOOT_COMPLETED
                    try {
                        Object owner = chain.getThisObject();
                        Context context = (Context) serviceContext.get(owner);
                        var receiver = new NativeGoogleSearch(module, context, binder.get(owner), contract);
                        context.registerReceiver(receiver, new IntentFilter(GoogleSearchRequest.ACTION),
                                PERMISSION, null, Context.RECEIVER_EXPORTED);
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                        module.log(Log.WARN, "COSNavigation", "Contextual search registration unavailable");
                    }
                }
                return result;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.WARN, "COSNavigation", "No compatible contextual search helper");
        }
    }

    private NativeGoogleSearch(NavigationFollowModule module, Context context, Object stub, Contract contract) {
        this.module = module;
        this.context = context;
        this.stub = stub;
        this.contract = contract;
        this.prefs = module.getRemotePreferences(NavigationFollowModule.GROUP);
    }

    static boolean accepts(Intent intent, String sender, int uid, int systemUiUid, long now) {
        if (uid < 0 || uid != systemUiUid || !SYSTEM_UI.equals(sender)
                || !GoogleSearchRequest.ACTION.equals(intent.getAction()) || !"android".equals(intent.getPackage()))
            return false;
        long sent = intent.getLongExtra(GoogleSearchRequest.TIME, -1);
        return sent >= 0 && sent <= now && now - sent <= MAX_AGE_MS;
    }

    @Override public void onReceive(Context receiver, Intent intent) {
        if (!isOrderedBroadcast()) return;
        setResultCode(GoogleSearchRequest.DENIED);
        try {
            if (!accepts(intent, getSentFromPackage(), getSentFromUid(),
                    context.getPackageManager().getPackageUid(SYSTEM_UI, 0), SystemClock.elapsedRealtime())
                    || !running.compareAndSet(false, true)) return;
        } catch (PackageManager.NameNotFoundException | RuntimeException invalid) {
            return;
        }
        long sent = intent.getLongExtra(GoogleSearchRequest.TIME, -1);
        PendingResult response = goAsync();
        CompletableFuture.runAsync(() -> {
            try {
                response.setResultCode(search(sent));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                response.setResultCode(GoogleSearchRequest.UNAVAILABLE);
                module.log(Log.WARN, "COSNavigation", "Contextual search invocation unavailable");
            } finally {
                running.set(false);
                response.finish();
            }
        });
    }

    private boolean allowed(long sent) throws IllegalAccessException {
        return SystemClock.elapsedRealtime() - sent <= MAX_AGE_MS
                && NavigationLongPress.googleAuthorized(prefs.getAll())
                && !contract.disabled().getBoolean(stub) && NavigationAssist.handleEnabled(context)
                && NavigationAssist.canStart(context) && GoogleSearchRequest.searchEnabled(context);
    }

    private int search(long sent) throws ReflectiveOperationException {
        if (!allowed(sent)) return GoogleSearchRequest.DENIED;
        if (!GoogleSearchRequest.googleInstalled(context)) return GoogleSearchRequest.UNAVAILABLE;
        var info = context.getPackageManager().resolveActivity(
                new Intent(GoogleSearchRequest.HELPER).setPackage(NavigationAssist.GOOGLE), PackageManager.MATCH_ALL);
        if (info == null || info.activityInfo == null || !info.activityInfo.enabled
                || !NavigationAssist.GOOGLE.equals(info.activityInfo.packageName)) return GoogleSearchRequest.UNAVAILABLE;
        ComponentName target = new ComponentName(info.activityInfo.packageName, info.activityInfo.name);
        Intent prepared = prepare(context.getResources());
        if (!valid(prepared, target)) return GoogleSearchRequest.UNAVAILABLE;
        if (!allowed(sent) || !GoogleSearchRequest.googleInstalled(context)) return GoogleSearchRequest.DENIED;
        // This receiver and the verified SystemUI sender are both in the foreground system user.
        return Boolean.TRUE.equals(contract.launch().invoke(stub, prepared, SYSTEM_USER))
                ? Activity.RESULT_OK : GoogleSearchRequest.UNAVAILABLE;
    }

    static boolean valid(Intent prepared, ComponentName expected) {
        return prepared != null && GoogleSearchRequest.HELPER.equals(prepared.getAction())
                && NavigationAssist.GOOGLE.equals(prepared.getPackage()) && expected.equals(prepared.getComponent())
                && NavigationAssist.GOOGLE.equals(expected.getPackageName())
                && !prepared.getBooleanExtra("com.android.contextualsearch.flag_secure_found", false)
                && !prepared.getBooleanExtra("com.android.contextualsearch.is_managed_profile_visible", false)
                && prepared.hasExtra("com.android.contextualsearch.screenshot");
    }

    @SuppressLint("DiscouragedApi") // This internal resource has different IDs on different releases.
    private Intent prepare(Resources resources) throws ReflectiveOperationException {
        int id = resources.getIdentifier(PROVIDER, "string", "android");
        if (id == 0) return null;
        String provider = resources.getString(id);
        Bundle args = NavigationAssist.sessionArgs(true);
        if (NavigationAssist.GOOGLE.equals(provider)) return (Intent) contract.prepare().invoke(stub, args);
        if (!provider.isEmpty()) return null;

        // On domestic ColorOS the helper exists but its provider resource is empty.
        // Supply only this lookup on this worker during the framework's own preparation.
        // No global setting, assistant role, caller identity or permission is changed.
        Thread requester = Thread.currentThread();
        Method read = resources.getClass().getMethod("getString", int.class);
        module.deoptimize(contract.prepare());
        var scoped = module.hook(read).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> Thread.currentThread() == requester && chain.getThisObject() == resources
                        && (int) chain.getArg(0) == id ? NavigationAssist.GOOGLE : chain.proceed());
        try {
            return (Intent) contract.prepare().invoke(stub, args);
        } finally {
            scoped.unhook();
        }
    }
}
