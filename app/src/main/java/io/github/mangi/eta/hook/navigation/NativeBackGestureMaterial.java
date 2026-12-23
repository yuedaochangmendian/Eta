package io.github.mangi.eta.hook.navigation;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceControl;
import android.view.View;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Supplier;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;
import static io.github.mangi.eta.hook.navigation.BackGestureAppearance.BLUR;
import static io.github.mangi.eta.hook.navigation.BackGestureAppearance.HIDDEN;
import static io.github.mangi.eta.hook.navigation.BackGestureAppearance.SYSTEM;

/** Draws the ColorOS back indicator with the native Bézier mask and keeps its arrow and gesture logic. */
final class NativeBackGestureMaterial implements View.OnAttachStateChangeListener {
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_BACK_MATERIAL;
    private static final long LIVE_CAPTURE_INTERVAL_MS = 32;
    private final Constructor<?> blur, blurParams;
    private final Method getParams, getRadius, setParamRadius, setParams, setPath, refreshPath, remove, material;
    private final Method calculator, path, viewRoot, rootSurface, updateCapture;
    private final Field backdrop;
    private final Class<?> pathProvider;
    private final ScopedBlur scopedBlur;
    private final NativeBackGestureCompositorBlur compositorBlur;
    private NativeBackGestureGeometry geometry;
    private final WeakHashMap<View, Effect> effects = new WeakHashMap<>();
    private final Map<Drawable, SamplingOffset> samplingOffsets = Collections.synchronizedMap(new WeakHashMap<>());
    private final RectF bounds = new RectF();
    private final int[] inSurface = new int[2], onScreen = new int[2];
    private boolean observed, failed, scopedBlurFailed, liveUnavailable;

    private NativeBackGestureMaterial(ClassLoader loader, Class<?> view) throws ReflectiveOperationException {
        calculator = view.getDeclaredMethod("getBezierCalculator");
        calculator.setAccessible(true);
        path = method(calculator.getReturnType(), "getPath", Path.class);
        backdrop = field(view, "bezierPaint", Paint.class);
        Class<?> root = Class.forName("android.view.ViewRootImpl", false, loader);
        viewRoot = method(View.class, "getViewRootImpl", root);
        rootSurface = method(root, "getSurfaceControl", SurfaceControl.class);

        Class<?> drawable = Class.forName("com.oplus.posteffect.BlurDrawable", false, loader);
        Class<?> params = Class.forName("com.oplus.posteffect.BlurParam", false, loader);
        pathProvider = Class.forName("com.oplus.posteffect.path.BlurDrawablePathProvider", false, loader);
        blur = drawable.getConstructor(Context.class, SurfaceControl.class);
        blurParams = params.getConstructor(int.class, int.class);
        getParams = drawable.getMethod("getBlurParams");
        getRadius = params.getMethod("getBlurRadius");
        setParamRadius = params.getMethod("setBlurRadius", int.class);
        setParams = drawable.getMethod("setBlurParamsSync", params);
        setPath = drawable.getMethod("setPathProvider", pathProvider);
        refreshPath = drawable.getMethod("updatePath", boolean.class);
        remove = drawable.getMethod("removeBlurDrawable", boolean.class);
        Method factory;
        try {
            Class<?> provider = Class.forName("com.oplusos.systemui.common.util.QSBlurConfigProvider", false, loader);
            factory = method(provider, "getSepEmptyHolderBlurDrawable", drawable,
                    Context.class, SurfaceControl.class, float.class, boolean.class, Float.class, float.class);
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            factory = null;
        }
        material = factory;
        scopedBlur = ScopedBlur.find(loader, setParams.getDeclaringClass());
        compositorBlur = NativeBackGestureCompositorBlur.find(root);
        Method capture = null;
        try {
            Class<?> facade = Class.forName("com.oplus.posteffect.Blur", false, loader);
            Method candidate = method(facade, "updateCapture", void.class, Context.class, SurfaceControl.class);
            if (java.lang.reflect.Modifier.isStatic(candidate.getModifiers())) capture = candidate;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // Older firmware may expose the drawable without a live capture request.
        }
        updateCapture = capture;
    }

