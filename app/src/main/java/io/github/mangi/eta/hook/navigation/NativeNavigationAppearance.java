package io.github.mangi.eta.hook.navigation;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import io.github.libxposed.api.XposedInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

/** Changes the existing handle view in its native window, including during recents. */
final class NativeNavigationAppearance {
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_APPEARANCE;
    private static final long BRIGHTEN_MS = 140, DIM_MS = 240;
    private final NavigationFollowModule module;
    private SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<View, Handle> handles = new WeakHashMap<>();
    private final Paint paint = new Paint();
    private NavigationAppearance style = NavigationAppearance.from(Map.of());
    private Field portraitWidth, landscapeWidth;
    private Field handleHeight, handleBottom, handleRadius;
    private boolean observed, failed, opacityEvents, footerToneSupported;
    private final Runnable reload = this::reload;
    static final class Snapshot {
        final View view;
        final float tone;
        final boolean restingShape;
        Integer color;
        float renderedTone = Float.NaN;

        Snapshot(View view, float tone, boolean restingShape) {
            this.view = view;
            this.tone = tone;
            this.restingShape = restingShape;
        }
    }
    private static final ThreadLocal<Snapshot> snapshot = new ThreadLocal<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
        main.removeCallbacks(reload);
        main.post(reload);
    };
    private final class Handle {
        final NavigationAppearance.Width width = new NavigationAppearance.Width();
        final WeakReference<View> view;
        final Runnable idle = () -> fadeTo(0f);
        float darkIntensity = Float.NaN, activity = 1f;
        private float fadeTarget;
        ValueAnimator fade;
        boolean initialized, touching;

        Handle(View view) { this.view = new WeakReference<>(view); }

        void interact() {
            initialized = true;
            main.removeCallbacks(idle);
            fadeTo(1f);
            if (!touching) main.postDelayed(idle, style.idleDelayMillis());
        }

        void resetOpacity() {
            main.removeCallbacks(idle);
            if (fade != null) fade.cancel();
            fade = null;
            activity = 1f;
            touching = false;
            initialized = false;
        }

        private void fadeTo(float target) {
            View handle = view.get();
            if (handle == null || !handle.isAttachedToWindow()) {
                resetOpacity();
                return;
            }
            if (fade != null) {
                if (Float.compare(target, fadeTarget) == 0) return;
                fade.cancel();
                fade = null;
            }
            if (activity == target) return;
            if (!style.animateOpacity() || !ValueAnimator.areAnimatorsEnabled()
                    || style.idleOpacity() == style.activeOpacity()) {
                activity = target;
                handle.invalidate();
                return;
            }
            fade = ValueAnimator.ofFloat(activity, target);
            fadeTarget = target;
            fade.setDuration(target > activity ? BRIGHTEN_MS : DIM_MS);
            fade.addUpdateListener(frame -> {
                activity = (float) frame.getAnimatedValue();
                View current = view.get();
                if (current != null) current.invalidate();
                if (frame.getAnimatedFraction() >= 1f) fade = null;
            });
            fade.start();
        }
    }

    private record FeedbackPaint(Field intensity, Field idle, Field brightLight, Field brightDark,
                                 Field fadedLight, Field fadedDark) {
        private static final ArgbEvaluator ARGB = new ArgbEvaluator();
        static FeedbackPaint resolve(Class<?> type) {
            try {
                return new FeedbackPaint(NavigationFollowModule.field(type, "mLastIntensity", float.class),
                        NavigationFollowModule.field(type, "mLastFadedColorState", boolean.class),
                        NavigationFollowModule.field(type, "mBrightLightColor", int.class),
                        NavigationFollowModule.field(type, "mBrightDarkColor", int.class),
                        NavigationFollowModule.field(type, "mFadedLightColor", int.class),
                        NavigationFollowModule.field(type, "mFadedDarkColor", int.class));
            } catch (NoSuchFieldException unavailable) {
                return null;
            }
        }

        float nativeIntensity(View handle) throws IllegalAccessException {
            return PlatformMath.clamp(intensity.getFloat(handle), 0f, 1f);
        }

        int color(View handle, NavigationAppearance style, int stock, boolean active, float activity, float dark)
                throws IllegalAccessException {
            int bright = (Integer) ARGB.evaluate(dark, brightLight.getInt(handle), brightDark.getInt(handle));
            if (active) return style.activeColor(bright, dark);
            if (Float.isFinite(activity)) return style.opacityAt(bright, dark, activity);
            int faded = (Integer) ARGB.evaluate(dark, fadedLight.getInt(handle), fadedDark.getInt(handle));
            return style.opacityColor(stock, bright, faded, idle.getBoolean(handle), dark);
        }
    }

    NativeNavigationAppearance(NavigationFollowModule module) {
        this.module = module;
    }

    boolean canApplyFooterTone() { return !failed && footerToneSupported; }

    static Snapshot drawTransitionSnapshot(View view, Canvas canvas, float tone, boolean restingShape) {
        Snapshot previous = snapshot.get();
        var capture = new Snapshot(view, tone, restingShape);
        snapshot.set(capture);
        try {
            view.draw(canvas);
            return capture;
        } finally {
            if (previous == null) snapshot.remove();
            else snapshot.set(previous);
        }
    }

    boolean install(ClassLoader loader) {
        var hooks = new ArrayList<XposedInterface.HookHandle>();
        try {
            prefs = module.getRemotePreferences(NavigationFollowModule.GROUP);
            Class<?> handle = Class.forName("com.oplus.systemui.navigationbar.gesture.sidegesture.OplusNavigationHandle",
                    false, loader);
            try {
                portraitWidth = NavigationFollowModule.field(handle, "mPortraitWidth", int.class);
                landscapeWidth = NavigationFollowModule.field(handle, "mLandscapeWidth", int.class);
            } catch (NoSuchFieldException unavailable) { }
            Method layout = NavigationFollowModule.method(handle, "onLayout", void.class, boolean.class,
                    int.class, int.class, int.class, int.class);
            Method vertical = NavigationFollowModule.method(handle, "setVertical", void.class, boolean.class);
            Method setIntensity = NavigationFollowModule.method(handle, "setDarkIntensity", void.class, float.class);
            Method draw = NavigationFollowModule.method(handle, "onDraw", void.class, Canvas.class);
            Field height = NavigationFollowModule.field(handle, "mHeight", int.class);
            Field bottom = NavigationFollowModule.field(handle, "mHandleBottom", int.class);
            Field radius = NavigationFollowModule.field(handle, "mRadius", int.class);
            handleHeight = height;
            handleBottom = bottom;
            handleRadius = radius;
            Field press = NavigationFollowModule.field(handle, "longPressAnimProgress", float.class);
            Field growth = NavigationFollowModule.field(handle, "mAdditionalHeightForAnimation", float.class);
            Field nativePaint = NavigationFollowModule.field(handle, "mPaint", Paint.class);
            FeedbackPaint feedback = FeedbackPaint.resolve(handle);
            footerToneSupported = feedback != null;
            installOpacityEvents(handle, hooks);
            hooks.add(module.hook(layout).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Object result = chain.proceed();
                applyWidth((View) chain.getThisObject(), false);
                return result;
            }));
            hooks.add(module.hook(vertical).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Object result = chain.proceed();
                applyWidth((View) chain.getThisObject(), true);
                return result;
            }));
            hooks.add(module.hook(setIntensity).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Object result = chain.proceed();
                View view = (View) chain.getThisObject();
                if (Looper.myLooper() == main.getLooper()) {
                    var state = handles.computeIfAbsent(view, Handle::new);
                    float intensity = (float) chain.getArg(0);
                    module.observeHandleIntensity(view, intensity);
                    if (Float.compare(state.darkIntensity, intensity) != 0) {
                        state.darkIntensity = intensity;
                        if (!failed && style.enabled() && style.hasTint()) view.invalidate();
                    }
                }
                return result;
            }));
            hooks.add(module.hook(draw).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(chain -> {
                View view = (View) chain.getThisObject();
                Snapshot capture = snapshot.get();
                boolean snapshotDraw = capture != null && capture.view == view;
                boolean observePaint = !snapshotDraw && !failed && view.isShown() && main.getLooper().isCurrentThread();
                float nativeIntensity = Float.NaN;
                if (observePaint && feedback != null) {
                    try {
                        nativeIntensity = feedback.nativeIntensity(view);
                        module.observeHandleIntensity(view, nativeIntensity);
                    }
                    catch (IllegalAccessException error) { deferFailure(error); }
                }
                if (!snapshotDraw && !failed && main.getLooper().isCurrentThread()) {
                    if (!module.canSampleHandle(view)) module.suspendHandleSample(view);
                    else try {
                        int base = height.getInt(view);
                        if (base > 0 && press.getFloat(view) == 0f) {
                            var shape = style.shape(view.getWidth(), view.getHeight(), base, base,
                                    bottom.getInt(view), radius.getInt(view), view.getResources().getDisplayMetrics().density);
                            module.observeHandleBounds(view, shape);
                        }
                    } catch (IllegalAccessException error) { deferFailure(error); }
                }
                boolean active = snapshotDraw || module.hasActiveHandleAppearance(view);
                boolean activePaint = active && (feedback != null || style.opacityEnabled());
                boolean checkFooter = observePaint && canApplyFooterTone() && module.paintsFooter(view);
                if (!failed && (style.changesDrawing() || activePaint || checkFooter)
                        && view.getWidth() > 0 && view.getHeight() > 0) {
                    try {
                        int base = height.getInt(view);
                        float pressed = snapshotDraw && capture.restingShape
                                ? base : base + growth.getFloat(view) * press.getFloat(view);
                        if (base > 0 && Float.isFinite(pressed) && pressed > 0 && nativePaint.get(view) instanceof Paint stock) {
                            var shape = style.shape(view.getWidth(), view.getHeight(), base, pressed,
                                    bottom.getInt(view), radius.getInt(view), view.getResources().getDisplayMetrics().density);
                            float footerTone = checkFooter ? module.footerFillTone(view, shape) : Float.NaN;
                            if (!Float.isFinite(footerTone) && !style.changesDrawing() && !activePaint) {
                                Object result = chain.proceed();
                                module.observeRenderedHandleTone(view, nativeIntensity);
                                return result;
                            }
                            paint.set(stock);
                            Handle state = handles.get(view);
                            float activity = Float.NaN;
                            if (style.opacityEnabled() && opacityEvents && main.getLooper().isCurrentThread()) {
                                state = handles.computeIfAbsent(view, Handle::new);
                                if (!snapshotDraw && !state.initialized && view.isAttachedToWindow()) state.interact();
                                activity = state.activity;
                            }
                            boolean bright = active && (snapshotDraw || !Float.isFinite(activity)
                                    || module.holdsActiveHandleOpacity(view));
                            float intensity = state == null ? Float.NaN : state.darkIntensity;
                            if (snapshotDraw && Float.isFinite(capture.tone)) intensity = capture.tone;
                            float renderedIntensity = Float.isFinite(nativeIntensity) ? nativeIntensity : intensity;
                            int stockColor = stock.getColor();
                            if (Float.isFinite(footerTone)) {
                                int tinted = feedback.color(view, style, stockColor, bright, activity, footerTone);
                                int alpha = style.opacityEnabled() || active ? Color.alpha(tinted) : Color.alpha(stockColor);
                                if (style.opacityEnabled() && !active && !Float.isFinite(activity))
                                    alpha = Color.alpha(feedback.color(view, style, stockColor, false, activity, nativeIntensity));
                                paint.setColor((alpha << 24) | (tinted & 0x00ffffff));
                                renderedIntensity = footerTone;
                            } else if (activePaint) {
                                if (feedback == null) paint.setColor(bright ? style.activeColor(stockColor, intensity)
                                        : style.opacityAt(stockColor, intensity, activity));
                                else {
                                    float dark = feedback.nativeIntensity(view);
                                    if (!snapshotDraw) dark = module.handleToneIntensity(view, dark);
                                    else if (Float.isFinite(capture.tone)) dark = capture.tone;
                                    renderedIntensity = dark;
                                    paint.setColor(feedback.color(view, style, stockColor, bright, activity, dark));
                                }
                            } else if (style.opacityEnabled()) {
                                paint.setColor(feedback == null
                                        ? style.opacityAt(stockColor, intensity, Float.isFinite(activity) ? activity : 0f)
                                        : feedback.color(view, style, stockColor, false, activity, feedback.nativeIntensity(view)));
                            } else if (style.hasTint()) {
                                paint.setColor(style.color(stockColor, intensity));
                                renderedIntensity = intensity;
                            }
                            ((Canvas) chain.getArg(0)).drawRoundRect(0, shape.top(), view.getWidth(), shape.bottom(),
                                    shape.radius(), shape.radius(), paint);
                            if (snapshotDraw) {
                                capture.color = paint.getColor();
                                capture.renderedTone = renderedIntensity;
                            }
                            if (observePaint && paint.getAlpha() > 0)
                                module.observeRenderedHandleTone(view, renderedIntensity);
                            if (style.changesDrawing()) observe();
                            return null;
                        }
                    } catch (IllegalAccessException | RuntimeException | LinkageError error) { deferFailure(error); }
                }
                if (!failed && !observed && style.enabled() && view.isShown()) observe();
                Object result = chain.proceed();
                if (!failed && observePaint) module.observeRenderedHandleTone(view, nativeIntensity);
                return result;
            }));
            reload();
            prefs.registerOnSharedPreferenceChangeListener(listener);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            hooks.forEach(XposedInterface.HookHandle::unhook);
            failed = true;
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
            DiagnosticReporter.failure(POINT, error);
            module.log(Log.WARN, "COSNavigation", "Navigation appearance interface unavailable", error);
            return false;
        }
    }

    Rect restingPaintBounds(View view, Rect viewport) {
        if (failed || handleHeight == null || !handleHeight.getDeclaringClass().isInstance(view))
            return null;
        try {
            int height = handleHeight.getInt(view);
            if (height <= 0) return null;
            var shape = style.shape(view.getWidth(), view.getHeight(), height, height, handleBottom.getInt(view),
                    handleRadius.getInt(view), view.getResources().getDisplayMetrics().density);
            return new Rect(viewport.left, viewport.top + (int) Math.floor(shape.top()), viewport.right,
                    viewport.top + (int) Math.ceil(shape.bottom()));
        } catch (IllegalAccessException | RuntimeException unavailable) {
            return null;
        }
    }

    int transitionWidth(View view, boolean landscape) {
        Field width = landscape ? landscapeWidth : portraitWidth;
        if (!failed && width != null && width.getDeclaringClass().isInstance(view)) {
            try {
                int stock = width.getInt(view);
                if (stock > 0) return style.styledWidth(stock);
            } catch (IllegalAccessException unavailable) { }
        }
        return view.getWidth();
    }

    private void installOpacityEvents(Class<?> handle, ArrayList<XposedInterface.HookHandle> hooks) {
        try {
            Method brighten = NavigationFollowModule.method(handle, "postBrightColorTask", void.class);
            hooks.add(module.hook(brighten).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                onInteraction((View) chain.getThisObject(), -1);
                return result;
            }));
            opacityEvents = true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Native navigation brightness callback unavailable", unavailable);
        }
        try {
            Method touch = NavigationFollowModule.method(handle, "handleValidTouchEvent", void.class, MotionEvent.class);
            hooks.add(module.hook(touch).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                int action = ((MotionEvent) chain.getArg(0)).getActionMasked();
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_CANCEL)
                    onInteraction((View) chain.getThisObject(), action);
                return chain.proceed();
            }));
            opacityEvents = true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // Firmware without this gesture callback still reports its native brighten event.
        }
        try {
            Method detach = NavigationFollowModule.method(handle, "onDetachedFromWindow", void.class);
            hooks.add(module.hook(detach).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Handle state = handles.get((View) chain.getThisObject());
                if (state != null) state.resetOpacity();
                return chain.proceed();
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // The idle task also checks for a detached window before animating.
        }
    }

    void landed(View view) {
        if (failed || !style.opacityEnabled() || !opacityEvents || !view.isAttachedToWindow()) return;
        // The moving snapshot is already at the active endpoint. Continue it
        // without replaying a brighten animation from an old resting state.
        var handle = handles.computeIfAbsent(view, Handle::new);
        if (handle.fade != null) handle.fade.cancel();
        handle.fade = null;
        handle.activity = 1f;
        handle.interact();
        view.invalidate();
    }

    private void onInteraction(View view, int action) {
        if (!main.getLooper().isCurrentThread()) {
            main.post(() -> onInteraction(view, action));
            return;
        }
        if (failed || !style.opacityEnabled() || !view.isAttachedToWindow()) return;
        Handle handle = handles.computeIfAbsent(view, Handle::new);
        if (action >= 0) handle.touching = action == MotionEvent.ACTION_DOWN;
        handle.interact();
    }

    private void applyWidth(View view, boolean nativeLayout) {
        if (Looper.myLooper() != main.getLooper()) return;
        try {
            var params = view.getLayoutParams();
            if (params == null || params.width <= 0) return;
            var state = handles.computeIfAbsent(view, Handle::new);
            int next = state.width.update(params.width, nativeLayout, style);
            if (params.width != next) {
                params.width = next;
                view.setLayoutParams(params);
            }
        } catch (RuntimeException | LinkageError error) { deferFailure(error); }
    }

    private void reload() {
        if (failed) return;
        NavigationAppearance next;
        try { next = NavigationAppearance.from(prefs.getAll()); }
        catch (RuntimeException unavailable) { next = NavigationAppearance.from(Map.of()); }
        if (!style.equals(next)) {
            observed = false;
            if (style.opacityEnabled() != next.opacityEnabled() || style.idleDelayTenths() != next.idleDelayTenths()
                    || style.animateOpacity() != next.animateOpacity()) handles.values().forEach(Handle::resetOpacity);
            style = next;
            repaint();
        }
        DiagnosticReporter.report(POINT, style.opacityEnabled() && !opacityEvents ? DiagnosticPoint.State.PARTIAL
                : observed ? DiagnosticPoint.State.ACTIVE
                : style.enabled() || style.opacityEnabled() ? DiagnosticPoint.State.WAITING : DiagnosticPoint.State.INSTALLED);
    }

    private void repaint() {
        for (View view : new ArrayList<>(handles.keySet())) {
            applyWidth(view, false);
            view.invalidate();
        }
    }

    private void observe() {
        if (observed) return;
        observed = true;
        if (style.opacityEnabled() && !opacityEvents) {
            DiagnosticReporter.detail(POINT, DiagnosticPoint.State.PARTIAL, "OEM opacity timing fallback");
        } else DiagnosticReporter.report(POINT, DiagnosticPoint.State.ACTIVE);
    }

    private void deferFailure(Throwable error) {
        if (failed) return;
        failed = true;
        style = NavigationAppearance.from(Map.of());
        main.post(() -> {
            handles.values().forEach(Handle::resetOpacity);
            repaint();
        });
        DiagnosticReporter.report(POINT, DiagnosticPoint.State.FAILED);
        DiagnosticReporter.failure(POINT, error);
        module.log(Log.WARN, "COSNavigation", "Navigation appearance deferred to native behavior", error);
    }
}
