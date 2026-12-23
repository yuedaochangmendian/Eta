package io.github.mangi.eta.hook.navigation;

import android.app.ActivityManager.RunningTaskInfo;
import android.content.SharedPreferences;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceControl;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;
import static io.github.mangi.eta.hook.navigation.NavigationTransitionMotion.Kind;

/** Moves a transition-owned navigation layer in the same transaction as the app's crop. */
final class NavigationCardCrop {
    private static final String KEY = "io.github.howard_tse.colorosenhance.navigation.crop";
    private static final String NAV_APPEARANCE = "topOpaqueSystemBarsAppearance";
    private static final String SURFACE_PREFIX = "Surface(name=";
    static final String RECENTS_CARRIER = "COSGestureHandleTransit";
    private static final long KEEP_ALIASES_MS = 30_000;
    private static final long TARGET_MATCH_MS = 850;
    private static final DiagnosticPoint LAUNCHER_POINT = DiagnosticPoint.NAVIGATION_LAUNCHER;
    private final NavigationFollowModule module;
    private final boolean launcher;
    private final Method layerId;
    private final Method layerName;
    private final Method setScale, setRelativeLayer;
    private static final String REDIRECT_SOURCE = "opening_redirect_source";
    private final SharedPreferences preferences;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final HashMap<Integer, Anchor> sources = new HashMap<>();
    private final HashMap<String, Anchor> namedSources = new HashMap<>();
    private final HashMap<Integer, Anchor> taskOwners = new HashMap<>();
    private final AnimationTargets openingTargets = new AnimationTargets();
    private final AnimationTargets returnTargets = new AnimationTargets();
    private final HashMap<Integer, PendingLeash> pendingLayers = new HashMap<>();
    private final ThreadLocal<HashMap<Integer, SurfaceControl>> recentsTargets = new ThreadLocal<>();
    private NavigationQuickSwitchPreview quickSwitchPreview;

    record Offset(float x, float y) { }
    private record Anchor(SurfaceControl layer, SurfaceControl flat, int width, int height, boolean owned,
                          int taskId, CardSize cardSize) { }

    private static final class AnimationTargets {
        final HashMap<Integer, Anchor> anchors = new HashMap<>();
        final HashMap<Integer, PendingLeash> leashes = new HashMap<>();
    }

    private static final class PendingLeash {
        WeakReference<SurfaceControl> surface;
        final int layer;
        boolean wrapper;
        float scaleX = Float.NaN, scaleY = Float.NaN;
        RectF crop;

        PendingLeash(SurfaceControl surface, int layer, boolean wrapper) {
            this.surface = new WeakReference<>(surface);
            this.layer = layer;
            this.wrapper = wrapper;
        }
    }

    record LauncherTarget(Constructor<?> constructor, Method toFrameworkTarget) {
        static LauncherTarget resolve(Class<?> runner, Class<?> target) throws NoSuchMethodException {
            Class<?> targetArray = target.arrayType();
            LauncherTarget match = null;
            for (Method entry : runner.getDeclaredMethods()) {
                Class<?>[] args = entry.getParameterTypes();
                if (entry.getReturnType() != void.class || Modifier.isStatic(entry.getModifiers())) continue;
                Class<?> wrapperArray;
                if (entry.getName().equals("onAnimationStart") && args.length >= 5 && args[0] == int.class
                        && args[1] == targetArray && args[2] == targetArray && args[3] == targetArray) {
                    wrapperArray = args[4];
                } else if (entry.getName().equals("startParallelOpenAnim") && args.length >= 2
                        && args[0] == targetArray) {
                    wrapperArray = args[1];
                } else continue;
                Class<?> wrapper = wrapperArray.getComponentType();
                if (wrapper == null || wrapper == target) continue;
                if (match != null && match.constructor.getDeclaringClass() == wrapper) continue;
                var candidate = inspect(wrapper, target);
                if (candidate == null) continue;
                if (match != null) throw new NoSuchMethodException("Ambiguous Launcher animation target wrapper");
                match = candidate;
            }
            if (match == null) throw new NoSuchMethodException("Launcher animation target wrapper");
            return match;
        }

        private static LauncherTarget inspect(Class<?> wrapper, Class<?> target) {
            if (Modifier.isAbstract(wrapper.getModifiers())) return null;
            Constructor<?> constructor;
            try {
                constructor = wrapper.getDeclaredConstructor(target, boolean.class, boolean.class,
                        SurfaceControl.Transaction.class);
            } catch (NoSuchMethodException unsupported) {
                return null;
            }
            Method converter = null;
            for (Method entry : wrapper.getDeclaredMethods()) {
                if (entry.getReturnType() != target || entry.getParameterCount() != 0
                        || Modifier.isStatic(entry.getModifiers()) || entry.isSynthetic()) continue;
                if (converter != null) return null;
                converter = entry;
            }
            if (converter == null) return null;
            converter.setAccessible(true);
            return new LauncherTarget(constructor, converter);
        }
    }

    private static final class CardSize {
        final boolean gesture;
        final Kind initialKind;
        final NavigationTransitionMotion motion;
        final NavigationTransitionEdge edge;
        Kind kind;
        float scale = 1f;
        float left, top, right, bottom;
        float overviewWidth;
        boolean openingFromOverview;
        long frameTime;
        NavigationTransitionMotion.Frame frame, continuation;
        CardSize reversingFrom;
        AppFrames appFrames;
        volatile int redirectSource = -1;

        CardSize(Kind kind, boolean gesture, NavigationTransitionMotion motion, int width, int height,
                 NavigationTransitionEdge edge) {
            this.gesture = gesture;
            initialKind = kind;
            this.motion = motion;
            this.edge = edge;
            this.kind = kind;
            right = width;
            bottom = height;
        }

        void changeKind(Kind next) {
            if (next == kind) return;
            kind = next;
            continuation = frame != null && frame.width() < 1f && frame.width() > 0f ? frame : null;
        }
    }

    private static final class AppFrames {
        final WeakReference<SurfaceControl.Transaction> start, finish;
        final Runnable firstCommit;
        final AtomicBoolean committed = new AtomicBoolean();
        WeakReference<SurfaceControl.Transaction> observing;

        AppFrames(SurfaceControl.Transaction start, SurfaceControl.Transaction finish, Runnable firstCommit) {
            this.start = new WeakReference<>(start);
            this.finish = new WeakReference<>(finish);
            this.firstCommit = firstCommit;
        }
    }

    static Offset offset(float left, float top, float right, float bottom, int width, int height) {
        if (!Float.isFinite(left) || !Float.isFinite(top) || !Float.isFinite(right) || !Float.isFinite(bottom)
                || right <= left || bottom <= top) return new Offset(0, 0);
        float availableLeft = PlatformMath.clamp(left, 0f, width);
        float availableRight = PlatformMath.clamp(right, availableLeft, width);
        return new Offset((availableLeft + availableRight - width) / 2f,
                PlatformMath.clamp(bottom, 0f, height) - height);
    }

