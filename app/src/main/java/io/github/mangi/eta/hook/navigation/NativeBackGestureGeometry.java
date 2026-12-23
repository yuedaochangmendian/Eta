package io.github.mangi.eta.hook.navigation;

import android.graphics.Matrix;
import android.graphics.Path;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.reflect.Method;
import java.util.WeakHashMap;
import java.util.function.Supplier;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Publishes completed ColorOS gesture geometry before a blur callback can redraw the indicator. */
final class NativeBackGestureGeometry {
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_BACK_MATERIAL;
    private final WeakHashMap<Object, State> states = new WeakHashMap<>();
    private final ThreadLocal<Pose> replay = new ThreadLocal<>();
    private boolean reportedActive, reportedMismatch;

    static NativeBackGestureGeometry install(NavigationFollowModule module, Method path, Method draw,
                                             Supplier<BackGestureAppearance> options) throws ReflectiveOperationException {
        Class<?> calculator = path.getDeclaringClass();
        Method arrow = method(calculator, "getBackIconMatrix", Matrix.class);
        Method update = method(calculator, "updateView", void.class);
        module.deoptimize(draw); // onDraw can inline the Path and Matrix getters.
        var geometry = new NativeBackGestureGeometry();
        HookHandle pathHook = null, arrowHook = null;
        try {
            pathHook = module.hook(path).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Pose pose = geometry.replay.get();
                if (pose == null || pose.calculator != chain.getThisObject()) return chain.proceed();
                Object nativePath = chain.proceed();
                if (!geometry.reportedMismatch && nativePath != pose.frame.source) {
                    geometry.reportedMismatch = true;
                    DiagnosticReporter.detail(POINT, DiagnosticPoint.State.ACTIVE, "sideBackGeometry=heldCompletedPath");
                }
                return pose.frame.mask;
            });
            arrowHook = module.hook(arrow).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Pose pose = geometry.replay.get();
                return pose != null && pose.calculator == chain.getThisObject() ? pose.frame.arrow : chain.proceed();
            });
            module.hook(update).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (!applies(options.get())) return chain.proceed();
                Object target = chain.getThisObject();
                State state = geometry.state(target);
                synchronized (state) {
                    Object result = chain.proceed();
                    Path completePath = (Path) path.invoke(target);
                    state.frame = new Snapshot(completePath, (Matrix) arrow.invoke(target));
                    return result;
                }
            });
        } catch (RuntimeException | LinkageError unavailable) {
            if (pathHook != null) pathHook.unhook();
            if (arrowHook != null) arrowHook.unhook();
            throw unavailable;
        }
        return geometry;
    }

    private synchronized State state(Object calculator) {
        return states.computeIfAbsent(calculator, ignored -> new State());
    }

    private synchronized State knownState(Object calculator) {
        return states.get(calculator);
    }

    Pose enter(Object calculator, BackGestureAppearance options) {
        Pose previous = replay.get();
        State state = applies(options) ? knownState(calculator) : null;
        Snapshot frame = state == null ? null : state.frame;
        if (frame == null) replay.remove();
        else {
            replay.set(new Pose(calculator, frame));
            if (!reportedActive) {
                reportedActive = true;
                DiagnosticReporter.detail(POINT, DiagnosticPoint.State.ACTIVE, "sideBackGeometry=sharedFrame");
            }
        }
        return previous;
    }

    void exit(Pose previous) {
        if (previous == null) replay.remove();
        else replay.set(previous);
    }

    Path maskForDraw() {
        Pose pose = replay.get();
        return pose == null ? null : pose.frame.mask;
    }

    void reset(Object calculator) {
        State state = knownState(calculator);
        if (state != null) {
            synchronized (state) {
                state.frame = null;
            }
        }
    }

    private static boolean applies(BackGestureAppearance options) {
        return options.liveBackground()
                && (options.mode() == BackGestureAppearance.BLUR || options.mode() == BackGestureAppearance.SYSTEM);
    }

    private static final class State {
        volatile Snapshot frame;
    }

    record Snapshot(Path source, Path mask, Matrix arrow) {
        Snapshot(Path source, Matrix arrow) {
            this(source, new Path(source), new Matrix(arrow));
        }
    }

    record Pose(Object calculator, Snapshot frame) { }
}
