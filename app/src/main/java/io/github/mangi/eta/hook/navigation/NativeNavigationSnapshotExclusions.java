package io.github.mangi.eta.hook.navigation;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

import android.graphics.Rect;
import android.os.Binder;
import android.os.Process;
import android.util.Log;
import android.view.SurfaceControl;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;

/** Excludes transition handle anchors from ColorOS task snapshots. */
final class NativeNavigationSnapshotExclusions {
    static final String ANCHOR = "COSGestureHandleCardEdge";
    private static final String TAG = "COSNavTransition";
    private static final int MAX_ANCHORS = 64;
    private static final String PROTOCOL_ACK = "ColorOS Enhance task snapshot exclusions v2";

    private final HashMap<Integer, SurfaceControl> anchors = new HashMap<>();
    private volatile int systemUiUid = -1;
    private boolean reportedCapture;
    private int ownerPid;

    static void install(NavigationFollowModule module, ClassLoader loader) {
        var installed = new ArrayList<HookHandle>();
        try {
            Class<?> task = Class.forName("com.android.server.wm.Task", false, loader);
            Class<?> extension = Class.forName("com.android.server.wm.AbsAppSnapshotControllerExtImpl", false, loader);
            Class<?> buffer = Class.forName("android.window.ScreenCaptureInternal$ScreenshotHardwareBuffer", false, loader);
            Class<?> organizer = Class.forName("com.android.server.wm.TaskOrganizerController", false, loader);
            Class<?> token = Class.forName("android.window.WindowContainerToken", false, loader);
            Class<?> appGlobals = Class.forName("android.app.AppGlobals", false, loader);
            Class<?> packageManager = Class.forName("android.content.pm.IPackageManager", false, loader);
            Class<?> activityTasks = Class.forName("com.android.server.wm.ActivityTaskManagerService", false, loader);
            Method getPackageManager = method(appGlobals, "getPackageManager", packageManager);
            Method getPackageUid = method(packageManager, "getPackageUid", int.class, String.class, long.class, int.class);
            Method enforce = method(activityTasks, "enforceTaskPermission", void.class, String.class);
            Method capture = method(extension, "captureLayersExcludingWithUid", buffer, task, SurfaceControl.class, Rect.class,
                    float.class, int.class, SurfaceControl[].class);
            Method exchange = method(organizer, "setExcludeLayersFromTaskSnapshot", void.class, token,
                    SurfaceControl[].class);
            Method layerId = method(SurfaceControl.class, "getLayerId", int.class);
            var taskId = NavigationFollowModule.field(task, "mTaskId", int.class);
            var copy = SurfaceControl.class.getConstructor(SurfaceControl.class, String.class);
            var state = new NativeNavigationSnapshotExclusions();
            installed.add(module.hook(capture).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                if (chain.getArg(0) == null) return chain.proceed();
                SurfaceControl[] excluded = (SurfaceControl[]) chain.getArg(5);
                SurfaceControl[] expanded = state.appendAnchors(excluded, copy);
                if (expanded == excluded) return chain.proceed();
                Object[] args = chain.getArgs().toArray();
                args[5] = expanded;
                try {
                    state.traceCapture(taskId.getInt(chain.getArg(0)), expanded.length - excluded.length);
                    return chain.proceed(args);
                } finally {
                    for (int i = excluded.length; i < expanded.length; i++) expanded[i].release();
                }
            }));
            installed.add(module.hook(exchange).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                // A null task and a leading null layer identify the module's messages.
                // Real task requests always continue through WindowManager's original setter.
                if (chain.getArg(0) != null || Binder.getCallingPid() == Process.myPid()
                        || !(chain.getArg(1) instanceof SurfaceControl[] layers)
                        || layers.length < 1 || layers.length > 3 || layers[0] != null
                        || layers.length == 3 && layers[2] != null
                        || !state.isSystemUi(getPackageManager, getPackageUid)) return chain.proceed();
                try {
                    enforce.invoke(null, "registerNavigationSnapshotExclusion");
                } catch (InvocationTargetException denied) {
                    throw denied.getCause();
                }
                if (layers.length == 1) throw new IllegalStateException(PROTOCOL_ACK);
                var layer = layers[1];
                if (layer == null || !layer.isValid()) return chain.proceed();
                boolean retained = false;
                try {
                    int id = (int) layerId.invoke(layer);
                    if (id >= 0) retained = state.update(Binder.getCallingPid(), id, layer, layers.length == 2);
                    if (Log.isLoggable(TAG, Log.DEBUG))
                        Log.d(TAG, "task snapshot anchor id=" + id + " register=" + (layers.length == 2)
                                + " retained=" + retained);
                } finally {
                    if (!retained) layer.release();
                }
                return null;
            }));
            Log.i(TAG, "task snapshot exclusions ready");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            installed.forEach(HookHandle::unhook);
            Log.w(TAG, "task snapshot exclusions unavailable", unavailable);
        }
    }

    private boolean isSystemUi(Method getPackageManager, Method getPackageUid) {
        int caller = Binder.getCallingUid();
        int uid = systemUiUid;
        if (uid < 0) {
            long identity = Binder.clearCallingIdentity();
            try {
                Object packageManager = getPackageManager.invoke(null);
                systemUiUid = uid = (int) getPackageUid.invoke(packageManager, "com.android.systemui", 0L, 0);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                Log.w(TAG, "task snapshot caller lookup failed", unavailable);
                return false;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        return caller == uid;
    }

    private synchronized void traceCapture(int taskId, int count) {
        if (!reportedCapture || Log.isLoggable(TAG, Log.DEBUG)) {
            Log.i(TAG, "task snapshot excluded transition anchors=" + count + " task=" + taskId);
            reportedCapture = true;
        }
    }

    private synchronized boolean update(int pid, int id, SurfaceControl layer, boolean add) {
        if (add && pid != ownerPid) {
            anchors.values().forEach(SurfaceControl::release);
            anchors.clear();
            ownerPid = pid;
        }
        if (pid != ownerPid) return false;
        if (add && anchors.size() >= MAX_ANCHORS && !anchors.containsKey(id)) return false;
        SurfaceControl previous = add ? anchors.put(id, layer) : anchors.remove(id);
        if (previous != null) previous.release();
        return add;
    }

    private synchronized SurfaceControl[] appendAnchors(SurfaceControl[] original, Constructor<SurfaceControl> copy) {
        if (original == null || anchors.isEmpty()) return original;
        int count = original.length;
        SurfaceControl[] result = Arrays.copyOf(original, count + anchors.size());
        try {
            for (SurfaceControl anchor : anchors.values()) {
                if (anchor.isValid()) result[count++] = copy.newInstance(anchor, ANCHOR);
            }
            return count == original.length ? original : Arrays.copyOf(result, count);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            for (int i = original.length; i < result.length; i++) {
                if (result[i] != null) result[i].release();
            }
            return original;
        }
    }

    static final class Client {
        private final ClassLoader loader;
        private volatile boolean unavailable;
        private volatile Endpoint endpoint;

        Client(ClassLoader loader) { this.loader = loader; }

        boolean register(SurfaceControl anchor) { return send(new SurfaceControl[]{null, anchor}); }

        void unregister(SurfaceControl anchor) { send(new SurfaceControl[]{null, anchor, null}); }

        private boolean send(SurfaceControl[] layers) {
            if (unavailable) return false;
            try {
                Endpoint target = endpoint;
                if (target == null) {
                    Class<?> organizer = Class.forName("android.window.WindowOrganizer", false, loader);
                    Class<?> windows = Class.forName("android.window.IWindowOrganizerController", false, loader);
                    Class<?> tasks = Class.forName("android.window.ITaskOrganizerController", false, loader);
                    Class<?> token = Class.forName("android.window.WindowContainerToken", false, loader);
                    Object controller = method(organizer, "getWindowOrganizerController", windows).invoke(null);
                    Object taskOrganizer = method(windows, "getTaskOrganizerController", tasks).invoke(controller);
                    target = new Endpoint(taskOrganizer, method(tasks, "setExcludeLayersFromTaskSnapshot", void.class,
                            token, SurfaceControl[].class));
                    try {
                        target.exchange.invoke(target.organizer, null, new SurfaceControl[]{null});
                        throw new IllegalStateException("Snapshot exclusion endpoint did not acknowledge");
                    } catch (InvocationTargetException response) {
                        if (!(response.getCause() instanceof IllegalStateException status)
                                || !PROTOCOL_ACK.equals(status.getMessage())) throw response;
                    }
                    endpoint = target;
                    Log.i(TAG, "task snapshot exclusion transport ready");
                }
                target.exchange.invoke(target.organizer, null, layers);
                return true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
                unavailable = true;
                Throwable cause = unsupported instanceof InvocationTargetException failure && failure.getCause() != null
                        ? failure.getCause() : unsupported;
                Log.w(TAG, "task snapshot exclusion transport unavailable", cause);
                return false;
            }
        }
    }

    private record Endpoint(Object organizer, Method exchange) {}
}