    static final class Transport {
        final Class<?> change;
        final Field extras, display, taskExtras;
        final Method changes, mode, flags, task, leash, startBounds, activityType, windowingMode;

        Transport(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> info = Class.forName("android.window.TransitionInfo", false, loader);
            change = Class.forName(info.getName() + "$Change", false, loader);
            Class<?> taskInfo = Class.forName("android.app.TaskInfo", false, loader);
            extras = field(change, "mPriBundle", Bundle.class);
            taskExtras = optionalTaskExtras(taskInfo);
            changes = method(info, "getChanges", List.class);
            mode = method(change, "getMode", int.class);
            flags = method(change, "getFlags", int.class);
            task = method(change, "getTaskInfo", RunningTaskInfo.class);
            leash = method(change, "getLeash", SurfaceControl.class);
            startBounds = method(change, "getStartAbsBounds", Rect.class);
            display = field(taskInfo, "displayId", int.class);
            activityType = method(taskInfo, "getActivityType", int.class);
            windowingMode = method(taskInfo, "getWindowingMode", int.class);
        }

        Registration attach(Object target, SurfaceControl layer, Rect bounds) throws ReflectiveOperationException {
            return attach(target, layer, null, bounds, false, null, NavigationTransitionEdge.BOTTOM);
        }

        boolean canAttachRecents(Object target) throws IllegalAccessException {
            return extras.get(target) instanceof Bundle destination && !destination.containsKey(KEY);
        }

        SurfaceControl recentsLayer(Object target) throws IllegalAccessException {
            if (!(extras.get(target) instanceof Bundle destination)) return null;
            Bundle data = destination.getBundle(KEY);
            return data == null ? null : data.getParcelable("layer", SurfaceControl.class);
        }

        Registration attach(Object target, SurfaceControl layer, SurfaceControl flat, Rect bounds,
                            boolean remoteOpening, Kind kind, NavigationTransitionEdge edge)
                throws ReflectiveOperationException {
            if (bounds.isEmpty()) return null;
            Bundle destination = (Bundle) extras.get(target);
            // A parallel launch may transport only the task. Resolve both
            // destinations before publishing, so a failed lookup leaves no key.
            Bundle remote = remoteOpening ? taskExtras(taskExtras, task.invoke(target)) : null;
            if (destination == null && remote == null) return null;
            var carrier = new Bundle();
            carrier.putParcelable("layer", layer);
            carrier.putInt("width", bounds.width());
            carrier.putInt("height", bounds.height());
            carrier.putInt("edgeRotation", edge.degrees);
            if (kind != null) carrier.putString("motion", kind.name());
            if (flat != null) carrier.putParcelable("flat", flat);
            if (destination != null) destination.putBundle(KEY, carrier);
            if (remote != null) remote.putBundle(KEY, carrier);
            return new Registration(destination, remote, carrier);
        }

        Registration attachToRecents(Object info, SurfaceControl layer) throws ReflectiveOperationException {
            for (Object target : (List<?>) changes.invoke(info)) {
                int operation = (int) mode.invoke(target);
                Object source = task.invoke(target);
                if (source == null || operation != 2 && operation != 4 || display.getInt(source) != 0
                        || (int) activityType.invoke(source) != 1) continue;
                if ((int) windowingMode.invoke(source) == 1)
                    return attach(target, layer, (Rect) startBounds.invoke(target));
                return null;
            }
            return null;
        }
    }

    record Registration(Bundle destination, Bundle remote, Bundle carrier) {
        void clear() {
            if (destination != null && destination.getBundle(KEY) == carrier) destination.remove(KEY);
            if (remote != null && remote.getBundle(KEY) == carrier) remote.remove(KEY);
        }
    }

    private static Field optionalTaskExtras(Class<?> taskInfo) {
        try { return field(taskInfo, "mOplusExtraBundle", Bundle.class); }
        catch (NoSuchFieldException absent) { return null; }
    }

    private static Bundle taskExtras(Field field, Object task) throws IllegalAccessException {
        return field == null || task == null ? null : (Bundle) field.get(task);
    }

    static Boolean taskNavigationTone(Field extras, Object task) throws IllegalAccessException {
        Bundle data = taskExtras(extras, task);
        int appearance = data == null ? -1 : data.getInt(NAV_APPEARANCE, -1);
        return appearance < 0 ? null : NavigationAppearance.lightNavigationBackground(appearance);
    }

    private NavigationCardCrop(NavigationFollowModule module, boolean launcher) throws ReflectiveOperationException {
        this.module = module;
        this.launcher = launcher;
        layerId = method(SurfaceControl.class, "getLayerId", int.class);
        layerName = method(SurfaceControl.class, "getName", String.class);
        setScale = method(SurfaceControl.Transaction.class, "setScale", SurfaceControl.Transaction.class,
                SurfaceControl.class, float.class, float.class);
        Method relative;
        try {
            relative = method(SurfaceControl.Transaction.class, "setRelativeLayer", SurfaceControl.Transaction.class,
                    SurfaceControl.class, SurfaceControl.class, int.class);
        } catch (NoSuchMethodException unavailable) { relative = null; }
        setRelativeLayer = relative;
        preferences = module.getRemotePreferences(NavigationFollowModule.GROUP);
    }

    static NavigationCardCrop install(NavigationFollowModule module, ClassLoader loader,
            ArrayList<HookHandle> hooks, boolean launcher) {
        var installed = new ArrayList<HookHandle>();
        try {
            var geometry = new NavigationCardCrop(module, launcher);
            if (launcher) geometry.installRemoteRead(module, loader, installed);
            geometry.installTransactions(module, installed);
            geometry.installScale(module, installed);
            if (launcher) {
                geometry.quickSwitchPreview = NavigationQuickSwitchPreview.install(module, loader, installed);
                geometry.installFrameworkTargetAliases(module, loader, installed);
                geometry.installLauncherTargetAliases(module, loader, installed);
                geometry.installGestureTarget(module, loader, installed);
            } else geometry.installAppFrames(loader, installed);
            hooks.addAll(installed);
            if (launcher) {
                DiagnosticReporter.detail(LAUNCHER_POINT, DiagnosticPoint.State.READY, "TransitionInfo / SurfaceControl");
                Log.i(NativeNavigationLaunch.TRACE, "Launcher card crop hooks installed");
            }
            return geometry;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            installed.forEach(HookHandle::unhook);
            module.log(Log.DEBUG, "COSNavigation", "Animation crop interface unavailable", unavailable);
            return null;
        }
    }

