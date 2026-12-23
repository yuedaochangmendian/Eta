package io.github.mangi.eta.hook.navigation;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

import android.content.SharedPreferences;
import android.app.ActivityManager.RunningTaskInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;

/** Adapts SystemUI's app-facing navigation inset and the handle's local sampling rectangle. */
final class NativeNavigationInsets {
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_INSET;
    private static final int GESTURAL_MODE = 2;
    private final NavigationFollowModule module;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable reload = this::reload;
    private final Runnable refreshSample = this::refreshSample;
    private final Runnable refreshLayout = this::refreshLayout;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        if (key == null || NavigationBottomInset.isGlobalPreference(key)
                || NavigationBottomInset.LANDSCAPE_SAMPLING.equals(key) || NavigationInsetRules.KEY.equals(key)) {
            main.removeCallbacks(reload);
            main.post(reload);
        }
    };
    private WeakReference<Object> navBar = new WeakReference<>(null);
    private WeakReference<View> sampledHandle = new WeakReference<>(null);
    private final Rect samplingBounds = new Rect();
    private final Rect nextBounds = new Rect();
    private final Rect windowBounds = new Rect();
    private final int[] location = new int[2];
    private int samplingRotation = Surface.ROTATION_0;
    private SharedPreferences prefs;
    private Field displayId, frame, mode, imeShowing, sampler, orientedBounds, requestedBounds, layoutsForRotation;
    private Field registeredBounds, lastMedianLuma, lumaThreshold;
    private Method reposition, registerSample;
    private NavigationBottomInset.Providers providers;
    private boolean enabled, windowRules, adjusted, landscapeSampling, imeVisible, customSampleRequested, failed;
    private int size;
    private NavigationInsetActivities activities;

    NativeNavigationInsets(NavigationFollowModule module) {
        this.module = module;
    }

    void install(ClassLoader loader) {
        var hooks = new ArrayList<HookHandle>();
        try {
            Class<?> bar;
            try {
                bar = Class.forName("com.android.systemui.navigationbar.views.NavigationBar", false, loader);
            } catch (ClassNotFoundException olderFirmware) {
                bar = Class.forName("com.android.systemui.navigationbar.NavigationBar", false, loader);
            }
            Method layout = method(bar, "getBarLayoutParams", WindowManager.LayoutParams.class, int.class);
            reposition = method(bar, "repositionNavigationBar", void.class, int.class);
            Method imeStatus = method(bar, "setImeWindowStatus", void.class,
                    int.class, int.class, int.class, boolean.class);
            displayId = field(bar, "mDisplayId");
            frame = field(bar, "mFrame");
            mode = field(bar, "mNavBarMode");
            imeShowing = field(bar, "mImeVisible");
            sampler = field(bar, "mRegionSamplingHelper");
            orientedBounds = field(bar, "mOrientedHandleSamplingRegion");
            Class<?> helper = sampler.getType();
            registerSample = method(helper, "updateSamplingListener", void.class);
            requestedBounds = field(helper, "mSamplingRequestBounds");
            try { lumaThreshold = NavigationFollowModule.field(helper, "mLumaThreshold", float.class); }
            catch (NoSuchFieldException unavailable) { /* Standard region sampling uses 0.5. */ }
            try {
                registeredBounds = NavigationFollowModule.field(helper, "mRegisteredSamplingBounds", Rect.class);
                lastMedianLuma = NavigationFollowModule.field(helper, "mLastMedianLuma", float.class);
            } catch (NoSuchFieldException unavailable) {
                // Older samplers can still use the local rectangle without resetting their luma history.
            }
            layoutsForRotation = field(WindowManager.LayoutParams.class, "paramsForRotation");
            providers = new NavigationBottomInset.Providers();
            if (displayId.getType() != int.class || mode.getType() != int.class || imeShowing.getType() != boolean.class
                    || !View.class.isAssignableFrom(frame.getType())
                    || orientedBounds.getType() != Rect.class || requestedBounds.getType() != Rect.class
                    || layoutsForRotation.getType() != WindowManager.LayoutParams[].class) {
                throw new NoSuchFieldException("Navigation window layout or sampling interface");
            }
            prefs = module.getRemotePreferences(NavigationFollowModule.GROUP);
            hooks.add(module.hook(layout).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Object result = chain.proceed();
                if (!failed && main.getLooper().isCurrentThread()
                        && result instanceof WindowManager.LayoutParams params) {
                    try { updateLayout(chain.getThisObject(), params); }
                    catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { fail(unavailable); }
                }
                return result;
            }));
            hooks.add(module.hook(imeStatus).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Object result = chain.proceed();
                Object owner = chain.getThisObject();
                if (enabled && !failed && owner == navBar.get() && main.getLooper().isCurrentThread()) {
                    try {
                        boolean visible = imeShowing.getBoolean(owner);
                        if (imeVisible != visible) {
                            imeVisible = visible;
                            if (mode.getInt(owner) == GESTURAL_MODE) {
                                main.removeCallbacks(refreshLayout);
                                main.post(refreshLayout);
                            }
                        }
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                        fail(unavailable);
                    }
                }
                return result;
            }));
            hooks.add(module.hook(registerSample).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                if (failed || !main.getLooper().isCurrentThread()
                        || !adjusted && !landscapeSampling && !customSampleRequested) return chain.proceed();
                Object owner = navBar.get();
                Object listener = chain.getThisObject();
                boolean local;
                Rect request;
                Rect registered;
                try {
                    boolean primarySampler = owner != null && sampler.get(owner) == listener;
                    View view = primarySampler ? sampledHandle.get() : null;
                    local = view != null && canSample(view) && !samplingBounds.isEmpty()
                            && view.getDisplay().getRotation() == samplingRotation;
                    request = primarySampler ? (Rect) requestedBounds.get(listener) : null;
                    registered = request != null && lastMedianLuma != null && (local || customSampleRequested)
                            ? (Rect) registeredBounds.get(listener) : null;
                } catch (IllegalAccessException unavailable) {
                    fail(unavailable);
                    return chain.proceed();
                }
                if (request == null) return chain.proceed();
                Rect stock = local ? new Rect(request) : null;
                Rect previous = registered == null ? null : new Rect(registered);
                customSampleRequested = local;
                if (local) request.set(samplingBounds);
                try {
                    Object result = chain.proceed();
                    // A native callback compares against the previous area's median. A fresh
                    // subscription must deliver its first sample even across a small light/dark difference.
                    if (registered != null && !registered.isEmpty() && !registered.equals(previous)) {
                        try { lastMedianLuma.setFloat(listener, -1f); }
                        catch (IllegalAccessException unavailable) { lastMedianLuma = null; }
                    }
                    return result;
                } finally {
                    if (stock != null) request.set(stock);
                }
            }));
            prefs.registerOnSharedPreferenceChangeListener(listener);
            try { activities = new NavigationInsetActivities(module, loader, main); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                module.log(Log.DEBUG, "COSNavigation", "Navigation inset Activity identity unavailable", unavailable);
            }
            reload();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            hooks.forEach(HookHandle::unhook);
            fail(unavailable);
        }
    }

    private void updateLayout(Object owner, WindowManager.LayoutParams params) throws ReflectiveOperationException {
        if (displayId.getInt(owner) != Display.DEFAULT_DISPLAY) return;
        if (navBar.get() != owner) {
            navBar = new WeakReference<>(owner);
            clearSample();
        }
        boolean changed = false;
        imeVisible = imeShowing.getBoolean(owner);
        Object anchor = frame.get(owner);
        if (activities != null && anchor instanceof View root) activities.attach(root);
        // WindowManager binds the window-type overrides when the navigation window is added.
        // Use the original provider during IME instead of changing its override contract at relayout.
        if (enabled && !imeVisible && mode.getInt(owner) == GESTURAL_MODE && anchor instanceof View view) {
            // WindowManager needs the stock source even if the global fallback is 0 dp.
            if (windowRules) changed = true;
            else if (size != NavigationInsetRules.SYSTEM) changed = applyGlobalInset(params, view);
        }
        if (!changed && adjusted) clearSample();
        if (adjusted != changed) {
            adjusted = changed;
            report();
        }
    }

    private boolean applyGlobalInset(WindowManager.LayoutParams params, View view) throws ReflectiveOperationException {
        float density = view.getResources().getDisplayMetrics().density;
        Object[] current = providers.replacement(params, size, density);
        var rotated = (WindowManager.LayoutParams[]) layoutsForRotation.get(params);
        if (rotated != null) {
            var replacements = new Object[rotated.length][];
            for (int i = 0; i < rotated.length; i++) {
                if (rotated[i] != null) replacements[i] = providers.replacement(rotated[i], size, density);
            }
            for (int i = 0; i < rotated.length; i++) {
                if (replacements[i] != null) providers.field.set(rotated[i], replacements[i]);
            }
        }
        if (current != null) providers.field.set(params, current);
        return current != null;
    }

    private void report() {
        if (!failed) DiagnosticReporter.report(POINT,
                windowRules || !enabled || size == NavigationInsetRules.SYSTEM ? DiagnosticPoint.State.INSTALLED
                : adjusted ? DiagnosticPoint.State.ACTIVE : DiagnosticPoint.State.WAITING);
    }

    private void reload() {
        if (failed) return;
        boolean nextEnabled;
        boolean nextLandscapeSampling;
        int nextSize;
        boolean useWindows;
        try {
            nextEnabled = prefs.getBoolean(NavigationBottomInset.ENABLED, false);
            nextLandscapeSampling = prefs.getBoolean(NavigationBottomInset.LANDSCAPE_SAMPLING, false);
            nextSize = NavigationBottomInset.globalDp(prefs.getAll());
            useWindows = NavigationInsetRules.from(prefs.getString(NavigationInsetRules.KEY, null)).usesWindowInsets();
        } catch (RuntimeException unavailable) {
            nextEnabled = false;
            nextLandscapeSampling = false;
            nextSize = 0;
            useWindows = false;
        }
        boolean changed = nextEnabled != enabled || useWindows != windowRules || nextSize != size && !useWindows;
        boolean samplingChanged = nextLandscapeSampling != landscapeSampling;
        enabled = nextEnabled;
        landscapeSampling = nextLandscapeSampling;
        size = nextSize;
        windowRules = useWindows;
        if (changed) requestRelayout();
        if (samplingChanged) {
            clearSample();
            Object owner = navBar.get();
            try {
                if (owner != null && frame.get(owner) instanceof View root) root.invalidate();
                View handle = module.renderedHandle();
                if (handle != null) handle.invalidate();
            } catch (IllegalAccessException unavailable) { fail(unavailable); }
        }
        report();
    }

    void foregroundChanged(String pkg) {
        if (!failed && activities != null) activities.foregroundChanged(pkg);
    }

    void observeTaskInfo(RunningTaskInfo info) throws ReflectiveOperationException {
        if (activities != null) activities.observeTaskInfo(info);
    }

    void keyguardChanged(boolean showing) {
        if (activities != null) activities.keyguardChanged(showing);
    }

    private void requestRelayout() {
        if (!main.hasCallbacks(refreshLayout)) main.post(refreshLayout);
    }

    private void refreshLayout() {
        if (failed) return;
        try { relayout(); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { fail(unavailable); }
    }

    private void relayout() throws ReflectiveOperationException {
        Object owner = navBar.get();
        if (owner != null && frame.get(owner) instanceof View view && view.isAttachedToWindow()
                && view.getDisplay() != null) reposition.invoke(owner, view.getDisplay().getRotation());
    }

    boolean canSample(View view) {
        Object owner = navBar.get();
        if (owner == null || failed || !useLocalSample(adjusted && enabled, landscapeSampling,
                view.getResources().getConfiguration().orientation)) return false;
        try {
            if (mode.getInt(owner) != GESTURAL_MODE || imeShowing.getBoolean(owner)
                    || view.getRootView() != frame.get(owner) || orientedBounds.get(owner) != null) return false;
        } catch (IllegalAccessException unavailable) {
            fail(unavailable);
            return false;
        }
        return view.isAttachedToWindow() && view.isShown()
                && view.getWidth() > 0 && view.getHeight() > 0
                && view.getDisplay() != null && view.getDisplay().getDisplayId() == Display.DEFAULT_DISPLAY
                && (view.getRootWindowInsets() == null || !view.getRootWindowInsets().isVisible(WindowInsets.Type.ime()))
                && module.isHandleSamplingStable(view);
    }

    static boolean useLocalSample(boolean insetAdjusted, boolean landscapeSampling, int orientation) {
        return insetAdjusted || landscapeSampling && orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    float lumaThreshold() {
        Object owner = navBar.get();
        if (failed || owner == null || lumaThreshold == null) return .5f;
        try {
            Object helper = sampler.get(owner);
            if (helper != null) {
                float value = lumaThreshold.getFloat(helper);
                if (value > 0 && value < 1) return value;
            }
        } catch (IllegalAccessException unavailable) { lumaThreshold = null; }
        return .5f;
    }

    void observeHandle(View view, NavigationAppearance.Shape shape) {
        try {
            Object owner = navBar.get();
            View root = view.getRootView();
            if (owner == null || root != frame.get(owner) || orientedBounds.get(owner) != null) return;
            root.getLocationOnScreen(location);
            windowBounds.set(location[0], location[1], location[0] + root.getWidth(), location[1] + root.getHeight());
            view.getLocationOnScreen(location);
            int rotation = view.getDisplay().getRotation();
            if (!NavigationBottomInset.handleBounds(nextBounds, location[0], location[1], view.getWidth(),
                    shape.top(), shape.bottom(), windowBounds)) {
                suspendSample(view);
                return;
            }
            if (customSampleRequested && sampledHandle.get() == view && rotation == samplingRotation
                    && nextBounds.equals(samplingBounds)) return;
            sampledHandle = new WeakReference<>(view);
            samplingRotation = rotation;
            samplingBounds.set(nextBounds);
            main.removeCallbacks(refreshSample);
            main.post(refreshSample);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            fail(unavailable);
        }
    }

    private void refreshSample() {
        Object owner = navBar.get();
        if (owner == null) return;
        try { registerSample.invoke(sampler.get(owner)); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { fail(unavailable); }
    }

    private void clearSample() {
        if (sampledHandle.get() == null && samplingBounds.isEmpty()) return;
        sampledHandle.clear();
        samplingBounds.setEmpty();
        main.removeCallbacks(refreshSample);
        main.post(refreshSample);
    }

    void suspendSample(View view) {
        if (sampledHandle.get() == view) clearSample();
    }

    private void fail(Throwable failure) {
        if (failed) return;
        boolean restore = adjusted;
        failed = true;
        adjusted = false;
        DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
        DiagnosticReporter.failure(POINT, failure);
        module.log(Log.WARN, "COSNavigation", "Navigation bottom inset interface unavailable", failure);
        if (restore) main.post(() -> {
            try { relayout(); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                DiagnosticReporter.failure(POINT, error);
            }
            clearSample();
        });
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

}
