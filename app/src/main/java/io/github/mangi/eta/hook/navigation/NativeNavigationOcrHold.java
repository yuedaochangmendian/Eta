package io.github.mangi.eta.hook.navigation;

import android.content.SharedPreferences;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Changes only the built-in navigation handle's OCR gesture timer. */
public final class NativeNavigationOcrHold {
    public static final String ENABLED = "ocr_handle_hold_enabled";
    public static final String DURATION = "ocr_handle_hold_ms";
    public static final int DEFAULT_MS = 800;
    public static final int MIN_MS = 400;
    public static final int MAX_MS = 2000;
    public static final int STEP_MS = 50;
    static final String HANDLE = "com.oplus.systemui.navigationbar.gesture.sidegesture.OplusNavigationHandle";
    static final String DETECTOR = "com.oplus.systemui.navigationbar.gesture.sidegesture.NavigationGestureDetector";
    static final String UTILS = "com.oplus.systemui.navigationbar.utils.OplusNavBarUtils";
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_OCR_HOLD;

    private record Press(long downTime, int timeout) {}
    private record SavedThreshold(Object detector, int timeout) {}
    private record Contract(Method touch, Method ocrEnabled, Field threshold, List<Field> detectors) {}

    private final NavigationFollowModule module;
    private final WeakHashMap<Object, Press> presses = new WeakHashMap<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        if (key == null || ENABLED.equals(key) || DURATION.equals(key)) reload(prefs);
    };
    private volatile int configured;
    private volatile boolean observed;
    private volatile boolean failed;

    NativeNavigationOcrHold(NavigationFollowModule module) { this.module = module; }

    static int duration(Map<String, ?> values) {
        if (!Boolean.TRUE.equals(values.get(ENABLED))) return 0;
        Object value = values.get(DURATION);
        return value instanceof Integer ms && ms >= MIN_MS && ms <= MAX_MS
                && (ms - MIN_MS) % STEP_MS == 0 ? ms : DEFAULT_MS;
    }

    void install(ClassLoader loader) {
        XposedInterface.HookHandle hook = null;
        try {
            var contract = resolve(Class.forName(HANDLE, false, loader), Class.forName(DETECTOR, false, loader),
                    Class.forName(UTILS, false, loader));
            var prefs = module.getRemotePreferences(NavigationFollowModule.GROUP);
            hook = module.hook(contract.touch()).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> onTouch(contract, chain));
            prefs.registerOnSharedPreferenceChangeListener(listener);
            reload(prefs);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            if (hook != null) hook.unhook();
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
            DiagnosticReporter.failure(POINT, unavailable);
            module.log(Log.WARN, "COSNavigation", "Navigation handle OCR timer unavailable", unavailable);
        }
    }

    private static Contract resolve(Class<?> handle, Class<?> detector, Class<?> utils)
            throws ReflectiveOperationException {
        if (!View.class.isAssignableFrom(handle)) throw new NoSuchMethodException("Navigation handle view");
        Method touch = NavigationFollowModule.method(handle, "handleValidTouchEvent", void.class, MotionEvent.class);
        Method ocrEnabled = NavigationFollowModule.method(utils, "isEnableOcrScreen", boolean.class);
        Field threshold = NavigationFollowModule.field(detector, "mLongPressThreshold", int.class);
        if (Modifier.isStatic(touch.getModifiers()) || !Modifier.isStatic(ocrEnabled.getModifiers())
                || Modifier.isStatic(threshold.getModifiers()) || Modifier.isFinal(threshold.getModifiers()))
            throw new NoSuchMethodException("Navigation handle OCR timer contract");
        var detectors = new ArrayList<Field>();
        for (Field field : handle.getDeclaredFields()) {
            if (field.getType() == detector && !Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                detectors.add(field);
            }
        }
        if (detectors.isEmpty()) throw new NoSuchFieldException("Navigation handle gesture detector");
        return new Contract(touch, ocrEnabled, threshold, List.copyOf(detectors));
    }

    private void reload(SharedPreferences prefs) {
        try {
            configured = duration(prefs.getAll());
            observed = false;
            DiagnosticReporter.report(POINT, configured == 0 ? DiagnosticPoint.State.NATIVE : DiagnosticPoint.State.WAITING);
        } catch (RuntimeException unavailable) {
            configured = 0;
            reportFailure(unavailable);
        }
    }

    private Object onTouch(Contract contract, XposedInterface.Chain chain) throws Throwable {
        Object handle = chain.getThisObject();
        MotionEvent event = (MotionEvent) chain.getArg(0);
        int action = event.getActionMasked();
        Press press;
        if (action == MotionEvent.ACTION_DOWN) {
            presses.remove(handle);
            int timeout = configured;
            if (timeout == 0 || !ocrEnabled(contract)) return chain.proceed();
            press = new Press(event.getDownTime(), timeout);
            presses.put(handle, press);
        } else if (action == MotionEvent.ACTION_MOVE
                && event.getClassification() == MotionEvent.CLASSIFICATION_AMBIGUOUS_GESTURE) {
            // ColorOS can re-arm the timer when a movement is classified as ambiguous.
            press = presses.get(handle);
            if (press == null || press.downTime() != event.getDownTime()) return chain.proceed();
        } else {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_POINTER_DOWN) presses.remove(handle);
            return chain.proceed();
        }

        var original = new ArrayList<SavedThreshold>(contract.detectors().size());
        try {
            for (Field field : contract.detectors()) {
                Object detector = field.get(handle);
                if (detector == null) continue;
                original.add(new SavedThreshold(detector, contract.threshold().getInt(detector)));
                contract.threshold().setInt(detector, press.timeout());
            }
        } catch (IllegalAccessException | RuntimeException unavailable) {
            restore(contract.threshold(), original);
            presses.remove(handle);
            reportFailure(unavailable);
            return chain.proceed();
        }
        Object result;
        try {
            result = chain.proceed();
        } finally {
            // The detector has already queued its messages. Leave its stored OEM
            // threshold intact for all other callers.
            restore(contract.threshold(), original);
        }
        if (!observed && !failed && action == MotionEvent.ACTION_DOWN && !original.isEmpty() && configured != 0) {
            observed = true;
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.ACTIVE);
        }
        return result;
    }

    private boolean ocrEnabled(Contract contract) {
        try { return Boolean.TRUE.equals(contract.ocrEnabled().invoke(null)); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            reportFailure(unavailable);
            return false;
        }
    }

    private void restore(Field threshold, List<SavedThreshold> original) {
        for (int index = original.size() - 1; index >= 0; index--) {
            SavedThreshold saved = original.get(index);
            try { threshold.setInt(saved.detector(), saved.timeout()); }
            catch (IllegalAccessException | RuntimeException unavailable) { reportFailure(unavailable); }
        }
    }

    private void reportFailure(Throwable failure) {
        if (failed) return;
        failed = true;
        DiagnosticReporter.report(POINT, DiagnosticPoint.State.FAILED);
        DiagnosticReporter.failure(POINT, failure);
    }
}
