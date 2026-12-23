package io.github.mangi.eta.hook.navigation;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.SurfaceControl;
import android.view.WindowInsets;
import android.view.WindowManager;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/** Gives each app window its own navigation source without changing the display's navigation window. */
final class NativeNavigationWindowInsets {
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_WINDOW_INSET;
    private static final int FULLSCREEN = 1, GESTURAL = 2, MAX_CONTROL_WINDOWS = 64;
    private record ControlMarker(String pkg, String id) {}

    private record Settings(NavigationInsetRules rules, int globalDp) {
        static final Settings DISABLED = new Settings(NavigationInsetRules.from(null), 0);
        boolean active() { return rules.usesWindowInsets(); }
        boolean needsControls() {
            return rules.apps().values().stream().anyMatch(profile -> !profile.rules().isEmpty());
        }
    }

    private final NavigationFollowModule module;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener;
    private final Access nativeAccess;
    private final NavigationInsetMarkerClient controls;
    private final Map<IBinder, ControlMarker> markers = new WeakHashMap<>();
    private final Runnable reload = this::reload;
    private volatile Settings settings = Settings.DISABLED;
    private volatile Object defaultDisplay;
    private volatile boolean failed, metricsFailed, reportedActive;
    private FooterSampler footer;

    private NativeNavigationWindowInsets(NavigationFollowModule module, ClassLoader loader)
            throws ReflectiveOperationException {
        this.module = module;
        nativeAccess = new Access(loader);
        prefs = module.getRemotePreferences(NavigationFollowModule.GROUP);
        controls = new NavigationInsetMarkerClient(main, accessibilityToken(loader), this::controlChanged);
        listener = (preferences, key) -> {
            if (key == null || NavigationBottomInset.isGlobalPreference(key)
                    || NavigationInsetRules.KEY.equals(key)) {
                main.removeCallbacks(reload);
                main.post(reload);
            }
        };
    }

    static void install(NavigationFollowModule module, ClassLoader loader) {
        try {
            new NativeNavigationWindowInsets(module, loader).install(loader);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
            DiagnosticReporter.failure(POINT, unavailable);
            module.log(Log.WARN, "COSNavigation", "Window-specific navigation insets unavailable", unavailable);
        }
    }