    private void installRemoteRead(NavigationFollowModule module, ClassLoader loader, ArrayList<HookHandle> hooks)
            throws ReflectiveOperationException {
        var transport = new Transport(loader);
        hooks.add(module.hook(transport.change.getDeclaredConstructor(Parcel.class))
                .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!module.transitionOptimizationsEnabled()) return result;
            Object target = chain.getThisObject();
            Bundle extras = (Bundle) transport.extras.get(target);
            Bundle data = extras == null ? null : extras.getBundle(KEY);
            if (data == null) return result;
            SurfaceControl source = (SurfaceControl) transport.leash.invoke(target);
            var layer = data.getParcelable("layer", SurfaceControl.class);
            int width = data.getInt("width"), height = data.getInt("height");
            if (source == null || layer == null || !source.isValid() || !layer.isValid()
                    || width < 1 || height < 1) return result;
            var recents = recentsTargets.get();
            var task = (RunningTaskInfo) transport.task.invoke(target);
            int mode = (int) transport.mode.invoke(target);
            SurfaceControl outer = recents == null || task == null ? null : recents.get(task.taskId);
            int flags = (int) transport.flags.invoke(target);
            boolean opening = mode == 1 || mode == 3 || NativeNavigationLaunch.isAppResuming(mode, flags);
            boolean closing = mode == 2 || mode == 4;
            String name = (String) layerName.invoke(layer);
            boolean recentsCarrier = closing && (outer != null || name != null && name.startsWith(RECENTS_CARRIER));
            boolean preview = NativeNavigationLaunch.isBackPreviewSource(mode, flags);
            int taskId = task != null && (opening || closing || preview) ? task.taskId : -1;
            var flat = data.getParcelable("flat", SurfaceControl.class);
            var anchor = remoteAnchor(source, layer, flat, width, height, taskId, readKind(data), recentsCarrier, readEdge(data));
            if (anchor.cardSize() != null) anchor.cardSize().redirectSource = data.getInt(REDIRECT_SOURCE, -1);
            if (Log.isLoggable(NativeNavigationLaunch.TRACE, Log.DEBUG))
                Log.d(NativeNavigationLaunch.TRACE, "Launcher received card-edge layer " + name
                        + " task=" + taskId + " mode=" + mode + " recents=" + recentsCarrier);
            if (taskId >= 0) {
                if (opening) registerAnimationAnchor(openingTargets, taskId, anchor);
                else if (!recentsCarrier) registerAnimationAnchor(returnTargets, taskId, anchor);
            }
            if (outer != null && outer.isValid()) alias(outer, anchor);
            return result;
        }));
    }

    private void installScale(NavigationFollowModule module, ArrayList<HookHandle> hooks)
            throws ReflectiveOperationException {
        Class<?> transaction = SurfaceControl.Transaction.class;
        Method matrix = method(transaction, "setMatrix", transaction, SurfaceControl.class,
                float.class, float.class, float.class, float.class);
        hooks.add(module.hook(matrix).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            updateScale((SurfaceControl.Transaction) chain.getThisObject(), (SurfaceControl) chain.getArg(0),
                    (float) Math.hypot((float) chain.getArg(1), (float) chain.getArg(2)),
                    (float) Math.hypot((float) chain.getArg(3), (float) chain.getArg(4)));
            return result;
        }));
        Method fromMatrix = method(transaction, "setMatrix", transaction,
                SurfaceControl.class, Matrix.class, float[].class);
        hooks.add(module.hook(fromMatrix).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            float[] values = (float[]) chain.getArg(2);
            updateScale((SurfaceControl.Transaction) chain.getThisObject(), (SurfaceControl) chain.getArg(0),
                    (float) Math.hypot(values[Matrix.MSCALE_X], values[Matrix.MSKEW_Y]),
                    (float) Math.hypot(values[Matrix.MSKEW_X], values[Matrix.MSCALE_Y]));
            return result;
        }));
        hooks.add(module.hook(setScale).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            updateScale((SurfaceControl.Transaction) chain.getThisObject(), (SurfaceControl) chain.getArg(0),
                    Math.abs((float) chain.getArg(1)), Math.abs((float) chain.getArg(2)));
            return result;
        }));
    }

    boolean watchAppFrames(SurfaceControl source, SurfaceControl.Transaction start,
                           SurfaceControl.Transaction finish, Runnable firstCommit) {
        try {
            Anchor anchor = lookup(source);
            if (anchor == null || anchor.cardSize() == null) return false;
            synchronized (anchor.cardSize()) {
                anchor.cardSize().appFrames = new AppFrames(start, finish, firstCommit);
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private void observeAppFrameCommit(SurfaceControl.Transaction transaction, CardSize size) {
        AppFrames frames;
        synchronized (size) {
            frames = size.appFrames;
            if (frames == null || frames.firstCommit == null || frames.committed.get()
                    || frames.start.get() == transaction || frames.finish.get() == transaction
                    || frames.observing != null && frames.observing.get() == transaction) return;
            frames.observing = new WeakReference<>(transaction);
        }
        try {
            transaction.addTransactionCommittedListener(ui::post, () -> {
                if (frames.committed.compareAndSet(false, true)) frames.firstCommit.run();
            });
        } catch (RuntimeException | LinkageError unavailable) {
            // A missing acknowledgement leaves the real handle in place.
        }
    }

    private void installAppFrames(ClassLoader loader, ArrayList<HookHandle> hooks) {
        try {
            Class<?> info = Class.forName("android.window.TransitionInfo", false, loader);
            Class<?> change = Class.forName(info.getName() + "$Change", false, loader);
            Class<?> util = Class.forName("com.android.wm.shell.shared.TransitionUtil", false, loader);
            var getLeash = method(change, "getLeash", SurfaceControl.class);
            var create = method(util, "createLeash", SurfaceControl.class, info, change, int.class,
                    SurfaceControl.Transaction.class);
            hooks.add(module.hook(create).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                if (result instanceof SurfaceControl wrapper && wrapper.isValid()) {
                    var source = (SurfaceControl) getLeash.invoke(chain.getArg(1));
                    var anchor = lookup(source);
                    if (tracksAppFrames(anchor) && lookup(wrapper) == null) alias(wrapper, anchor);
                }
                return result;
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Paired window wrapper unavailable", unavailable);
        }
        try {
            Class<?> applier = Class.forName("android.view.SyncRtSurfaceTransactionApplier", false, loader);
            Class<?> params = Class.forName(applier.getName() + "$SurfaceParams", false, loader);
            var surface = field(params, "surface", SurfaceControl.class);
            var transform = field(params, "matrix", Matrix.class);
            var crop = field(params, "windowCrop", Rect.class);
            var flags = field(params, "flags", int.class);
            int matrixBit = field(applier, "FLAG_MATRIX", int.class).getInt(null);
            int cropBit = field(applier, "FLAG_WINDOW_CROP", int.class).getInt(null);
            int alphaBit = field(applier, "FLAG_ALPHA", int.class).getInt(null);
            Class<?> batch = Array.newInstance(params, 0).getClass();
            var apply = method(applier, "applyParams", void.class, SurfaceControl.Transaction.class, batch);
            module.deoptimize(method(applier, "scheduleApply", void.class, batch));
            hooks.add(module.hook(apply).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                if (!module.transitionOptimizationsEnabled()) return result;
                var tx = (SurfaceControl.Transaction) chain.getArg(0);
                Object[] frames = (Object[]) chain.getArg(1);
                float[] values = null;
                for (int i = frames.length - 1; i >= 0; i--) {
                    Object frame = frames[i];
                    int updated = flags.getInt(frame);
                    if ((updated & (matrixBit | cropBit | alphaBit)) == 0) continue;
                    CardSize size;
                    synchronized (sources) {
                        Anchor anchor = lookup((SurfaceControl) surface.get(frame));
                        if (!tracksAppFrames(anchor)) continue;
                        size = anchor.cardSize();
                        synchronized (size) {
                            if ((updated & matrixBit) != 0 && transform.get(frame) instanceof Matrix matrix) {
                                if (values == null) values = new float[9];
                                matrix.getValues(values);
                                float scale = (float) Math.hypot(values[Matrix.MSCALE_X], values[Matrix.MSKEW_Y]);
                                if (Float.isFinite(scale) && scale > 0f) size.scale = scale;
                            }
                            if ((updated & cropBit) != 0) {
                                Rect area = (Rect) crop.get(frame);
                                updateCropBounds(anchor, area == null ? 0 : area.left, area == null ? 0 : area.top,
                                        area == null ? 0 : area.right, area == null ? 0 : area.bottom);
                            }
                            updateCard(tx, anchor);
                        }
                    }
                    observeAppFrameCommit(tx, size);
                }
                return result;
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Paired window frame batch unavailable", unavailable);
        }
    }

    private static boolean tracksAppFrames(Anchor anchor) {
        if (anchor == null || !anchor.layer().isValid() || anchor.cardSize() == null) return false;
        synchronized (anchor.cardSize()) { return anchor.cardSize().appFrames != null; }
    }

    private void updateScale(SurfaceControl.Transaction transaction, SurfaceControl source, float scaleX, float scaleY)
            throws ReflectiveOperationException {
        if (!module.transitionOptimizationsEnabled()) return;
        CardSize size;
        synchronized (sources) {
            Anchor anchor = cropAnchor(source);
            if (anchor == null) {
                PendingLeash pending = pendingLeash(source);
                if (pending != null) {
                    pending.scaleX = scaleX;
                    pending.scaleY = scaleY;
                }
                return;
            }
            size = anchor.cardSize();
            if (size == null || !anchor.layer().isValid()) return;
            synchronized (size) {
                float scale = size.edge.vertical() ? scaleY : scaleX;
                if (!Float.isFinite(scale) || scale <= 0f) return;
                size.scale = scale;
                updateCard(transaction, anchor);
            }
        }
        observeAppFrameCommit(transaction, size);
    }

    private void updateCard(SurfaceControl.Transaction transaction, Anchor anchor) throws ReflectiveOperationException {
        var size = anchor.cardSize();
        boolean vertical = size.edge.vertical();
        float crop = vertical ? (size.bottom - size.top) / anchor.height() : (size.right - size.left) / anchor.width();
        float width = NavigationTransitionMotion.visibleWidth(crop, size.scale);
        float localScale = NavigationTransitionMotion.localHandleScale(crop, size.scale);
        if (size.gesture && quickSwitchPreview != null) size.changeKind(quickSwitchPreview.gestureMotion());
        if (quickSwitchPreview != null && size.overviewWidth == 0f
                && (size.kind == Kind.ENTER_RECENTS || size.kind == Kind.OPEN_RECENTS)) {
            size.overviewWidth = quickSwitchPreview.overviewWidth(anchor.width());
            if (size.overviewWidth > 0f && size.kind == Kind.ENTER_RECENTS && size.frame != null)
                size.continuation = size.frame.width() < 1f ? size.frame : null;
        }
        if (size.kind == Kind.OPEN_RECENTS && size.overviewWidth == 0f && width < .98f && width > .2f)
            size.overviewWidth = width;
        var curve = size.motion.curve(size.kind, size.overviewWidth);
        float alpha = size.continuation == null ? curve.alpha(width) : size.kind == Kind.ENTER_RECENTS
                ? size.continuation.continueIntoOverview(curve, width)
                : size.continuation.continueWith(curve, width);
        var previous = size.frame;
        size.frame = new NavigationTransitionMotion.Frame(width, alpha);
        size.frameTime = SystemClock.uptimeMillis();
        Offset offset = edgeOffset(size.edge, size.left, size.top, size.right, size.bottom,
                anchor.width(), anchor.height(), localScale);
        transaction.setPosition(anchor.layer(), offset.x(), offset.y()).setAlpha(anchor.layer(), alpha);
        setScale.invoke(transaction, anchor.layer(), vertical ? 1f : localScale, vertical ? localScale : 1f);
        boolean usingLauncherResting = false;
        if (quickSwitchPreview != null && size.kind == Kind.OPEN_RECENTS) {
            if (width < .99f) size.openingFromOverview = true;
            usingLauncherResting = quickSwitchPreview.fadeRestingForOpen(transaction, alpha, size.openingFromOverview);
        }
        if (anchor.flat() != null && anchor.flat().isValid()) transaction.setAlpha(anchor.flat(),
                !usingLauncherResting && (size.kind == Kind.OPEN_HOME || size.kind == Kind.OPEN_RECENTS)
                        ? 1f - alpha : 0f);
        if (size.gesture && quickSwitchPreview != null)
            quickSwitchPreview.restingAlpha(transaction, size.kind == Kind.ENTER_RECENTS ? 1f - alpha : 0f);
        if (Log.isLoggable(NativeNavigationLaunch.TRACE, Log.DEBUG)
                && (previous == null || Math.abs(previous.width() - width) >= .01f || previous.alpha() != alpha))
            Log.d(NativeNavigationLaunch.TRACE, "Card handle " + size.kind + " width=" + width
                    + " cropBottom=" + size.bottom + " offset=" + offset.x() + "," + offset.y()
                    + " alpha=" + alpha + " overviewWidth=" + size.overviewWidth
                    + " curve=" + curve.fade().preset() + " strength=" + curve.fade().strength());
    }

    private void installFrameworkTargetAliases(NavigationFollowModule module, ClassLoader loader,
                                               ArrayList<HookHandle> hooks) {
        try {
            Class<?> target = Class.forName("android.view.RemoteAnimationTarget", false, loader);
            Field targetId = field(target, "taskId", int.class);
            Field targetMode = field(target, "mode", int.class);
            Field targetLeash = field(target, "leash", SurfaceControl.class);
            Field runningTask = field(target, "taskInfo", RunningTaskInfo.class);
            Field taskExtras = optionalTaskExtras(RunningTaskInfo.class.getSuperclass());
            Field extension = taskLeashExtension(target);
            hooks.add(module.hook(target.getDeclaredConstructor(Parcel.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                if (!module.transitionOptimizationsEnabled()) return result;
                Object parsed = chain.getThisObject();
                int id = targetId.getInt(parsed), operation = targetMode.getInt(parsed);
                SurfaceControl leash = (SurfaceControl) targetLeash.get(parsed);
                if (id < 0 || leash == null || !leash.isValid()) return result;
                Object task = runningTask.get(parsed);
                Boolean tone = taskNavigationTone(taskExtras, task);
                if (tone != null && quickSwitchPreview != null) quickSwitchPreview.rememberTone(id, tone);
                if (operation == 0 && taskExtras != null) readOpeningTaskCarrier(id, leash, taskExtras(taskExtras, task));
                var targets = recentsTargets.get();
                if (targets != null) targets.put(id, leash);
                else if ((operation == 0 || operation == 1) && usesFrameworkLeash(parsed, extension, leash))
                    registerAnimationLeash(operation == 0 ? openingTargets : returnTargets, id, leash, false);
                return result;
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            module.log(Log.DEBUG, "COSNavigation", "Remote animation target interface unavailable", unsupported);
        }
        try {
            Class<?> runner = Class.forName("com.android.wm.shell.recents.IRecentsAnimationRunner$Stub", false, loader);
            int start = field(runner, "TRANSACTION_onAnimationStart", int.class).getInt(null);
            Method dispatch = method(runner, "onTransact", boolean.class, int.class, Parcel.class, Parcel.class, int.class);
            hooks.add(module.hook(dispatch).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                if (!module.transitionOptimizationsEnabled() || (int) chain.getArg(0) != start) return chain.proceed();
                var targets = new HashMap<Integer, SurfaceControl>();
                recentsTargets.set(targets);
                try { return chain.proceed(); }
                finally {
                    recentsTargets.remove();
                    if (quickSwitchPreview != null) {
                        Anchor source = recentsSource(targets);
                        if (source == null) quickSwitchPreview.recentsStarted(-1, 0, 0);
                        else quickSwitchPreview.recentsStarted(source.taskId(), source.width(), source.height());
                    }
                }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            module.log(Log.DEBUG, "COSNavigation", "Recents binder transaction unavailable", unsupported);
        }
    }

    boolean isRecentsCarrier(SurfaceControl layer) throws ReflectiveOperationException {
        return layer != null && layer.isValid() && layerName.invoke(layer) instanceof String name
                && name.startsWith(RECENTS_CARRIER);
    }

    private void readOpeningTaskCarrier(int id, SurfaceControl leash, Bundle task) throws ReflectiveOperationException {
        Bundle carrier = task == null ? null : task.getBundle(KEY);
        if (carrier == null) return;
        var layer = carrier.getParcelable("layer", SurfaceControl.class);
        int width = carrier.getInt("width"), height = carrier.getInt("height");
        if (layer == null || !layer.isValid() || width < 1 || height < 1) return;
        Anchor existing = cropAnchor(leash);
        if (existing != null && layerId.invoke(layer).equals(layerId.invoke(existing.layer()))) return;
        var anchor = remoteAnchor(leash, layer, carrier.getParcelable("flat", SurfaceControl.class),
                width, height, id, readKind(carrier), false, readEdge(carrier));
        registerAnimationAnchor(openingTargets, id, anchor);
        if (Log.isLoggable(NativeNavigationLaunch.TRACE, Log.DEBUG))
            Log.d(NativeNavigationLaunch.TRACE, "Launcher received parallel opening card edge");
    }

    private Anchor recentsSource(HashMap<Integer, SurfaceControl> targets) {
        synchronized (sources) {
            for (int id : targets.keySet()) {
                Anchor anchor = taskOwners.get(id);
                if (anchor != null && anchor.cardSize() != null && anchor.cardSize().gesture
                        && anchor.layer().isValid()) return anchor;
            }
        }
        return null;
    }

    private static Kind readKind(Bundle data) {
        String value = data.getString("motion");
        if (value == null) return null;
        try { return Kind.valueOf(value); }
        catch (IllegalArgumentException unsupported) { return null; }
    }

    private static NavigationTransitionEdge readEdge(Bundle data) {
        return switch (data.getInt("edgeRotation")) {
            case 90 -> NavigationTransitionEdge.LEFT;
            case -90 -> NavigationTransitionEdge.RIGHT;
            default -> NavigationTransitionEdge.BOTTOM;
        };
    }

    private CardSize cardSize(Kind kind, boolean gesture, int width, int height, NavigationTransitionEdge edge) {
        if (kind == null && !gesture) return null;
        NavigationTransitionMotion motion;
        try { motion = NavigationTransitionMotion.from(preferences.getAll()); }
        catch (RuntimeException unavailable) { motion = NavigationTransitionMotion.DEFAULT; }
        return new CardSize(gesture ? Kind.QUICK_SWITCH : kind, gesture, motion, width, height, edge);
    }

    private Anchor remoteAnchor(SurfaceControl source, SurfaceControl layer, SurfaceControl flat,
                                int width, int height, int taskId, Kind kind, boolean gesture, NavigationTransitionEdge edge)
            throws ReflectiveOperationException {
        synchronized (sources) {
            Anchor previous = taskOwners.get(taskId);
            if (previous != null && layerId.invoke(layer).equals(layerId.invoke(previous.layer()))) {
                if (kind != null && previous.cardSize() != null)
                    synchronized (previous.cardSize()) { previous.cardSize().changeKind(kind); }
                alias(source, previous);
                if (layer != previous.layer()) layer.release();
                if (flat != null && flat != previous.flat()) flat.release();
                return previous;
            }
            var size = cardSize(kind, gesture, width, height, edge);
            if (size != null && previous != null && previous.cardSize() != null
                    && previous.layer().isValid()) {
                synchronized (previous.cardSize()) {
                    var old = previous.cardSize();
                    // A new leash for an interruption can arrive before the old leash is retired.
                    if (!gesture && retainsMotion(kind, old.kind, old.frame, SystemClock.uptimeMillis() - old.frameTime)) {
                        size.continuation = old.frame;
                        if (previous.width() == width && previous.height() == height && old.edge == edge) {
                            if (kind == Kind.OPEN_HOME && old.kind == Kind.CLOSE_HOME && !old.gesture)
                                size.reversingFrom = old;
                            size.scale = old.scale;
                            size.left = old.left;
                            size.top = old.top;
                            size.right = old.right;
                            size.bottom = old.bottom;
                        }
                    }
                }
            }
            var anchor = new Anchor(layer, flat, width, height, true, taskId, size);
            track(source, anchor);
            return anchor;
        }
    }

    static boolean retainsMotion(Kind next, Kind previous, NavigationTransitionMotion.Frame last, long age) {
        return next != Kind.QUICK_SWITCH && previous != next && last != null && age < 280
                && last.width() > 0f && last.width() < .99f;
    }

    static boolean followsReplacementCrop(Kind incoming, boolean incomingGesture,
                                          Kind outgoing, boolean outgoingGesture) {
        if (incomingGesture) return true;
        if (incoming == Kind.QUICK_SWITCH) return false;
        boolean opening = incoming == Kind.OPEN_HOME || incoming == Kind.OPEN_RECENTS;
        // Opening leashes are paired explicitly. A late fullscreen reset from
        // a previous opening of this task must stay on the old carrier too.
        return !opening || !outgoingGesture && outgoing != Kind.CLOSE_HOME
                && outgoing != Kind.OPEN_HOME && outgoing != Kind.OPEN_RECENTS;
    }

    static boolean reversedClose(NavigationTransitionMotion.Frame atOpen, NavigationTransitionMotion.Frame last) {
        // Ignore a final crop reset to full screen and sub-pixel jitter at the icon.
        return atOpen != null && last != null && last.width() < .99f && last.width() > atOpen.width() + .01f;
    }

    private void installGestureTarget(NavigationFollowModule module, ClassLoader loader, ArrayList<HookHandle> hooks) {
        if (quickSwitchPreview == null) return;
        try {
            Class<?> end = Class.forName("com.android.quickstep.GestureState$GestureEndTarget", false, loader);
            Method setter;
            try { setter = gestureTargetSetter(Class.forName("com.android.quickstep.GestureState", false, loader), end); }
            catch (ClassNotFoundException | NoSuchMethodException renamed) {
                Class<?> recents = Class.forName("com.android.quickstep.views.LauncherRecentsView", false, loader);
                Class<?> handler = recents.getMethod("getOplusSwipeUpHandler").getReturnType();
                setter = gestureTargetSetter(findGestureState(handler, end), end);
            }
            hooks.add(module.hook(setter).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (chain.getArg(0) instanceof Enum<?> target) quickSwitchPreview.gestureTarget(target.name());
                return chain.proceed();
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Launcher gesture destination unavailable", unavailable);
        }
    }

    private static Class<?> findGestureState(Class<?> handler, Class<?> end) throws NoSuchMethodException {
        for (Class<?> owner = handler; owner != null; owner = owner.getSuperclass()) {
            for (Field field : owner.getDeclaredFields()) {
                Class<?> type = field.getType();
                if (java.util.Arrays.stream(type.getDeclaredFields()).noneMatch(item -> item.getType() == end)) continue;
                try {
                    gestureTargetSetter(type, end);
                    return type;
                } catch (NoSuchMethodException unsupported) { }
            }
        }
        throw new NoSuchMethodException("GestureState end target");
    }

    private static Method gestureTargetSetter(Class<?> type, Class<?> end) throws NoSuchMethodException {
        for (Method entry : type.getDeclaredMethods()) {
            if (entry.getReturnType() == void.class
                    && java.util.Arrays.equals(entry.getParameterTypes(), new Class<?>[]{end, boolean.class})) {
                entry.setAccessible(true);
                return entry;
            }
        }
        throw new NoSuchMethodException("GestureState.setEndTarget");
    }

    private static Field taskLeashExtension(Class<?> target) {
        try {
            Field extension = target.getDeclaredField("mExt");
            extension.setAccessible(true);
            return extension;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }

    private boolean usesFrameworkLeash(Object target, Field extension, SurfaceControl leash)
            throws ReflectiveOperationException {
        if (extension == null) return true;
        Object ext = extension.get(target);
        if (ext == null) return true;
        try {
            Method getTaskLeash = method(ext.getClass(), "getTaskLeash", SurfaceControl.class);
            var taskLeash = (SurfaceControl) getTaskLeash.invoke(ext);
            // ColorOS may wrap a distinct task leash. Resolve the animated wrapper in Launcher.
            return taskLeash == null || !taskLeash.isValid() || layerId.invoke(leash).equals(layerId.invoke(taskLeash));
        } catch (NoSuchMethodException unavailable) {
            return true;
        }
    }

    private void installTransactions(NavigationFollowModule module, ArrayList<HookHandle> hooks)
            throws ReflectiveOperationException {
        Class<?> transaction = SurfaceControl.Transaction.class;
        for (String name : new String[]{"setCrop", "setWindowCrop"}) {
            Method rect = method(transaction, name, transaction, SurfaceControl.class, Rect.class);
            hooks.add(module.hook(rect).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                Rect crop = (Rect) chain.getArg(1);
                reposition((SurfaceControl.Transaction) chain.getThisObject(), (SurfaceControl) chain.getArg(0),
                        crop == null ? 0 : crop.left, crop == null ? 0 : crop.top,
                        crop == null ? 0 : crop.right, crop == null ? 0 : crop.bottom);
                return result;
            }));
        }
        Method size = method(transaction, "setWindowCrop", transaction, SurfaceControl.class, int.class, int.class);
        hooks.add(module.hook(size).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            reposition((SurfaceControl.Transaction) chain.getThisObject(), (SurfaceControl) chain.getArg(0),
                    0, 0, (int) chain.getArg(1), (int) chain.getArg(2));
            return result;
        }));
        try {
            Method floatCrop = method(transaction, "setCrop", transaction, SurfaceControl.class, float.class,
                    float.class, float.class, float.class);
            hooks.add(module.hook(floatCrop).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                reposition((SurfaceControl.Transaction) chain.getThisObject(), (SurfaceControl) chain.getArg(0),
                        (float) chain.getArg(1), (float) chain.getArg(2), (float) chain.getArg(3), (float) chain.getArg(4));
                return result;
            }));
        } catch (NoSuchMethodException unsupported) {
            // Older firmware uses the Rect overloads.
        }
        Method reparent = method(transaction, "reparent", transaction, SurfaceControl.class, SurfaceControl.class);
        hooks.add(module.hook(reparent).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!module.transitionOptimizationsEnabled()) return result;
            SurfaceControl source = (SurfaceControl) chain.getArg(0);
            SurfaceControl parent = (SurfaceControl) chain.getArg(1);
            synchronized (sources) {
                Anchor anchor = lookup(source);
                if (anchor != null && parent != null && parent.isValid()) {
                    Anchor owner = lookup(parent);
                    if (launcher && owner != null && owner != anchor && anchor.cardSize() != null
                            && setRelativeLayer != null && owner.layer().isValid()
                            && anchor.cardSize().redirectSource == (int) layerId.invoke(owner.layer())) {
                        setRelativeLayer.invoke(chain.getThisObject(), owner.layer(), source, 1);
                    } else if (owner == null && anchor.layer().isValid()) {
                        String wrapped = wrappedLayerName((String) layerName.invoke(parent));
                        if (wrapped != null && wrapped.equals(layerName.invoke(source))) alias(parent, anchor);
                    }
                }
            }
            return result;
        }));
    }

    void markOpeningRedirect(Registration registration, SurfaceControl source) throws ReflectiveOperationException {
        if (setRelativeLayer != null && source.isValid())
            registration.carrier().putInt(REDIRECT_SOURCE, (int) layerId.invoke(source));
    }

    boolean placeHandleAboveMerge(SurfaceControl handle, SurfaceControl destination) {
        if (setRelativeLayer == null || !handle.isValid() || !destination.isValid()) return false;
        try (var tx = new SurfaceControl.Transaction()) {
            setRelativeLayer.invoke(tx, handle, destination, 1);
            tx.apply();
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private void installLauncherTargetAliases(NavigationFollowModule module, ClassLoader loader,
                                              ArrayList<HookHandle> hooks) {
        try {
            Class<?> target = Class.forName("android.view.RemoteAnimationTarget", false, loader);
            Field taskId = field(target, "taskId", int.class);
            Field mode = field(target, "mode", int.class);
            Field targetLeash = field(target, "leash", SurfaceControl.class);
            LauncherTarget discovered;
            try {
                Class<?> runner = Class.forName("com.android.launcher3.LauncherAnimationRunner", false, loader);
                discovered = LauncherTarget.resolve(runner, target);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                discovered = null;
            }
            // Older builds may only expose the known constructor and field.
            Class<?> legacy = discovered == null ? Class.forName("aa9", false, loader) : null;
            var init = discovered == null ? legacy.getDeclaredConstructor(target, boolean.class, boolean.class,
                    SurfaceControl.Transaction.class) : discovered.constructor();
            Field legacyLeash = legacy == null ? null : field(legacy, "d", SurfaceControl.class);
            Method converter = discovered == null ? null : discovered.toFrameworkTarget();
            hooks.add(module.hook(init).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                if (!module.transitionOptimizationsEnabled()) return result;
                Object original = chain.getArg(0);
                int operation = mode.getInt(original);
                int id = taskId.getInt(original);
                if (id < 0 || operation != 0 && operation != 1) return result;
                Object wrapper = chain.getThisObject();
                SurfaceControl leash;
                if (converter != null) {
                    // The conversion exports the animated leash. The wrapper can also
                    // retain the task, original and starting surfaces in sibling fields.
                    Object converted = converter.invoke(wrapper);
                    if (converted == null || taskId.getInt(converted) != id || mode.getInt(converted) != operation)
                        return result;
                    leash = (SurfaceControl) targetLeash.get(converted);
                } else {
                    leash = (SurfaceControl) legacyLeash.get(wrapper);
                }
                if (leash != null && leash.isValid())
                    registerAnimationLeash(operation == 0 ? openingTargets : returnTargets, id, leash, true);
                return result;
            }));
            if (Log.isLoggable(NativeNavigationLaunch.TRACE, Log.DEBUG))
                Log.d(NativeNavigationLaunch.TRACE, converter != null
                        ? "Launcher animation target resolved from runner signature" : "Launcher legacy animation target installed");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            // Other Launcher builds keep the framework transaction hooks.
        }
    }

    private void registerAnimationAnchor(AnimationTargets targets, int taskId, Anchor anchor)
            throws ReflectiveOperationException {
        synchronized (sources) {
            targets.anchors.put(taskId, anchor);
            PendingLeash pending = targets.leashes.remove(taskId);
            forgetPendingLayer(pending);
            SurfaceControl leash = pending == null ? null : pending.surface.get();
            if (leash != null && leash.isValid()) {
                bindAnimationLeash(targets, leash, anchor);
                CardSize size = anchor.cardSize();
                if (size != null) synchronized (size) {
                    // Keep the early geometry for the next native transaction. Applying
                    // it separately could put the handle ahead of the app's transaction.
                    float scale = size.edge.vertical() ? pending.scaleY : pending.scaleX;
                    if (Float.isFinite(scale) && scale > 0f) size.scale = scale;
                    RectF crop = pending.crop;
                    if (crop != null) updateCropBounds(anchor, crop.left, crop.top, crop.right, crop.bottom);
                }
            }
        }
        ui.postDelayed(() -> {
            synchronized (sources) { targets.anchors.remove(taskId, anchor); }
        }, TARGET_MATCH_MS);
    }

    private void registerAnimationLeash(AnimationTargets targets, int taskId, SurfaceControl leash, boolean wrapper)
            throws ReflectiveOperationException {
        synchronized (sources) {
            Anchor anchor = targets.anchors.get(taskId);
            if (anchor != null) {
                bindAnimationLeash(targets, leash, anchor);
                return;
            }
            // Launcher can prepare the leash before it gets the card edge
            // for the same task from Shell.
            int id = (int) layerId.invoke(leash);
            PendingLeash previous = targets.leashes.get(taskId);
            if (previous != null) {
                SurfaceControl current = previous.surface.get();
                if (previous.wrapper && !wrapper && current != null && current.isValid()) return;
                if (previous.layer == id) {
                    // A different Java wrapper for the same surface must keep
                    // the crop and scale that arrived before the Shell parcel.
                    previous.wrapper |= wrapper;
                    previous.surface = new WeakReference<>(leash);
                    return;
                }
            }
            var pending = new PendingLeash(leash, id, wrapper);
            forgetPendingLayer(targets.leashes.put(taskId, pending));
            pendingLayers.put(id, pending);
            ui.postDelayed(() -> {
                synchronized (sources) {
                    targets.leashes.remove(taskId, pending);
                    forgetPendingLayer(pending);
                }
            }, TARGET_MATCH_MS);
        }
    }

    private void forgetPendingLayer(PendingLeash pending) {
        if (pending != null) pendingLayers.remove(pending.layer, pending);
    }

    private PendingLeash pendingLeash(SurfaceControl source) throws ReflectiveOperationException {
        return pendingLayers.isEmpty() || source == null || !source.isValid()
                ? null : pendingLayers.get((int) layerId.invoke(source));
    }

    private void bindAnimationLeash(AnimationTargets targets, SurfaceControl leash, Anchor anchor)
            throws ReflectiveOperationException {
        if (anchor.cardSize() != null) anchor.cardSize().reversingFrom = null;
        alias(leash, anchor);
        if (Log.isLoggable(NativeNavigationLaunch.TRACE, Log.DEBUG))
            Log.d(NativeNavigationLaunch.TRACE, "Launcher "
                    + (targets == openingTargets ? "opening" : "return") + " target matched its animation leash");
    }

    void track(SurfaceControl source, SurfaceControl layer, SurfaceControl flat, Rect bounds, Kind kind,
               NavigationTransitionEdge edge)
            throws ReflectiveOperationException {
        Anchor previous = lookup(source);
        if (previous != null && previous.layer() == layer && previous.cardSize() != null && kind != null) {
            synchronized (previous.cardSize()) { previous.cardSize().changeKind(kind); }
            return;
        }
        track(source, new Anchor(layer, flat, bounds.width(), bounds.height(), false, -1,
                cardSize(kind, false, bounds.width(), bounds.height(), edge)));
    }

    private void track(SurfaceControl source, Anchor anchor) throws ReflectiveOperationException {
        synchronized (sources) {
            alias(source, anchor);
            if (anchor.taskId() >= 0) taskOwners.put(anchor.taskId(), anchor);
        }
        ui.postDelayed(() -> {
            synchronized (sources) {
                sources.values().removeIf(value -> value == anchor);
                namedSources.values().removeIf(value -> value == anchor);
                openingTargets.anchors.values().removeIf(value -> value == anchor);
                returnTargets.anchors.values().removeIf(value -> value == anchor);
                if (anchor.taskId() >= 0) taskOwners.remove(anchor.taskId(), anchor);
                if (anchor.owned()) {
                    anchor.layer().release();
                    if (anchor.flat() != null) anchor.flat().release();
                }
            }
        }, KEEP_ALIASES_MS);
    }

    void releaseLayer(SurfaceControl layer) {
        // The Shell and render threads can still be recording a crop or scale operation
        // while the UI thread retires the same Java SurfaceControl. isValid() alone
        // does not retain the native object between that check and the JNI call.
        synchronized (sources) {
            sources.values().removeIf(anchor -> anchor.layer() == layer);
            namedSources.values().removeIf(anchor -> anchor.layer() == layer);
            layer.release();
        }
    }

    private void alias(SurfaceControl source, Anchor anchor) throws ReflectiveOperationException {
        synchronized (sources) {
            if (!anchor.layer().isValid()) return;
            sources.put((int) layerId.invoke(source), anchor);
            namedSources.put((String) layerName.invoke(source), anchor);
        }
    }

    private Anchor lookup(SurfaceControl source) throws ReflectiveOperationException {
        synchronized (sources) {
            return sources.isEmpty() || source == null || !source.isValid()
                    ? null : sources.get((int) layerId.invoke(source));
        }
    }

    static String wrappedLayerName(String name) {
        if (name == null || !name.startsWith(SURFACE_PREFIX)
                || !name.endsWith("_transition-leash") && !name.endsWith("_animation-leash")) return null;
        int suffix = name.lastIndexOf(")/@0x");
        return suffix > SURFACE_PREFIX.length() ? name.substring(SURFACE_PREFIX.length(), suffix) : null;
    }

    private void reposition(SurfaceControl.Transaction transaction, SurfaceControl source,
                            float left, float top, float right, float bottom) throws ReflectiveOperationException {
        if (!module.transitionOptimizationsEnabled()) return;
        CardSize size;
        Offset delta;
        synchronized (sources) {
            Anchor anchor = cropAnchor(source);
            if (anchor == null) {
                PendingLeash pending = pendingLeash(source);
                if (pending != null) {
                    if (pending.crop == null) pending.crop = new RectF();
                    pending.crop.set(left, top, right, bottom);
                }
                return;
            }
            if (!anchor.layer().isValid()) return;
            delta = offset(left, top, right, bottom, anchor.width(), anchor.height());
            size = anchor.cardSize();
            if (size == null) transaction.setPosition(anchor.layer(), delta.x(), delta.y());
            else synchronized (size) {
                updateCropBounds(anchor, left, top, right, bottom);
                updateCard(transaction, anchor);
            }
        }
        if (size != null) observeAppFrameCommit(transaction, size);
        if (launcher) module.observe(LAUNCHER_POINT);
        if (delta.y() != 0 && Log.isLoggable(NativeNavigationLaunch.TRACE, Log.DEBUG))
            Log.d(NativeNavigationLaunch.TRACE, "Card-edge layer follows crop y=" + delta.y());
    }

    private static void updateCropBounds(Anchor anchor, float left, float top, float right, float bottom) {
        CardSize size = anchor.cardSize();
        boolean cropped = Float.isFinite(right - left) && Float.isFinite(bottom) && right > left && bottom > top;
        size.left = cropped ? PlatformMath.clamp(left, 0f, anchor.width()) : 0f;
        size.right = cropped ? PlatformMath.clamp(right, size.left, anchor.width()) : anchor.width();
        size.top = cropped ? PlatformMath.clamp(top, 0f, anchor.height()) : 0f;
        size.bottom = cropped ? PlatformMath.clamp(bottom, size.top, anchor.height()) : anchor.height();
    }

    static Offset edgeOffset(NavigationTransitionEdge edge, float left, float top, float right, float bottom,
                             int width, int height, float scale) {
        return switch (edge) {
            case BOTTOM -> new Offset((left + right - scale * width) / 2f, bottom - height);
            case LEFT -> new Offset(left, (top + bottom - scale * height) / 2f);
            case RIGHT -> new Offset(right - width, (top + bottom - scale * height) / 2f);
        };
    }

    private Anchor cropAnchor(SurfaceControl source) throws ReflectiveOperationException {
        if (!module.transitionOptimizationsEnabled()) return null;
        synchronized (sources) {
            if (sources.isEmpty() || source == null || !source.isValid()) return null;
            int id = (int) layerId.invoke(source);
            Anchor anchor = sources.get(id);
            if (anchor != null) return currentTaskOwner(source, id, anchor);
            // Launcher's outer leash may already have been reparented before
            // this process read the task alias. Resolve its stable layer name
            // without depending on the Java wrapper's identity hash.
            String name = (String) layerName.invoke(source);
            for (String wrapped = wrappedLayerName(name); wrapped != null; wrapped = wrappedLayerName(wrapped)) {
                anchor = namedSources.get(wrapped);
                if (anchor != null) {
                    return currentTaskOwner(source, id, anchor);
                }
            }
            return null;
        }
    }

    private Anchor currentTaskOwner(SurfaceControl source, int sourceId, Anchor known)
            throws ReflectiveOperationException {
        // A continuous Launcher animation can reuse its opening leash for the
        // same task after Recents has acquired the real navigation surface.
        Anchor current = taskOwners.get(known.taskId());
        // The newly opened app has its own animation leash. A late crop from its preceding
        // close must not reposition the handle or apply the close opacity to the new leash.
        CardSize previous = known.cardSize();
        CardSize replacement = current == null ? null : current.cardSize();
        // A side-back animation can reverse on the very same Launcher leash.
        // There is then no new wrapper constructor to bind the opening surface.
        // Only transfer the immediately preceding close once it actually grows.
        if (previous != null && replacement != null && replacement.reversingFrom == previous
                && replacement.frame == null && openingTargets.anchors.get(known.taskId()) == current
                && current.layer().isValid() && reversedClose(replacement.continuation, previous.frame)) {
            replacement.reversingFrom = null;
            replacement.scale = previous.scale;
            replacement.left = previous.left;
            replacement.right = previous.right;
            replacement.top = previous.top;
            replacement.bottom = previous.bottom;
            alias(source, current);
            if (Log.isLoggable(NativeNavigationLaunch.TRACE, Log.DEBUG))
                Log.d(NativeNavigationLaunch.TRACE, "Reused reversing close leash for home opening");
            return current;
        }
        Anchor actual = current != null && current.layer().isValid()
                && (replacement == null || followsReplacementCrop(replacement.initialKind, replacement.gesture,
                        previous == null ? null : previous.initialKind, previous != null && previous.gesture))
                ? current : known;
        Anchor old = sources.put(sourceId, actual);
        if (old != actual) {
            namedSources.put((String) layerName.invoke(source), actual);
            if (actual != known && Log.isLoggable(NativeNavigationLaunch.TRACE, Log.DEBUG))
                Log.d(NativeNavigationLaunch.TRACE, "Rebound active task crop to its new navigation carrier");
        }
        return actual;
    }
}
