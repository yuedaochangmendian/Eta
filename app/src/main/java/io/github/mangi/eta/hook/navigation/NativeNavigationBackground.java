package io.github.mangi.eta.hook.navigation;

import android.content.ContentResolver;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.ViewTreeObserver;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ForkJoinPool;

/** Draws the navigation bar's background independently of its handle and input region. */
final class NativeNavigationBackground {
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_BACKGROUND;
    private static final String KEY = NavigationFollowModule.TRANSPARENT_BACKGROUND;
    // QuickStepContract.NAV_BAR_MODE_GESTURAL.
    private static final int GESTURAL_MODE = 2;
    private final NavigationFollowModule module;
    private final Handler main = new Handler(Looper.getMainLooper());
    // Navigation views and their drawables are created, drawn and invalidated on the UI thread.
    private final WeakHashMap<Drawable, Owner> owners = new WeakHashMap<>();
    private final HashSet<Method> drawHooks = new HashSet<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        if (key == null || KEY.equals(key) || NavigationInsetRules.KEY.equals(key)
                || NavigationBottomInset.isGlobalPreference(key)) main.post(this::reload);
    };
    private final ContentObserver footerUpdates = new ContentObserver(main) {
        @Override public void onChange(boolean selfChange) { readFooter(); }
    };
    private SharedPreferences prefs;
    private NavigationInsetRules rules = NavigationInsetRules.from(null);
    private ContentResolver resolver;
    private NavigationFooterFill fill;
    private long readVersion;
    private int ruleVersion;
    private boolean enabled;
    private boolean observed;

    NativeNavigationBackground(NavigationFollowModule module) {
        this.module = module;
    }

    void install(ClassLoader loader) {
        var hooks = new ArrayList<HookHandle>();
        try {
            Class<?> transitions;
            try {
                transitions = Class.forName("com.android.systemui.navigationbar.views.NavigationBarTransitions",
                        false, loader);
            } catch (ClassNotFoundException olderFirmware) {
                transitions = Class.forName("com.android.systemui.navigationbar.NavigationBarTransitions",
                        false, loader);
            }
            Field background = transitions.getSuperclass().getDeclaredField("mBarBackground");
            if (!Drawable.class.isAssignableFrom(background.getType())) throw new NoSuchFieldException("mBarBackground");
            background.setAccessible(true);
            Field mode = NavigationFollowModule.field(transitions, "mNavBarMode", int.class);
            Field navigationView = transitions.getDeclaredField("mView");
            navigationView.setAccessible(true);
            Class<?> view = navigationView.getType();
            if (!View.class.isAssignableFrom(view)) throw new NoSuchFieldException("mView");
            Method setMode;
            try {
                setMode = NavigationFollowModule.method(view, "setNavBarMode", void.class, int.class, boolean.class);
            } catch (NoSuchMethodException olderFirmware) {
                setMode = NavigationFollowModule.method(view, "setNavBarMode", void.class, int.class);
            }
            prefs = module.getRemotePreferences(NavigationFollowModule.GROUP);
            for (var constructor : transitions.getDeclaredConstructors()) {
                hooks.add(module.hook(constructor).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    bind(chain.getThisObject(), background, mode, navigationView);
                    return result;
                }));
            }
            hooks.add(module.hook(setMode).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                Drawable drawable = ((View) chain.getThisObject()).getBackground();
                Owner owner = owners.get(drawable);
                if (owner != null) owner.requestFrame();
                if (enabled && owners.containsKey(drawable)) {
                    observed = false;
                    DiagnosticReporter.report(POINT, DiagnosticPoint.State.WAITING);
                    drawable.invalidateSelf();
                }
                return result;
            }));
            prefs.registerOnSharedPreferenceChangeListener(listener);
            main.post(this::reload);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            hooks.forEach(HookHandle::unhook);
            reportUnavailable(unavailable);
        }
    }

    private void bind(Object transitions, Field background, Field mode, Field navigationView) {
        try {
            if (!(background.get(transitions) instanceof Drawable drawable)
                    || !(navigationView.get(transitions) instanceof View view)) return;
            Method draw = drawable.getClass().getMethod("draw", Canvas.class);
            if (draw.getReturnType() != void.class || Modifier.isAbstract(draw.getModifiers())
                    || draw.getDeclaringClass() == Drawable.class) throw new NoSuchMethodException("navigation background draw");
            if (!drawHooks.contains(draw)) {
                module.hook(draw).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if (!main.getLooper().isCurrentThread()) return chain.proceed();
                    Owner owner = owners.get(chain.getThisObject());
                    if (owner == null || !owner.gestural() || !enabled && owner.applied == null)
                        return chain.proceed();
                    if (enabled && !observed) {
                        observed = true;
                        DiagnosticReporter.report(POINT, DiagnosticPoint.State.ACTIVE);
                    }
                    Canvas canvas = (Canvas) chain.getArg(0);
                    int save = canvas.save();
                    Object result;
                    try {
                        // The clipped draw still advances the native solid and gradient animations.
                        if (enabled) canvas.clipRect(0, 0, 0, 0);
                        else canvas.clipOutRect(owner.band);
                        result = chain.proceed();
                    } finally {
                        canvas.restoreToCount(save);
                    }
                    if (owner.applied != null)
                        canvas.drawRect(owner.band, owner.paint);
                    return result;
                });
                drawHooks.add(draw);
            }
            Owner owner = new Owner(transitions, drawable, view, mode);
            Owner old = owners.put(drawable, owner);
            if (old != null) old.close();
            view.addOnAttachStateChangeListener(owner);
            owner.watch();
            connect();
            DiagnosticReporter.report(POINT, enabled ? DiagnosticPoint.State.WAITING : DiagnosticPoint.State.INSTALLED);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            reportUnavailable(unavailable);
        }
    }

    private void reload() {
        boolean next = false;
        int nextDp = 0;
        var nextRules = NavigationInsetRules.from(null);
        try {
            next = prefs.getBoolean(KEY, false);
            if (prefs.getBoolean(NavigationBottomInset.ENABLED, false)) {
                nextRules = NavigationInsetRules.from(prefs.getString(NavigationInsetRules.KEY, null));
                nextDp = NavigationBottomInset.globalDp(prefs.getAll());
            }
        } catch (RuntimeException unavailable) {
            DiagnosticReporter.failure(POINT, unavailable);
        }
        boolean changed = enabled != next;
        int nextVersion = NavigationFooterFill.ruleVersion(nextRules, nextDp);
        boolean updatedRules = !rules.equals(nextRules) || nextVersion != ruleVersion;
        if (!changed && !updatedRules) return;
        enabled = next;
        rules = nextRules;
        ruleVersion = nextVersion;
        if (updatedRules) {
            for (Owner owner : owners.values()) owner.watch();
            connect();
            readFooter();
            module.refreshFooterTracking();
        }
        if (changed && !owners.isEmpty()) {
            observed = false;
            DiagnosticReporter.report(POINT, enabled ? DiagnosticPoint.State.WAITING : DiagnosticPoint.State.INSTALLED);
            new ArrayList<>(owners.keySet()).forEach(Drawable::invalidateSelf);
        }
    }

    private void connect() {
        if (!rules.hasFooterFills()) {
            if (resolver != null) resolver.unregisterContentObserver(footerUpdates);
            resolver = null;
            ++readVersion;
            fill = null;
            return;
        }
        if (resolver != null) return;
        for (Owner owner : owners.values()) {
            View view = owner.view.get();
            if (view == null || !view.isAttachedToWindow() || view.getDisplay() == null
                    || view.getDisplay().getDisplayId() != Display.DEFAULT_DISPLAY) continue;
            try {
                var candidate = view.getContext().getContentResolver();
                candidate.registerContentObserver(NavigationInsetMarkerProvider.FOOTER_FILL, false, footerUpdates);
                resolver = candidate;
                readFooter();
            } catch (RuntimeException unavailable) {
                module.log(Log.DEBUG, "COSNavigation", "Navigation footer sample observer unavailable", unavailable);
            }
            return;
        }
    }

    private void readFooter() {
        ContentResolver source = resolver;
        if (source == null) return;
        long version = ++readVersion;
        ForkJoinPool.commonPool().execute(() -> {
            NavigationFooterFill result = null;
            try {
                result = NavigationFooterFill.read(source.call(NavigationInsetMarkerProvider.URI,
                        "footer_fill", null, null));
            } catch (RuntimeException unavailable) { /* Keep the native background. */ }
            NavigationFooterFill reply = result;
            main.post(() -> {
                if (version != readVersion || Objects.equals(fill, reply)) return;
                fill = reply;
                for (Owner owner : owners.values()) owner.requestFrame();
            });
        });
    }

    boolean hasFooterRules() { return rules.hasFooterFills(); }

    boolean paintsFooter(View handle) {
        if (fill == null) return false;
        for (Owner owner : owners.values()) if (owner.applied != null && owner.handle.get() == handle
                && owner.gestural()) return true;
        return false;
    }

    float tone(View handle, NavigationAppearance.Shape shape) {
        for (Owner owner : owners.values()) {
            NavigationFooterFill sample = owner.applied;
            if (sample == null || owner.handle.get() != handle) continue;
            handle.getLocationOnScreen(owner.location);
            if (owner.location[1] + shape.top() < owner.screenBandTop
                    || owner.location[1] + shape.bottom() > owner.screenBottom) return Float.NaN;
            return sample.luma() >= module.footerLumaThreshold() ? 1f : 0f;
        }
        return Float.NaN;
    }

    private final class Owner implements View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        final WeakReference<Object> transitions;
        final WeakReference<Drawable> drawable;
        final WeakReference<View> view;
        final Field mode;
        final android.graphics.Paint paint = new android.graphics.Paint();
        final Point screen = new Point();
        final int[] location = new int[2];
        final Rect band = new Rect();
        WeakReference<View> handle = new WeakReference<>(null);
        ViewTreeObserver tree;
        NavigationFooterFill applied;
        int screenBandTop, screenBottom;

        Owner(Object transitions, Drawable drawable, View view, Field mode) {
            this.transitions = new WeakReference<>(transitions);
            this.drawable = new WeakReference<>(drawable);
            this.view = new WeakReference<>(view);
            this.mode = mode;
        }

        boolean gestural() {
            Object value = transitions.get();
            if (value == null) return false;
            try { return mode.getInt(value) == GESTURAL_MODE; }
            catch (IllegalAccessException unavailable) { return false; }
        }

        void watch() {
            View target = view.get();
            stopWatching();
            if (target != null && target.isAttachedToWindow() && rules.hasFooterFills()) {
                tree = target.getViewTreeObserver();
                tree.addOnPreDrawListener(this);
                requestFrame();
            }
        }

        void requestFrame() {
            Drawable background = drawable.get();
            if (background != null) background.invalidateSelf();
            View glyph = module.renderedHandle();
            if (glyph != null) glyph.invalidate();
        }

        @Override public boolean onPreDraw() {
            View target = view.get();
            View glyph = module.renderedHandle();
            Drawable background = drawable.get();
            NavigationFooterFill next = geometry(target, glyph, background) ? fill : null;
            if (!Objects.equals(next, applied) || (next != null && glyph != handle.get())) {
                applied = next;
                handle = new WeakReference<>(next == null ? null : glyph);
                if (next != null) paint.setColor(next.color());
                requestFrame();
            }
            return true;
        }

        @SuppressWarnings("deprecation")
        private boolean geometry(View target, View glyph, Drawable background) {
            var sample = fill;
            if (sample == null || sample.ruleVersion() != ruleVersion || !rules.fillsFooter(sample.activity())
                    || glyph == null || background == null
                    || target == null || !target.isShown() || background != target.getBackground()
                    || glyph.getRootView() != target.getRootView() || !gestural()
                    || target.getResources().getConfiguration().orientation != Configuration.ORIENTATION_PORTRAIT
                    || !module.ownsFooterFill(sample, glyph)) return false;
            Display display = target.getDisplay();
            if (display == null || display.getDisplayId() != Display.DEFAULT_DISPLAY
                    || display.getState() != Display.STATE_ON || display.getRotation() != sample.rotation()) return false;
            display.getRealSize(screen);
            target.getLocationOnScreen(location);
            Rect bounds = background.getBounds();
            if (screen.x != sample.width() || location[0] != 0 || location[1] + bounds.bottom != screen.y
                    || bounds.left != 0 || bounds.width() != screen.x || bounds.height() < sample.height()) return false;
            int top = bounds.bottom - sample.height();
            if (band.left != bounds.left || band.top != top || band.right != bounds.right || band.bottom != bounds.bottom) {
                band.set(bounds.left, top, bounds.right, bounds.bottom);
                requestFrame();
            }
            screenBottom = screen.y;
            screenBandTop = screen.y - sample.height();
            return true;
        }

        private void stopWatching() {
            if (tree != null && tree.isAlive()) tree.removeOnPreDrawListener(this);
            tree = null;
            if (applied != null) {
                applied = null;
                handle.clear();
                requestFrame();
            }
        }

        void close() {
            stopWatching();
            View target = view.get();
            if (target != null) target.removeOnAttachStateChangeListener(this);
        }

        @Override public void onViewAttachedToWindow(View view) { watch(); connect(); }
        @Override public void onViewDetachedFromWindow(View view) { stopWatching(); }
    }

    private void reportUnavailable(Throwable error) {
        DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
        DiagnosticReporter.failure(POINT, error);
        module.log(Log.WARN, "COSNavigation", "Navigation bar background interface unavailable", error);
    }
}