    private void install(ClassLoader loader) {
        var hook = module.hook(nativeAccess.getInsetsState).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
            Object original = chain.proceed();
            if (failed || original == null || defaultDisplay != null && !settings.active()) return original;
            try {
                Object window = chain.getThisObject();
                Object display = nativeAccess.getDisplay.invoke(window);
                if (!useDisplay(display) || !settings.active()
                        || nativeAccess.frozenState.invoke(window) != null) return original;
                Object activity = nativeAccess.activity.get(window);
                if (activity == null || !nativeAccess.normalAppWindow(window)) return original;
                Object replacement = adjust(original, display, activity, window, false);
                if (replacement != original && !reportedActive) {
                    reportedActive = true;
                    DiagnosticReporter.report(POINT, DiagnosticPoint.State.ACTIVE);
                }
                return replacement;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                fail(unavailable);
                return original;
            }
        });
        try {
            prefs.registerOnSharedPreferenceChangeListener(listener);
        } catch (RuntimeException unavailable) {
            hook.unhook();
            throw unavailable;
        }
        installWindowMetrics();
        try { footer = new FooterSampler(loader); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Per-window navigation color fill unavailable", unavailable);
        }
        reload();
    }

    private void installWindowMetrics() {
        if (nativeAccess.getMetricsInsets == null) return;
        try {
            module.hook(nativeAccess.getMetricsInsets).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Object result = chain.proceed();
                Object activity = chain.getArg(0);
                if (failed || metricsFailed || !settings.active() || !nativeAccess.activityClass.isInstance(activity))
                    return result;
                try {
                    Object display = nativeAccess.getDisplay.invoke(activity);
                    if (useDisplay(display)) {
                        Object mainWindow = nativeAccess.findMainWindow == null ? null
                                : nativeAccess.findMainWindow.invoke(activity, false);
                        if (mainWindow == null || nativeAccess.frozenState.invoke(mainWindow) == null)
                            adjust(chain.getArg(1), display, activity, mainWindow, true);
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                    // Ordinary layout and insets delivery can still use the stock metrics.
                    metricsFailed = true;
                    module.log(Log.DEBUG, "COSNavigation", "Window metrics inset adjustment unavailable", unavailable);
                }
                return result;
            });
        } catch (RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Window metrics hook unavailable", unavailable);
        }
    }

    private boolean useDisplay(Object display) throws ReflectiveOperationException {
        if (display == null || (int) nativeAccess.getDisplayId.invoke(display) != Display.DEFAULT_DISPLAY) return false;
        if (defaultDisplay != display) {
            defaultDisplay = display;
            if (settings.needsControls()) main.post(this::watchControls);
            if (footer != null && settings.rules().hasFooterFills()) main.post(footer::request);
        }
        return true;
    }

    private Object adjust(Object original, Object display, Object activity, Object window, boolean owned)
            throws ReflectiveOperationException {
        Settings current = settings;
        if (!current.active() || (int) nativeAccess.windowingMode.invoke(activity) != FULLSCREEN
                || Boolean.TRUE.equals(nativeAccess.sizeCompat.invoke(activity))
                || !nativeAccess.gestural(display)) return original;
        var frame = nativeAccess.sources.displayFrame(original);
        if (!frame.equals(nativeAccess.bounds.invoke(activity))) return original;
        var component = (ComponentName) nativeAccess.component.get(activity);
        if (component == null) return original;
        String pkg = component.getPackageName();
        String marker = null;
        if (window != null) {
            synchronized (markers) {
                var match = markers.get(nativeAccess.windowToken.invoke(window));
                if (match != null && pkg.equals(match.pkg())) marker = match.id();
            }
        }
        int dp = current.rules().resolve(pkg, component, marker, current.globalDp());
        if (dp == NavigationInsetRules.SYSTEM) return original;
        var config = (Configuration) nativeAccess.configuration.invoke(activity);
        int densityDpi = config.densityDpi;
        if (densityDpi <= 0) densityDpi = ((DisplayMetrics) nativeAccess.displayMetrics.invoke(display)).densityDpi;
        return nativeAccess.sources.resize(original, frame, dp, densityDpi, owned);
    }

    private void reload() {
        if (failed) return;
        Settings next = Settings.DISABLED;
        try {
            Map<String, ?> values = new HashMap<>(prefs.getAll());
            var rules = NavigationInsetRules.from(values.get(NavigationInsetRules.KEY));
            if (Boolean.TRUE.equals(values.get(NavigationBottomInset.ENABLED)) && rules.usesWindowInsets())
                next = new Settings(rules, NavigationBottomInset.globalDp(values));
        } catch (RuntimeException unavailable) { /* Keep the stock window state. */ }
        Settings old = settings;
        if (!next.equals(old)) settings = next;
        watchControls();
        if (next.equals(old)) {
            if (!next.active()) DiagnosticReporter.report(POINT, DiagnosticPoint.State.INSTALLED);
            return;
        }
        reportedActive = false;
        DiagnosticReporter.report(POINT, next.active() ? DiagnosticPoint.State.WAITING : DiagnosticPoint.State.INSTALLED);
        refreshWindows(null);
        if (footer != null && (old.rules().hasFooterFills() || next.rules().hasFooterFills())) footer.request();
    }

    private void watchControls() {
        Object display = defaultDisplay;
        if (failed || display == null || !settings.needsControls()) {
            controls.watch(null);
            return;
        }
        try {
            Object service = nativeAccess.wmService.get(display);
            var context = (Context) nativeAccess.context.get(service);
            controls.watch(context.getContentResolver());
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Window control marker unavailable", unavailable);
        }
    }

    private void controlChanged(NavigationInsetMarkerClient.Match match) {
        boolean changed;
        IBinder target = match == null ? null : match.window();
        synchronized (markers) {
            if (match == null) {
                changed = !markers.isEmpty();
                markers.clear();
            } else if (match.id() == null) {
                changed = markers.remove(target) != null;
            } else {
                if (!markers.containsKey(target) && markers.size() >= MAX_CONTROL_WINDOWS) {
                    var entries = markers.keySet().iterator();
                    if (entries.hasNext()) markers.remove(entries.next());
                }
                var stored = new ControlMarker(match.pkg(), match.id());
                changed = !Objects.equals(markers.put(target, stored), stored);
            }
        }
        if (changed) refreshWindows(target);
    }

    private void refreshWindows(IBinder target) {
        Object display = defaultDisplay;
        if (display == null || failed) return;
        try {
            Object service = nativeAccess.wmService.get(display);
            synchronized (nativeAccess.globalLock.get(service)) {
                nativeAccess.forAllWindows.invoke(display, (Consumer<Object>) window -> {
                    try {
                        if ((target == null || target.equals(nativeAccess.windowToken.invoke(window)))
                                && nativeAccess.activity.get(window) != null && nativeAccess.normalAppWindow(window)
                                && Boolean.TRUE.equals(nativeAccess.readyForInsets.invoke(window))) {
                            nativeAccess.notifyInsets.invoke(window);
                        }
                    } catch (ReflectiveOperationException unavailable) {
                        throw new IllegalStateException(unavailable);
                    }
                }, true);
                nativeAccess.setLayoutNeeded.invoke(display);
                nativeAccess.requestTraversal.invoke(service);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            fail(unavailable);
        }
    }

    private void fail(Throwable unavailable) {
        if (failed) return;
        failed = true;
        DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
        DiagnosticReporter.failure(POINT, unavailable);
        main.post(this::watchControls);
        if (footer != null) main.post(footer::request);
        module.log(Log.WARN, "COSNavigation", "Window-specific navigation insets stopped", unavailable);
    }

    private static IntFunction<IBinder> accessibilityToken(ClassLoader loader) {
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager", false, loader);
            Class<?> accessibility = Class.forName("android.view.accessibility.IAccessibilityManager", false, loader);
            Class<?> stub = Class.forName(accessibility.getName() + "$Stub", false, loader);
            Method getService = method(serviceManager, "checkService", IBinder.class, String.class);
            Method asInterface = method(stub, "asInterface", accessibility, IBinder.class);
            Method token = method(accessibility, "getWindowToken", IBinder.class, int.class, int.class);
            return windowId -> {
                try {
                    Object binder = getService.invoke(null, Context.ACCESSIBILITY_SERVICE);
                    Object service = binder == null ? null : asInterface.invoke(null, binder);
                    return service == null ? null : (IBinder) token.invoke(service, windowId, 0);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return null; }
            };
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return windowId -> null;
        }
    }

    private static Method optional(Class<?> owner, String name, Class<?> result, Class<?>... parameters) {
        try { return method(owner, name, result, parameters); }
        catch (NoSuchMethodException unavailable) { return null; }
    }

    private final class FooterSampler {
        private static final int SAMPLE_WIDTH = 64;
        private static final long STOP = -1, WINDOW_RETRY_MS = 240;
        private static final int MAX_FOOTER_SURFACES = 12;
        private static final int STATUS_BAR_SUB_PANEL = 2017;
        private final Method topWindow, keyguard, imeWindow, rotation, inTransition, frame,
                visible, drawn, secure, surface, task;
        private final Method parent;
        private final Field focus, taskId, nativeFill, globalScale, surfaceInsets;
        private final NavigationLaunchFooterTone capture;
        private final NavigationFooterSurface surfaceDrawing;
        private final Map<Object, Painted> painted = new LinkedHashMap<>();
        private final Runnable refresh = this::refresh;
        private final Runnable windowChanged = this::request;
        private boolean running, requested;
        private long lastStarted;
        // These are only accessed by the single active sampling job.
        private Target previous;
        private final NavigationFooterFill.Samples samples = new NavigationFooterFill.Samples();
        private NavigationFooterFill published;
        private long lastPublish;
        private String lastReason;
        private boolean surfaceFailed;

        private record Target(Object window, Object activity, SurfaceControl surface, SurfaceControl parent,
                              ComponentName component, int task, Rect screen, Rect crop, Rect band,
                              int rotation, int ruleVersion) {
            NavigationFooterFill fill(int color) {
                return new NavigationFooterFill(component, task, rotation, screen.width(), band.height(), color, ruleVersion);
            }
        }

        private record Painted(Target target, SurfaceControl layer, NavigationFooterFill sample) { }

        FooterSampler(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> display = nativeAccess.getDisplay.getReturnType();
            Class<?> policy = nativeAccess.getDisplayPolicy.getReturnType();
            Class<?> window = nativeAccess.getInsetsState.getDeclaringClass();
            Class<?> container = nativeAccess.getDisplay.getDeclaringClass();
            Class<?> taskType = Class.forName("com.android.server.wm.Task", false, loader);
            focus = field(display, "mCurrentFocus", window);
            topWindow = method(policy, "getTopFullscreenOpaqueWindow", window);
            keyguard = method(policy, "isKeyguardShowing", boolean.class);
            imeWindow = method(display, "getImeWindow", window);
            rotation = method(display, "getRotation", int.class);
            inTransition = method(container, "inTransition", boolean.class);
            frame = method(window, "getFrame", Rect.class);
            visible = method(window, "isVisible", boolean.class);
            drawn = method(window, "isDrawn", boolean.class);
            secure = method(window, "isSecureLocked", boolean.class);
            surface = method(container, "getSurfaceControl", SurfaceControl.class);
            task = method(window, "getTask", taskType);
            taskId = field(taskType, "mTaskId", int.class);
            globalScale = field(window, "mGlobalScale", float.class);
            surfaceInsets = field(WindowManager.LayoutParams.class, "surfaceInsets", Rect.class);
            Field pickFill;
            try { pickFill = field(WindowManager.LayoutParams.class, "supportColorPickFill", boolean.class); }
            catch (NoSuchFieldException unavailable) { pickFill = null; }
            nativeFill = pickFill;
            capture = new NavigationLaunchFooterTone(loader);
            Method windowParent = null;
            NavigationFooterSurface drawing = null;
            try {
                windowParent = method(container, "getParent", container);
                drawing = new NavigationFooterSurface();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                module.log(Log.DEBUG, "COSNavigation", "App-owned navigation fill unavailable", unavailable);
            }
            parent = windowParent;
            surfaceDrawing = drawing;
            Method update = method(policy, "updateSystemBarAttributes", void.class);
            Field policyDisplay = optionalPolicyDisplay(policy, display);
            module.hook(update).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                if (!failed && settings.rules().hasFooterFills() && defaultDisplay != null
                        && (policyDisplay == null || policyDisplay.get(chain.getThisObject()) == defaultDisplay)
                        && !main.hasCallbacks(windowChanged))
                    main.post(windowChanged);
                return result;
            });
            if (surfaceDrawing != null) installSurfaceCleanup(window);
        }

        private void installSurfaceCleanup(Class<?> window) {
            try {
                Method remove = method(window, "removeImmediately", void.class);
                module.hook(remove).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object owner = chain.getThisObject();
                    Object lock = nativeAccess.globalLock.get(nativeAccess.wmService.get(owner));
                    synchronized (lock) { removePainted(owner); }
                    return chain.proceed();
                });
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                // The transaction still owns a child of the Activity surface, and stale records are bounded.
            }
        }

        private Field optionalPolicyDisplay(Class<?> policy, Class<?> display) {
            try { return field(policy, "mDisplayContent", display); }
            catch (NoSuchFieldException unavailable) { return null; }
        }

        void request() {
            main.removeCallbacks(refresh);
            refresh();
        }

        private void refresh() {
            if (running) { requested = true; return; }
            Object display = defaultDisplay;
            if (display == null) return;
            Settings selected = settings;
            long now = SystemClock.uptimeMillis();
            long next = lastStarted + NavigationFooterFill.Samples.CONFIRM_MS;
            if (now < next) { main.postAtTime(refresh, next); return; }
            lastStarted = now;
            running = true;
            ForkJoinPool.commonPool().execute(() -> {
                long delay = STOP;
                try { delay = sample(display, selected); }
                catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                    trace("native sampler unavailable");
                } finally {
                    long nextDelay = delay;
                    main.post(() -> {
                        running = false;
                        boolean immediate = requested || selected != settings;
                        requested = false;
                        main.removeCallbacks(refresh);
                        if (immediate) request();
                        else if (nextDelay != STOP) main.postDelayed(refresh, nextDelay);
                    });
                }
            });
        }

        private long sample(Object display, Settings expected) throws ReflectiveOperationException {
            Object service = nativeAccess.wmService.get(display);
            Context ctx = (Context) nativeAccess.context.get(service);
            Object lock = nativeAccess.globalLock.get(service);
            Target target;
            boolean watching;
            try {
                var power = ctx.getSystemService(PowerManager.class);
                boolean interactive = power != null && power.isInteractive();
                NavigationFooterFill overlay;
                NavigationFooterFill cached;
                synchronized (lock) {
                    if (expected != settings) return NavigationFooterFill.Samples.CONFIRM_MS;
                    Object policy = nativeAccess.getDisplayPolicy.invoke(display);
                    boolean allowed = interactive && !failed && expected.rules().hasFooterFills()
                            && nativeAccess.gestural(display) && !Boolean.TRUE.equals(keyguard.invoke(policy));
                    watching = interactive && matchesFocusedRule(display, expected);
                    target = allowed && watching ? target(display, expected) : null;
                    prunePainted(display, expected, allowed);
                    Object focused = focus.get(display);
                    if (focused != null && painted.containsKey(focused) && !inTransition(display, focused)
                            && (target == null || !target.equals(painted.get(focused).target())))
                        removePainted(focused);
                    overlay = allowed && target == null ? seedlingFill(display, policy, focused) : null;
                    Painted existing = target == null ? null : painted.get(target.window());
                    cached = existing != null && target.equals(existing.target()) ? existing.sample() : null;
                }
                if (overlay != null) {
                    // Focus belongs to the card, but the confirmed color belongs to the app under it.
                    publish(ctx, overlay);
                    return WINDOW_RETRY_MS;
                }
                if (!Objects.equals(previous, target)) {
                    previous = target;
                    if (cached == null) samples.reset(); else samples.resume(cached.color());
                    publish(ctx, cached);
                } else if (target == null) {
                    publish(ctx, null);
                }
                if (target == null) return watching ? WINDOW_RETRY_MS : STOP;
                int[] pixels = capture.readPixels(target.surface(), target.crop(), null, SAMPLE_WIDTH);
                Integer color = NavigationFooterFill.dominantColor(pixels);
                NavigationFooterFill.Samples.Next result;
                NavigationFooterFill ready;
                synchronized (lock) {
                    // The render readback cannot run with the WindowManager lock held.
                    if (!target.equals(target(display, expected))) {
                        previous = null;
                        samples.reset();
                        result = null;
                        ready = null;
                    } else {
                        result = samples.observe(pixels != null, color, SystemClock.uptimeMillis());
                        ready = result.color() == null ? null : target.fill(result.color());
                        if (ready == null) removePainted(target.window());
                        else paint(target, ready);
                    }
                }
                publish(ctx, ready);
                if (result == null) return NavigationFooterFill.Samples.CONFIRM_MS;
                if (ready == null) {
                    trace("focused footer sample unavailable");
                } else {
                    trace("focused footer fill ready, inset=" + target.band().height() + "px");
                }
                return result.delay();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                synchronized (lock) {
                    for (Object owner : new ArrayList<>(painted.keySet())) removePainted(owner);
                }
                samples.reset();
                publish(ctx, null);
                throw unavailable;
            }
        }

        private boolean inTransition(Object display, Object window) throws ReflectiveOperationException {
            return (boolean) inTransition.invoke(display) || (boolean) inTransition.invoke(window)
                    || nativeAccess.frozenState.invoke(window) != null;
        }

        private NavigationFooterFill seedlingFill(Object display, Object policy, Object focused)
                throws ReflectiveOperationException {
            if (focused == null) return null;
            var params = (WindowManager.LayoutParams) nativeAccess.attrs.get(focused);
            CharSequence title = params.getTitle();
            if (params.type != STATUS_BAR_SUB_PANEL || !"com.android.systemui".equals(params.packageName)
                    || title == null || !"SeedlingCard".contentEquals(title) || !(boolean) visible.invoke(focused)) return null;
            Object ime = imeWindow.invoke(display);
            if (ime != null && (boolean) visible.invoke(ime)) return null;
            Object underlying = topWindow.invoke(policy);
            if (underlying == null || underlying == focused) return null;
            Painted existing = painted.get(underlying);
            if (existing != null) return existing.sample().forSeedlingOverlay();
            if (previous != null && previous.window() == underlying && published != null
                    && validOwner(display, previous, settings))
                return published.forSeedlingOverlay();
            return null;
        }

        private void paint(Target target, NavigationFooterFill sample) {
            if (surfaceDrawing == null || surfaceFailed || target.parent() == null) return;
            Object window = target.window();
            Painted existing = painted.get(window);
            try {
                if (existing != null && target.equals(existing.target()) && existing.layer().isValid()) {
                    if (sample.color() == existing.sample().color()) return;
                    surfaceDrawing.recolor(existing.layer(), sample.color());
                    painted.put(window, new Painted(target, existing.layer(), sample));
                } else {
                    removePainted(window);
                    if (painted.size() >= MAX_FOOTER_SURFACES)
                        removePainted(painted.keySet().iterator().next());
                    SurfaceControl layer = surfaceDrawing.create(target.parent(), target.surface(), target.band(),
                            sample.color());
                    painted.put(window, new Painted(target, layer, sample));
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                surfaceFailed = true;
                for (Object owner : new ArrayList<>(painted.keySet())) removePainted(owner);
                module.log(Log.DEBUG, "COSNavigation", "App-owned navigation fill stopped", unavailable);
            }
        }

        private void prunePainted(Object display, Settings expected, boolean allowed) throws ReflectiveOperationException {
            for (Object window : new ArrayList<>(painted.keySet())) {
                Painted entry = painted.get(window);
                if (!allowed || !entry.layer().isValid() || !validOwner(display, entry.target(), expected))
                    removePainted(window);
            }
        }

        private boolean validOwner(Object display, Target target, Settings expected) throws ReflectiveOperationException {
            Object window = target.window();
            Object activity = target.activity();
            SurfaceControl layer = (SurfaceControl) surface.invoke(window);
            var attrs = (WindowManager.LayoutParams) nativeAccess.attrs.get(window);
            Object owner = task.invoke(window);
            return target.ruleVersion() == NavigationFooterFill.ruleVersion(expected.rules(), expected.globalDp())
                    && expected.rules().fillsFooter(target.component()) && nativeAccess.getDisplay.invoke(window) == display
                    && nativeAccess.activity.get(window) == activity && nativeAccess.normalAppWindow(window)
                    && owner != null && taskId.getInt(owner) == target.task()
                    && layer == target.surface() && layer.isValid()
                    && (target.parent() == null || parent.invoke(window) == activity
                        && surface.invoke(activity) == target.parent() && target.parent().isValid())
                    && (attrs.flags & WindowManager.LayoutParams.FLAG_SECURE) == 0 && !(boolean) secure.invoke(window)
                    && (nativeFill == null || !nativeFill.getBoolean(attrs))
                    && globalScale.getFloat(window) == 1f && !(boolean) nativeAccess.sizeCompat.invoke(activity)
                    && (int) nativeAccess.windowingMode.invoke(activity) == FULLSCREEN
                    && (int) rotation.invoke(display) == target.rotation()
                    && target.screen().equals(nativeAccess.bounds.invoke(activity));
        }

        private void removePainted(Object window) {
            Painted removed = painted.remove(window);
            if (removed == null) return;
            try { NavigationFooterSurface.remove(removed.layer()); }
            catch (RuntimeException | LinkageError unavailable) {
                module.log(Log.DEBUG, "COSNavigation", "App-owned navigation fill cleanup unavailable", unavailable);
            }
        }

        private boolean matchesFocusedRule(Object display, Settings expected) throws IllegalAccessException {
            if (failed || expected != settings || !expected.rules().hasFooterFills()) return false;
            Object window = focus.get(display);
            Object activity = window == null ? null : nativeAccess.activity.get(window);
            return activity != null && expected.rules().fillsFooter((ComponentName) nativeAccess.component.get(activity));
        }

        private Target target(Object display, Settings expected) throws ReflectiveOperationException {
            if (failed || expected != settings || !expected.rules().hasFooterFills()
                    || !nativeAccess.gestural(display)) return null;
            Object window = focus.get(display);
            if (window == null) return null;
            Object activity = nativeAccess.activity.get(window);
            if (activity == null) return null;
            ComponentName component = (ComponentName) nativeAccess.component.get(activity);
            if (!expected.rules().fillsFooter(component)) return null;
            Object policy = nativeAccess.getDisplayPolicy.invoke(display);
            Object ime = imeWindow.invoke(display);
            if (Boolean.TRUE.equals(keyguard.invoke(policy)) || window != topWindow.invoke(policy)
                    || ime != null && Boolean.TRUE.equals(visible.invoke(ime))
                    || !nativeAccess.normalAppWindow(window) || !(boolean) drawn.invoke(window)
                    || !(boolean) visible.invoke(window) || (boolean) secure.invoke(window)
                    || inTransition(display, window)
                    || (int) nativeAccess.windowingMode.invoke(activity) != FULLSCREEN
                    || (boolean) nativeAccess.sizeCompat.invoke(activity) || globalScale.getFloat(window) != 1f) {
                trace("focused window fill deferred");
                return null;
            }
            var attrs = (WindowManager.LayoutParams) nativeAccess.attrs.get(window);
            var padding = (Rect) surfaceInsets.get(attrs);
            if ((attrs.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0 || padding == null
                    || (padding.left | padding.top | padding.right | padding.bottom) != 0) return null;
            if (nativeFill != null && nativeFill.getBoolean(attrs)) {
                trace("native color fill owns the window");
                return null;
            }
            var config = (Configuration) nativeAccess.configuration.invoke(activity);
            int displayRotation = (int) rotation.invoke(display);
            if (config.orientation != Configuration.ORIENTATION_PORTRAIT
                    || displayRotation != 0 && displayRotation != 2) return null;
            Object state = nativeAccess.getInsetsState.invoke(window, false);
            Rect screen = nativeAccess.sources.displayFrame(state);
            Rect activityBounds = (Rect) nativeAccess.bounds.invoke(activity);
            if (!screen.equals(activityBounds)) return null;
            Rect inset = nativeAccess.sources.visibleBottomInset(state, screen);
            if (inset == null) {
                trace("focused window has no visible bottom navigation inset");
                return null;
            }
            SurfaceControl layer = (SurfaceControl) surface.invoke(window);
            Object owner = task.invoke(window);
            if (layer == null || !layer.isValid() || owner == null) return null;
            int ownerId = taskId.getInt(owner);
            float density = ((DisplayMetrics) nativeAccess.displayMetrics.invoke(display)).density;
            Rect crop = NavigationFooterFill.sampleArea(screen, (Rect) frame.invoke(window), inset, density);
            Rect band = NavigationFooterFill.surfaceBand(activityBounds, screen, inset);
            if (crop == null || band == null || ownerId < 0) return null;
            SurfaceControl activitySurface = null;
            if (surfaceDrawing != null && !surfaceFailed && parent.invoke(window) == activity
                    && surface.invoke(activity) instanceof SurfaceControl candidate && candidate.isValid())
                activitySurface = candidate;
            return new Target(window, activity, layer, activitySurface, component, ownerId, new Rect(screen), crop, band, displayRotation,
                    NavigationFooterFill.ruleVersion(expected.rules(), expected.globalDp()));
        }

        private void publish(Context context, NavigationFooterFill fill) {
            long now = SystemClock.uptimeMillis();
            // Refresh the provider's in-memory entry if its process was recreated.
            if (Objects.equals(fill, published) && (fill == null || now - lastPublish < 3000)) return;
            NavigationInsetMarkerProvider.setFooter(context, fill);
            published = fill;
            lastPublish = now;
        }

        private void trace(String reason) {
            if (Log.isLoggable("COSNavigationFill", Log.DEBUG) && !reason.equals(lastReason)) {
                lastReason = reason;
                Log.d("COSNavigationFill", reason);
            }
        }
    }

    private static final class Access {
        private final Class<?> activityClass;
        private final Field activity, component, attrs, wmService, context, globalLock;
        private final Method getInsetsState, frozenState, getDisplay, getDisplayId, readyForInsets, notifyInsets;
        private final Method windowingMode, configuration, bounds, sizeCompat, windowToken, getDisplayPolicy, displayMetrics;
        private final Method hasSideGestures, getUserResources, forAllWindows, setLayoutNeeded, requestTraversal;
        private final Method getMetricsInsets, findMainWindow;
        private final WindowSources sources;
        private final int navModeId;

        Access(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> window = Class.forName("com.android.server.wm.WindowState", false, loader);
            Class<?> container = Class.forName("com.android.server.wm.WindowContainer", false, loader);
            Class<?> config = Class.forName("com.android.server.wm.ConfigurationContainer", false, loader);
            Class<?> token = Class.forName("com.android.server.wm.WindowToken", false, loader);
            Class<?> wm = Class.forName("com.android.server.wm.WindowManagerService", false, loader);
            Class<?> display = Class.forName("com.android.server.wm.DisplayContent", false, loader);
            Class<?> displayPolicy = Class.forName("com.android.server.wm.DisplayPolicy", false, loader);
            Class<?> insetsPolicy = Class.forName("com.android.server.wm.InsetsPolicy", false, loader);
            Class<?> state = Class.forName("android.view.InsetsState", false, loader);
            Class<?> source = Class.forName("android.view.InsetsSource", false, loader);
            activityClass = Class.forName("com.android.server.wm.ActivityRecord", false, loader);
            activity = field(window, "mActivityRecord", activityClass);
            attrs = field(window, "mAttrs", WindowManager.LayoutParams.class);
            component = field(activityClass, "mActivityComponent", ComponentName.class);
            wmService = field(container, "mWmService", wm);
            context = field(wm, "mContext", Context.class);
            globalLock = wm.getDeclaredField("mGlobalLock");
            globalLock.setAccessible(true);
            getInsetsState = method(window, "getInsetsState", state, boolean.class);
            frozenState = method(window, "getFrozenInsetsState", state);
            windowToken = method(window, "getWindowToken", IBinder.class);
            getDisplay = method(container, "getDisplayContent", display);
            getDisplayId = method(display, "getDisplayId", int.class);
            getDisplayPolicy = method(display, "getDisplayPolicy", displayPolicy);
            displayMetrics = method(display, "getDisplayMetrics", DisplayMetrics.class);
            hasSideGestures = method(displayPolicy, "hasSideGestures", boolean.class);
            getUserResources = optional(displayPolicy, "getCurrentUserResources", Resources.class);
            navModeId = Resources.getSystem().getIdentifier("config_navBarInteractionMode", "integer", "android");
            windowingMode = method(config, "getWindowingMode", int.class);
            configuration = method(config, "getConfiguration", Configuration.class);
            bounds = method(config, "getBounds", Rect.class);
            sizeCompat = method(token, "hasSizeCompatBounds", boolean.class);
            readyForInsets = method(window, "isReadyToDispatchInsetsState", boolean.class);
            notifyInsets = method(window, "notifyInsetsChanged", void.class);
            forAllWindows = method(container, "forAllWindows", void.class, Consumer.class, boolean.class);
            setLayoutNeeded = method(display, "setLayoutNeeded", void.class);
            requestTraversal = method(wm, "requestTraversal", void.class);
            getMetricsInsets = optional(insetsPolicy, "getInsetsForWindowMetrics", void.class, token, state);
            findMainWindow = optional(activityClass, "findMainWindow", window, boolean.class);
            sources = new WindowSources(state, source);
        }

        boolean normalAppWindow(Object target) throws IllegalAccessException {
            int value = ((WindowManager.LayoutParams) attrs.get(target)).type;
            return value == WindowManager.LayoutParams.TYPE_BASE_APPLICATION || value == WindowManager.LayoutParams.TYPE_APPLICATION;
        }

        boolean gestural(Object display) throws ReflectiveOperationException {
            Object policy = getDisplayPolicy.invoke(display);
            if (policy == null || !Boolean.TRUE.equals(hasSideGestures.invoke(policy))) return false;
            if (navModeId == 0 || getUserResources == null) return true;
            var resources = (Resources) getUserResources.invoke(policy);
            return resources != null && resources.getInteger(navModeId) == GESTURAL;
        }
    }

    static final class WindowSources {
        private static final int NAV = WindowInsets.Type.navigationBars(), IME = WindowInsets.Type.ime();
        private final Method count, at, displayFrame, frame, type, visible, visibleFrame, boundingRects;
        private final Method addSource, setFrame, setVisibleFrame, setBoundingRects;
        private final Constructor<?> copyState, copySource;

        WindowSources(Class<?> state, Class<?> source) throws ReflectiveOperationException {
            copyState = state.getConstructor(state, boolean.class);
            copySource = source.getConstructor(source);
            count = method(state, "sourceSize", int.class);
            at = method(state, "sourceAt", source, int.class);
            displayFrame = method(state, "getDisplayFrame", Rect.class);
            addSource = method(state, "addSource", void.class, source);
            frame = method(source, "getFrame", Rect.class);
            type = method(source, "getType", int.class);
            visible = method(source, "isVisible", boolean.class);
            visibleFrame = method(source, "getVisibleFrame", Rect.class);
            setFrame = method(source, "setFrame", source, Rect.class);
            setVisibleFrame = method(source, "setVisibleFrame", source, Rect.class);
            boundingRects = optional(source, "getBoundingRects", Rect[].class);
            setBoundingRects = optional(source, "setBoundingRects", source, Rect[].class);
        }

        Rect displayFrame(Object state) throws ReflectiveOperationException {
            return (Rect) displayFrame.invoke(state);
        }

        Rect visibleBottomInset(Object state, Rect display) throws ReflectiveOperationException {
            Rect selected = null;
            for (int i = 0, size = (int) count.invoke(state); i < size; i++) {
                Object item = at.invoke(state, i);
                if (!(boolean) visible.invoke(item)) continue;
                int insetType = (int) type.invoke(item);
                if (insetType == IME) return null;
                if (insetType != NAV) continue;
                Rect bounds = (Rect) frame.invoke(item);
                if (!NavigationBottomInset.isBottomInset(bounds, display)) continue;
                if (selected != null) return null;
                selected = bounds;
            }
            return selected;
        }

        Object resize(Object state, Rect display, int dp, int densityDpi, boolean owned)
                throws ReflectiveOperationException {
            Object selected = null;
            int size = (int) count.invoke(state);
            for (int i = 0; i < size; i++) {
                Object item = at.invoke(state, i);
                int insetType = (int) type.invoke(item);
                if (insetType == IME && Boolean.TRUE.equals(visible.invoke(item))) return state;
                if (insetType != NAV || !NavigationBottomInset.isBottomInset((Rect) frame.invoke(item), display)) continue;
                if (selected != null) return state;
                selected = item;
            }
            if (selected == null) return state;
            var originalFrame = (Rect) frame.invoke(selected);
            Rect replacement = NavigationBottomInset.windowInsetFrame(originalFrame, display, dp, densityDpi);
            if (replacement == null) return state;
            Object item = copySource.newInstance(selected);
            setFrame.invoke(item, replacement);
            if (visibleFrame.invoke(selected) instanceof Rect originalVisible) {
                var clipped = new Rect(originalVisible);
                if (!clipped.intersect(replacement)) clipped.setEmpty();
                setVisibleFrame.invoke(item, clipped);
            }
            if (boundingRects != null && setBoundingRects != null) {
                var rects = (Rect[]) boundingRects.invoke(selected);
                if (rects != null) {
                    var clipped = new ArrayList<Rect>(rects.length);
                    for (Rect rect : rects) {
                        var bounds = new Rect(rect);
                        bounds.offset(0, originalFrame.top - replacement.top);
                        if (bounds.intersect(0, 0, replacement.width(), replacement.height())) clipped.add(bounds);
                    }
                    setBoundingRects.invoke(item, (Object) clipped.toArray(Rect[]::new));
                }
            }
            Object result = owned ? state : copyState.newInstance(state, false);
            addSource.invoke(result, item);
            return result;
        }
    }
}