    static void install(NavigationFollowModule module, ClassLoader loader, Supplier<BackGestureAppearance> selection) {
        HookHandle resetHook = null, positionHook = null;
        try {
            Class<?> type = Class.forName(
                    "com.oplus.systemui.navigationbar.gesture.sidegesture.view.SideGestureNavView", false, loader);
            Method draw = method(type, "onDraw", void.class, Canvas.class);
            NativeBackGestureMaterial availableRenderer;
            try {
                availableRenderer = new NativeBackGestureMaterial(loader, type);
                positionHook = availableRenderer.installSamplingCoordinates(module);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                availableRenderer = null;
                module.log(Log.DEBUG, "COSNavigation", "Side back blur interface unavailable", unavailable);
            }
            var renderer = availableRenderer;
            if (renderer != null) {
                try {
                    renderer.geometry = NativeBackGestureGeometry.install(module, renderer.path, draw, selection);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                    DiagnosticReporter.failure(POINT, unavailable);
                    module.log(Log.DEBUG, "COSNavigation", "Side back gesture geometry hook unavailable", unavailable);
                }
                try {
                    Method reset = method(type, "resetState", void.class);
                    resetHook = module.hook(reset).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                        View host = (View) chain.getThisObject();
                        renderer.release(host);
                        Object result = chain.proceed();
                        if (renderer.geometry != null) renderer.geometry.reset(renderer.calculator.invoke(host));
                        return result;
                    });
                } catch (NoSuchMethodException unavailable) {
                    // Empty masks and detached views release the effect as well.
                }
            }
            module.hook(draw).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                View view = (View) chain.getThisObject();
                BackGestureAppearance options = selection.get();
                if (options.mode() == HIDDEN) {
                    if (renderer != null) renderer.release(view);
                    return null;
                }
                if (renderer == null) return chain.proceed();
                NativeBackGestureGeometry.Pose previous = null;
                Paint paint = null;
                try {
                    Object bezier = renderer.calculator.invoke(view);
                    if (renderer.geometry != null) previous = renderer.geometry.enter(bezier, options);
                    paint = renderer.draw(view, (Canvas) chain.getArg(0), options, bezier);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                    renderer.release(view);
                    if (!renderer.failed) {
                        renderer.failed = true;
                        DiagnosticReporter.failure(POINT, unavailable);
                        DiagnosticReporter.report(POINT, DiagnosticPoint.State.PARTIAL);
                        module.log(Log.WARN, "COSNavigation", "Side back material unavailable", unavailable);
                    }
                }
                int alpha = paint == null ? 0 : paint.getAlpha();
                try {
                    if (paint != null) paint.setAlpha(options.tintAlpha(alpha));
                    return chain.proceed();
                } finally {
                    if (paint != null) paint.setAlpha(alpha);
                    if (renderer.geometry != null) renderer.geometry.exit(previous);
                }
            });
            DiagnosticReporter.report(POINT, renderer == null || renderer.material == null || renderer.scopedBlur == null
                    ? DiagnosticPoint.State.PARTIAL : DiagnosticPoint.State.INSTALLED);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            if (resetHook != null) resetHook.unhook();
            if (positionHook != null) positionHook.unhook();
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
            DiagnosticReporter.failure(POINT, unavailable);
            module.log(Log.DEBUG, "COSNavigation", "Side back material interface unavailable", unavailable);
        }
    }

    private HookHandle installSamplingCoordinates(NavigationFollowModule module) throws NoSuchMethodException {
        Class<?> base = refreshPath.getDeclaringClass();
        Method update = method(base, "access$updatePosition", void.class, base, Rect.class, long.class);
        for (Class<?> listener : base.getDeclaredClasses()) {
            try {
                module.deoptimize(method(listener, "positionChanged", void.class,
                        long.class, int.class, int.class, int.class, int.class));
            } catch (NoSuchMethodException ignored) { }
        }
        return module.hook(update).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object drawable = chain.getArg(0);
            SamplingOffset offset = samplingOffsets.get(drawable);
            if (offset == null) return chain.proceed();
            Rect position = (Rect) chain.getArg(1);
            Rect screen = screenPosition(position, offset.x, offset.y);
            return screen == position ? chain.proceed()
                    : chain.proceed(new Object[]{drawable, screen, chain.getArg(2)});
        });
    }

    static Rect screenPosition(Rect surface, int dx, int dy) {
        if (surface.isEmpty() || dx == 0 && dy == 0) return surface;
        Rect screen = new Rect(surface);
        screen.offset(dx, dy);
        return screen;
    }

    private Paint draw(View view, Canvas canvas, BackGestureAppearance options, Object bezier)
            throws ReflectiveOperationException {
        int mode = options.mode();
        if (failed || mode != BLUR && (mode != SYSTEM || material == null)
                || !canvas.isHardwareAccelerated() || !view.isShown()) {
            release(view);
            return null;
        }
        Path mask = geometry == null ? null : geometry.maskForDraw();
        if (mask == null) mask = (Path) path.invoke(bezier);
        mask.computeBounds(bounds, true);
        if (bounds.isEmpty()) {
            release(view);
            return null;
        }
        Object root = viewRoot.invoke(view);
        if (root == null || !(rootSurface.invoke(root) instanceof SurfaceControl surface) || !surface.isValid()) {
            release(view);
            return null;
        }
        boolean dark = (view.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        Effect effect = effects.get(view);
        if (effect == null || effect.surface != surface || !effect.options.equals(options) || effect.dark != dark) {
            release(view);
            effect = createEffect(view, surface, options, dark, mask);
            effects.put(view, effect);
            view.addOnAttachStateChangeListener(this);
        }
        if (effect.compositor != null && effect.compositor.draw(view, root, canvas, mask)) {
            if (!observed) {
                observed = true;
                DiagnosticReporter.report(POINT, DiagnosticPoint.State.ACTIVE);
            }
            return (Paint) backdrop.get(view);
        }
        int left = (int) Math.floor(bounds.left), top = (int) Math.floor(bounds.top);
        // The RenderNode reports coordinates in the overlay's surface, but the
        // ColorOS blur bitmap is indexed in display coordinates.
        view.getLocationInSurface(inSurface);
        view.getLocationOnScreen(onScreen);
        int dx = onScreen[0] - inSurface[0], dy = onScreen[1] - inSurface[1];
        SamplingOffset previous = samplingOffsets.get(effect.drawable);
        if (previous == null || previous.x != dx || previous.y != dy)
            samplingOffsets.put(effect.drawable, new SamplingOffset(dx, dy));
        // The native geometry setters invalidate synchronously. Ignore those
        // invalidations during onDraw and still redraw when a new buffer arrives.
        effect.callback.updatingGeometry = true;
        try {
            if (effect.usesStableBlurBounds()) {
                // Keep the blur texture mapped to a fixed rectangle in this edge window.
                // The gesture shape can move or grow independently of that texture.
                effect.drawable.setBounds(0, 0, view.getWidth(), view.getHeight());
            } else {
                synchronized (effect.mask) {
                    effect.mask.set(mask);
                    effect.mask.offset(-left, -top);
                }
                effect.drawable.setBounds(left, top, (int) Math.ceil(bounds.right), (int) Math.ceil(bounds.bottom));
                refreshPath.invoke(effect.drawable, false);
            }
        } finally {
            effect.callback.updatingGeometry = false;
        }
        if (effect.usesStableBlurBounds()) {
            int save = canvas.save();
            try {
                canvas.clipPath(mask);
                effect.drawable.draw(canvas);
            } finally {
                canvas.restoreToCount(save);
            }
        } else {
            effect.drawable.draw(canvas);
        }
        if (!observed && material != null && effect.scoped) {
            observed = true;
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.ACTIVE);
        }
        if (options.liveBackground() && !effect.scoped && !liveUnavailable) refreshBackground(view, effect);
        return (Paint) backdrop.get(view);
    }

    private void refreshBackground(View view, Effect effect) {
        try {
            if (updateCapture == null) throw new NoSuchMethodException("Side back live blur capture");
            long now = SystemClock.uptimeMillis();
            if (now >= effect.nextCaptureAt) {
                updateCapture.invoke(null, view.getContext(), effect.surface);
                effect.nextCaptureAt = now + LIVE_CAPTURE_INTERVAL_MS;
            }
            // A stationary finger produces no native redraws. Keep requesting frames
            // only while onDraw still sees the visible, non-empty gesture mask.
            if (effect.nextFrame == null) {
                effect.nextFrame = () -> {
                    effect.nextFrame = null;
                    view.invalidate();
                };
                view.postDelayed(effect.nextFrame, Math.max(1L, effect.nextCaptureAt - now));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            liveUnavailable = true;
            DiagnosticReporter.failure(POINT, unavailable);
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.PARTIAL);
        }
    }

    private Effect createEffect(View view, SurfaceControl surface, BackGestureAppearance options, boolean dark, Path mask)
            throws ReflectiveOperationException {
        Context context = view.getContext();
        Drawable drawable;
        Object params;
        int radius;
        if (options.mode() == SYSTEM) {
            drawable = (Drawable) material.invoke(null, context, surface, 0f, dark, null, 1f);
            // Use the radius and parameters carried by this firmware's material.
            params = getParams.invoke(drawable);
            radius = options.materialRadiusPx((int) getRadius.invoke(params));
            setParamRadius.invoke(params, radius);
            drawable.setAlpha(options.materialAlpha());
        } else {
            drawable = (Drawable) blur.newInstance(context, surface);
            radius = Math.round(options.blurRadiusDp() * context.getResources().getDisplayMetrics().density);
            // Same native parameter defaults as the ColorOS material factory.
            params = blurParams.newInstance(radius, 59);
        }
        boolean scoped = false;
        if (scopedBlur != null && !scopedBlurFailed) {
            try {
                scopedBlur.attach(context, drawable, options.liveBackground());
                scoped = true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                scopedBlurFailed = true;
                DiagnosticReporter.failure(POINT, unavailable);
                DiagnosticReporter.report(POINT, DiagnosticPoint.State.PARTIAL);
            }
        }
        // Assign the parameters before the first draw registers this drawable.
        setParams.invoke(drawable, params);
        NativeBackGestureCompositorBlur.Session compositor = options.mode() == BLUR && options.liveBackground()
                && compositorBlur != null ? compositorBlur.start(radius) : null;
        var effect = new Effect(surface, options, dark, drawable, new Path(mask), scoped,
                new GestureDrawableCallback(view), compositor);
        if (!effect.usesStableBlurBounds()) {
            Object provider = Proxy.newProxyInstance(pathProvider.getClassLoader(), new Class<?>[]{pathProvider},
                    (proxy, method, args) -> {
                        if ("getPath".equals(method.getName()) && args[1] instanceof Path target) {
                            synchronized (effect.mask) {
                                target.set(effect.mask);
                            }
                        }
                        return null;
                    });
            setPath.invoke(drawable, provider);
        }
        drawable.setCallback(effect.callback);
        DiagnosticReporter.detail(POINT, scoped ? DiagnosticPoint.State.ACTIVE : DiagnosticPoint.State.PARTIAL,
                "mode=" + options.mode() + ", radiusPx=" + radius + ", live=" + options.liveBackground()
                        + ", scopedBlur=" + scoped);
        return effect;
    }

    private void release(View view) {
        Effect effect = effects.remove(view);
        if (effect == null) return;
        if (effect.compositor != null) effect.compositor.close();
        if (effect.nextFrame != null) view.removeCallbacks(effect.nextFrame);
        effect.drawable.setCallback(null);
        Handler handler = view.getHandler();
        if (handler != null) handler.removeCallbacksAndMessages(effect.drawable);
        samplingOffsets.remove(effect.drawable);
        view.removeOnAttachStateChangeListener(this);
        try {
            remove.invoke(effect.drawable, false);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            effect.drawable.setVisible(false, false);
        }
    }

    @Override public void onViewAttachedToWindow(View view) { }
    @Override public void onViewDetachedFromWindow(View view) { release(view); }

    /** The shade can pause its blur connection. Give only our drawables their own connection. */
    private static final class ScopedBlur {
        // Use the faster ColorOS motion mode on this connection alone.
        private static final int STATIC = -1, MOTION_60 = 2;
        private final Constructor<?> managerConstructor, initializedLazyConstructor;
        private final Field lazyManager;
        private final Method getLazyValue, setFrequency;
        private Object manager, initializedManager;

        private ScopedBlur(ClassLoader loader, Class<?> continuous) throws ReflectiveOperationException {
            Class<?> managerType = Class.forName("com.oplus.posteffect.manager.BlurDrawableManager", false, loader);
            managerConstructor = managerType.getConstructor(Context.class);
            setFrequency = method(managerType, "setBlurFrequency", void.class, int.class);
            Class<?> lazy = Class.forName("kotlin.Lazy", false, loader);
            lazyManager = field(continuous, "blurDrawableManager$delegate", lazy);
            getLazyValue = lazy.getMethod("getValue");
            Class<?> initialized = Class.forName("kotlin.InitializedLazyImpl", false, loader).asSubclass(lazy);
            initializedLazyConstructor = initialized.getConstructor(Object.class);
        }

        static ScopedBlur find(ClassLoader loader, Class<?> continuous) {
            try {
                return new ScopedBlur(loader, continuous);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }

        void attach(Context context, Drawable drawable, boolean live) throws ReflectiveOperationException {
            if (initializedManager == null) {
                // Let ColorOS initialize its process-wide shader defaults normally.
                getLazyValue.invoke(lazyManager.get(drawable));
                manager = managerConstructor.newInstance(context.getApplicationContext());
                initializedManager = initializedLazyConstructor.newInstance(manager);
            }
            setFrequency.invoke(manager, live ? MOTION_60 : STATIC);
            lazyManager.set(drawable, initializedManager);
        }
    }

    private static final class GestureDrawableCallback implements Drawable.Callback {
        private final WeakReference<View> view;
        boolean updatingGeometry;

        GestureDrawableCallback(View view) {
            this.view = new WeakReference<>(view);
        }

        @Override public void invalidateDrawable(Drawable drawable) {
            View host = view.get();
            if (host != null && !updatingGeometry) host.postInvalidateOnAnimation();
        }

        @Override public void scheduleDrawable(Drawable drawable, Runnable task, long when) {
            View host = view.get();
            Handler handler = host == null ? null : host.getHandler();
            if (handler != null) handler.postAtTime(task, drawable, when);
        }

        @Override public void unscheduleDrawable(Drawable drawable, Runnable task) {
            View host = view.get();
            Handler handler = host == null ? null : host.getHandler();
            if (handler != null) handler.removeCallbacks(task, drawable);
        }
    }

    private static final class Effect {
        final SurfaceControl surface;
        final BackGestureAppearance options;
        final boolean dark;
        final Drawable drawable;
        final Path mask;
        final boolean scoped;
        final GestureDrawableCallback callback;
        final NativeBackGestureCompositorBlur.Session compositor;
        long nextCaptureAt;
        Runnable nextFrame;

        Effect(SurfaceControl surface, BackGestureAppearance options, boolean dark, Drawable drawable, Path mask,
               boolean scoped, GestureDrawableCallback callback, NativeBackGestureCompositorBlur.Session compositor) {
            this.surface = surface;
            this.options = options;
            this.dark = dark;
            this.drawable = drawable;
            this.mask = mask;
            this.scoped = scoped;
            this.callback = callback;
            this.compositor = compositor;
        }

        boolean usesStableBlurBounds() {
            return options.mode() == BLUR && options.liveBackground();
        }
    }
    private record SamplingOffset(int x, int y) { }
}
