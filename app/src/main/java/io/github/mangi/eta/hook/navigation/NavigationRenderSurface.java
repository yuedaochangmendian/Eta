package io.github.mangi.eta.hook.navigation;

import android.util.Log;
import android.view.SurfaceControl;
import android.view.View;
import android.view.WindowManager;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Keeps the moving buffer out of ColorOS's screen-bottom navigation composition path. */
final class NavigationRenderSurface {
    private static final String DEFAULT_WINDOW = "NavigationBar_displayId_0";
    private static final String NATIVE_NAME = "VRI-" + DEFAULT_WINDOW;
    private static final String FOLLOW_NAME = "VRI-AppTransitionGestureHandle";
    private final NavigationFollowModule module;
    private final BooleanSupplier enabled;
    private final Field attributes;
    private final Method getView, destroySurface, forceRelayout;
    private final ThreadLocal<Boolean> rename = new ThreadLocal<>();
    private volatile BufferHost current;

    private record BufferHost(WeakReference<Object> root, boolean following) { }

    private NavigationRenderSurface(NavigationFollowModule module, Class<?> viewRoot, BooleanSupplier enabled)
            throws ReflectiveOperationException {
        this.module = module;
        this.enabled = enabled;
        attributes = field(viewRoot, "mWindowAttributes", WindowManager.LayoutParams.class);
        getView = method(viewRoot, "getView", View.class);
        destroySurface = method(viewRoot, "destroySurface", void.class);
        forceRelayout = method(viewRoot, "forceWmRelayout", void.class);
    }

    static NavigationRenderSurface install(NavigationFollowModule module, ClassLoader loader,
            ArrayList<HookHandle> hooks, BooleanSupplier enabled) {
        var installed = new ArrayList<HookHandle>();
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties", false, loader);
            Method getBoolean = method(properties, "getBoolean", boolean.class, String.class, boolean.class);
            if (!(boolean) getBoolean.invoke(null, "persist.oplus.systemui.navbar_pick_color", false)) return null;
            Class<?> viewRoot = Class.forName("android.view.ViewRootImpl", false, loader);
            Method create = method(viewRoot, "createSurfaceControl", SurfaceControl.class);
            Method name = method(SurfaceControl.Builder.class, "setName", SurfaceControl.Builder.class, String.class);
            var render = new NavigationRenderSurface(module, viewRoot, enabled);
            if (!module.deoptimize(create)) return null;
            installed.add(module.hook(name).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                if (Boolean.TRUE.equals(render.rename.get()) && NATIVE_NAME.equals(chain.getArg(0))) {
                    // Preserve the window title, type and input policy. Only the rendered buffer name changes.
                    return chain.proceed(new Object[]{FOLLOW_NAME});
                }
                return chain.proceed();
            }));
            installed.add(module.hook(create).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Object root = chain.getThisObject();
                if (!render.isNavigation(root)) return chain.proceed();
                boolean following = enabled.getAsBoolean();
                render.rename.set(following);
                try {
                    Object result = chain.proceed();
                    if (result instanceof SurfaceControl surface && surface.isValid()) {
                        render.current = new BufferHost(new WeakReference<>(root), following);
                    }
                    return result;
                } finally {
                    render.rename.remove();
                }
            }));
            hooks.addAll(installed);
            return render;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            installed.forEach(HookHandle::unhook);
            module.log(Log.DEBUG, "COSNavigation", "Navigation compositor interface unavailable", unavailable);
            return null;
        }
    }

    private boolean isNavigation(Object root) {
        try {
            var params = (WindowManager.LayoutParams) attributes.get(root);
            return DEFAULT_WINDOW.contentEquals(params.getTitle());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return false; }
    }

    void refresh() {
        BufferHost previous = current;
        if (previous == null || previous.following == enabled.getAsBoolean()) return;
        Object root = previous.root.get();
        if (root == null) return;
        try {
            if (getView.invoke(root) instanceof View view && view.isAttachedToWindow()) {
                view.post(() -> recreateIfChanged(previous, root, view));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            module.log(Log.WARN, "COSNavigation", "Could not schedule navigation buffer refresh", error);
        }
    }

    private void recreateIfChanged(BufferHost previous, Object root, View view) {
        if (current != previous || previous.following == enabled.getAsBoolean() || !view.isAttachedToWindow()) return;
        try {
            // The native relayout creates and registers a replacement buffer for the same window.
            destroySurface.invoke(root);
            forceRelayout.invoke(root);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            module.log(Log.WARN, "COSNavigation", "Could not refresh navigation buffer", error);
        }
    }
}
