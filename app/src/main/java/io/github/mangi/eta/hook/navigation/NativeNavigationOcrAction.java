package io.github.mangi.eta.hook.navigation;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.Toast;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.WeakHashMap;

/** Replace only the OCR listener, after ColorOS has accepted the handle gesture. */
final class NativeNavigationOcrAction {
    private static final String BUSINESS = "com.oplus.systemui.navigationbar.ocrscreen.OplusOcrScreenBusiness";
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_OCR_ACTION;
    private volatile int configured;
    private volatile boolean googleAuthorized;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        if (key == null || NavigationLongPress.ACTION.equals(key) || NavigationLongPress.GOOGLE_SCREEN.equals(key))
            reload(prefs);
    };

    // ColorOS allocates a new service handler on each show-press. A cancelled gesture
    // can disappear without a long-press callback, so never retain the handler.
    private final WeakHashMap<Object, Integer> presses = new WeakHashMap<>();
    private static final int CONSUMED = -1;

    record Contract(Method prepare, Method press, Method cancel, Method context, Field handler) {}

    static Contract resolve(Class<?> business) throws ReflectiveOperationException {
        Method prepare = NavigationFollowModule.method(business, "onPreLongPress", void.class);
        Method press = NavigationFollowModule.method(business, "onLongPressed", void.class);
        Method cancel = NavigationFollowModule.method(business, "onLongPressCancel", void.class);
        Method context = NavigationFollowModule.method(business, "getContext", Context.class);
        Field handler = business.getDeclaredField("currentServiceHandler");
        if (Modifier.isStatic(prepare.getModifiers()) || Modifier.isStatic(press.getModifiers())
                || Modifier.isStatic(cancel.getModifiers()) || Modifier.isStatic(context.getModifiers())
                || Modifier.isStatic(handler.getModifiers()) || handler.getType().isPrimitive())
            throw new NoSuchMethodException("Navigation OCR listener contract");
        handler.setAccessible(true);
        return new Contract(prepare, press, cancel, context, handler);
    }

    void install(NavigationFollowModule module, ClassLoader loader) {
        XposedInterface.HookHandle press = null, prepare = null;
        try {
            var contract = resolve(Class.forName(BUSINESS, false, loader));
            var prefs = module.getRemotePreferences(NavigationFollowModule.GROUP);
            press = module.hook(contract.press()).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> intercept(contract, chain.getThisObject(), false, configured) ? null : chain.proceed());
            prepare = module.hook(contract.prepare()).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> intercept(contract, chain.getThisObject(), true, configured) ? null : chain.proceed());
            prefs.registerOnSharedPreferenceChangeListener(listener);
            reload(prefs);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            if (prepare != null) prepare.unhook();
            if (press != null) press.unhook();
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
            DiagnosticReporter.failure(POINT, unavailable);
        }
    }

    private void reload(SharedPreferences prefs) {
        try {
            var values = prefs.getAll();
            googleAuthorized = NavigationLongPress.googleAuthorized(values);
            configured = NavigationLongPress.action(values);
            DiagnosticReporter.report(POINT, configured == NavigationLongPress.STOCK
                    ? DiagnosticPoint.State.NATIVE : DiagnosticPoint.State.WAITING);
        } catch (RuntimeException failure) {
            googleAuthorized = false;
            configured = NavigationLongPress.STOCK;
            failure(failure);
        }
    }

    boolean intercept(Contract contract, Object owner, boolean preparing, int configuredAction) {
        if (configuredAction == NavigationLongPress.STOCK && presses.isEmpty()) return false;
        Context context;
        int action;
        try {
            Object handler = contract.handler().get(owner);
            if (handler == null) return false;
            context = (Context) contract.context().invoke(owner);
            action = select(handler, preparing, configuredAction, NavigationAssist.handleEnabled(context));
            if (action == NavigationLongPress.STOCK) return false;
            if (preparing || action == CONSUMED) return true;
            // Release the OEM feedback/service via its own cancellation path. Do
            // not let a late service connection start OCR after a replacement.
            contract.cancel().invoke(owner);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            failure(failure);
            return false;
        }
        // Once cancelled we own this gesture, including when the selected service is missing.
        try { launch(context, action); }
        catch (RuntimeException | LinkageError failure) { failure(failure); }
        return true;
    }

    private int select(Object handler, boolean preparing, int action, boolean enabled) {
        // Older handle animations skip the prepare callback. In either path the
        // selected replacement remains stable even if preferences change mid-press.
        int selected = presses.getOrDefault(handler, enabled ? action : NavigationLongPress.STOCK);
        if (selected != NavigationLongPress.STOCK)
            presses.put(handler, preparing ? selected : CONSUMED);
        return selected;
    }

    private void launch(Context context, int action) {
        NavigationAssist.Result result;
        try {
            result = NavigationAssist.start(context, action, googleAuthorized);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            failure(failure);
            result = switch (action) {
                case NavigationLongPress.GOOGLE_SEARCH -> NavigationAssist.Result.GOOGLE_UNAVAILABLE;
                case NavigationLongPress.SEARCH -> NavigationAssist.Result.SEARCH_UNAVAILABLE;
                default -> NavigationAssist.Result.ASSIST_UNAVAILABLE;
            };
        }
        complete(context, result);
    }

    static void complete(Context context, NavigationAssist.Result result) {
        if (result == NavigationAssist.Result.BLOCKED || result == NavigationAssist.Result.PENDING) return;
        DiagnosticReporter.report(POINT, result == NavigationAssist.Result.STARTED
                ? DiagnosticPoint.State.ACTIVE : DiagnosticPoint.State.UNSUPPORTED);
        if (result.message != null) Toast.makeText(context, result.message, Toast.LENGTH_SHORT).show();
    }

    private static void failure(Throwable failure) {
        DiagnosticReporter.report(POINT, DiagnosticPoint.State.FAILED);
        DiagnosticReporter.failure(POINT, failure);
    }
}
