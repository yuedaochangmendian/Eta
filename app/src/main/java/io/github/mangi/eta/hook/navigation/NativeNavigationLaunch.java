package io.github.mangi.eta.hook.navigation;

import android.animation.ValueAnimator;
import android.app.ActivityManager.RunningTaskInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.hardware.HardwareBuffer;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Display;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.animation.LinearInterpolator;
import io.github.mangi.eta.hook.navigation.NavigationAppearance.OpeningTone;
import io.github.mangi.eta.hook.navigation.NavigationAppearance.ToneSource;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;
import static io.github.mangi.eta.hook.navigation.NavigationTransitionMotion.Kind;

/** A temporary copy of the handle on the opening task's real animation leash. */
final class NativeNavigationLaunch {
    static final String TRACE = "COSNavTransition";
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_TRANSITION;
    private static final long OPEN_FADE_MS = 290, CLOSE_FADE_MS = 520, FINISH_TIMEOUT_MS = 2000;
    private static final long START_RETRY_MS = 160, INTERRUPTED_HANDOFF_MS = 420;
    private static final long EARLY_TONE_MS = 100, TONE_FADE_MS = 110;
    private static final long[] OPENING_FOOTER_DELAYS_MS = {16, 105, 245};
    private static final long OPENING_FOOTER_MAX_AGE_MS = 380;
    private static final int TONE_FADE_STEPS = 5;
    private static final int OPEN = 1, TO_FRONT = 3, CHANGE = 6, KEYGUARD_GOING_AWAY = 7, PREPARE_BACK = 13;
    private static final int COLOR_OS_RECENTS = 1021;
    private static final int STANDARD = 1, HOME = 2, FULLSCREEN = 1;
    private static final int KEYGUARD_GOING_AWAY_FLAG = 1 << 8;
    // WindowManager transition flags: locked, recents, keyguard transitions,
    // invisible/rotation. Recents already moves the real navigation surface.
    private static final int SKIP_TRANSITION_FLAGS = 0x7fe0;
    // TransitionInfo change flags: display or IME changes, and unsafe/open-behind app targets.
    private static final int DISPLAY_CHANGE = 1 << 5;
    private static final int INPUT_METHOD = 1 << 8, WILL_IME_SHOWN = 1 << 11;
    private static final int SKIP_APP_FLAGS = (1 << 2) | (1 << 15) | (1 << 18) | (1 << 19);
    private static final int BACK_GESTURE_ANIMATED = 1 << 17;
    private static final int MOVED_TO_TOP = 1 << 20;

    private final NavigationFollowModule module;
    private final NativeNavigationSnapshotExclusions.Client snapshotExclusions;
    private final Map<IBinder, Long> openingRequests = java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private final NativeNavigationOverview overview;
    private final BooleanSupplier enabled;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Method type, infoFlags, changes, mode, flags, taskInfo, leash, bounds, startBounds, startRotation, endRotation;
    private final Method fixedRotation, changeStartDisplay, changeEndDisplay, taskWindowRotation;
    private final Method activityComponent, independentChange;
    private final Field windowConfiguration;
    private final Method activityType, windowingMode, setBuffer, bufferLayer, containerLayer, setSkipScreenshot;
    private final Field display, taskConfiguration;
    private final Method sameSurface, getViewRoot, getRootSurface;
    private final Method burnInTranslation;
    private final NavigationCardCrop.Transport cropTransport;
    private final LauncherSwitchOptions launcherSwitchOptions;
    private final AtomicReference<FloatingExchange> floatingExchange = new AtomicReference<>();
    private Method isFloatingExchange;
    private NavigationCardCrop geometry;
    private final Set<Object> registeredShells = java.util.Collections.newSetFromMap(new WeakHashMap<>());
    private Launch active;
    private final ArrayList<Launch> departing = new ArrayList<>();
    private Launch handingToRecents;
    private volatile GestureCard gestureCard;
    private GestureCard nativeCard;
    private Launch awaitingBarRestore;
    private OpeningPresentation openingPresentation;
    private QuickLanding quickLanding;
    private final Runnable restoreTimeout = this::discardAwaitingRestore;
    private final Object switchFrameLock = new Object();
    private SwitchFrame quickSwitchFrame;
    private final NavigationLaunchFooterTone.WarmCache settledActivityTones = new NavigationLaunchFooterTone.WarmCache();
    private final LruCache<Integer, PreviewTone> previewTones = new LruCache<>(12);
    private final LruCache<String, PreviewTone> snapshotTones = new LruCache<>(12);
    private final NavigationLaunchFooterTone.WarmCache warmFooters = new NavigationLaunchFooterTone.WarmCache();
    private final Set<String> pendingSnapshots = ConcurrentHashMap.newKeySet();
    private final NavigationTaskSnapshotTone snapshots;
    private final NavigationLaunchFooterTone launchFooter;
    private volatile IBinder recentsOwner;
    private volatile int recentsStartRotation = -1;
    private long recentsStartedAt;
    private SurfaceControl overviewRestingCopy;
    private Start waiting;
    private Handoff interrupted;
    private boolean failureReported;

    private static final class FloatingExchange {
        final IBinder token;
        final long order;
        final Object change;
        final RunningTaskInfo source, destination;
        final SurfaceControl destinationSurface;
        final Rect displayBounds;
        volatile Rect footer;
        boolean tracksCommit;
        float coverage;

        FloatingExchange(IBinder token, long order, Object change, RunningTaskInfo source,
                         RunningTaskInfo destination, SurfaceControl destinationSurface, Rect displayBounds) {
            this.token = token;
            this.order = order;
            this.change = change;
            this.source = source;
            this.destination = destination;
            this.destinationSurface = destinationSurface;
            this.displayBounds = displayBounds;
        }
    }

    private record Target(SurfaceControl leash, CardAttachment attachment, Rect bounds, int taskId,
                          ComponentName activity, Boolean taskTone, boolean opening, boolean preview, boolean resuming,
                          boolean quickSwitch, int taskNight, int rotation, NavigationTransitionEdge edge,
                          boolean reorients, long order, boolean maySwitchPages, AppJump appJump,
                          OpeningFrame openingFrame) {
        SurfaceControl parent() { return attachment == null ? leash : attachment.anchor.layer; }

        boolean opensTask() {
            return opening && taskId >= 0 && !quickSwitch && !reorients && appJump == null;
        }

        boolean returnsFrom(Target previous) {
            return !opening && previous.opening && sameTask(previous);
        }

        private boolean sameTask(Target previous) {
            return taskId == previous.taskId && (taskId >= 0 || java.util.Objects.equals(activity, previous.activity));
        }

        boolean reverses(Target previous) {
            return sameTask(previous) && opening != previous.opening && !quickSwitch && !previous.quickSwitch;
        }

        boolean opensWhileClosing(Target previous) {
            return opening && !previous.opening && !previous.preview && taskId != previous.taskId;
        }

        boolean sharesAnchor(Target other) {
            return attachment != null && other.attachment != null && attachment.anchor == other.attachment.anchor;
        }
    }

    private record ClosingWindow(int taskId, ComponentName activity, SurfaceControl leash, CardAttachment attachment) { }

    private static final class OpeningFrame {
        boolean watching, committed, external;
        NavigationPlayingTransitions transitions;
    }

    private static final class AppJump {
        final ClosingWindow closing;
        IBinder pendingPageCheck;
        SurfaceControl outgoingLayer;

        AppJump(ClosingWindow closing) { this.closing = closing; }
    }

    private static final class CardAnchor {
        final SurfaceControl layer;
        final boolean excludedFromSnapshots;
        private int owners = 1;

        CardAnchor(SurfaceControl layer, boolean excludedFromSnapshots) {
            this.layer = layer;
            this.excludedFromSnapshots = excludedFromSnapshots;
        }

        synchronized boolean retain() {
            if (owners == 0 || !layer.isValid()) return false;
            owners++;
            return true;
        }

        synchronized boolean release() { return --owners == 0; }
    }

    static final class CardAttachment {
        final CardAnchor anchor;
        final NavigationCardCrop.Registration registration;
        private final Looper shell;
        final SurfaceControl flat;
        SurfaceControl flatBuffer;
        final boolean geometric;
        private volatile StagedHandle stagedHandle;
        private boolean retired;

        CardAttachment(CardAnchor anchor, NavigationCardCrop.Registration registration, SurfaceControl flat,
                       boolean geometric) {
            this.anchor = anchor;
            this.registration = registration;
            shell = registration == null ? null : Looper.myLooper();
            this.flat = flat;
            this.geometric = geometric;
        }

        synchronized boolean beginRetirement() {
            if (retired) return false;
            retired = true;
            return true;
        }

        synchronized boolean stage(StagedHandle layer) {
            if (retired || stagedHandle != null) return false;
            stagedHandle = layer;
            return true;
        }

        synchronized boolean isRetired() { return retired; }

        void clearRegistration(Handler ui, Consumer<Throwable> report, Runnable release) {
            if (shell == null) {
                release.run();
                return;
            }
            // Shell can still be parcelling both bundles when the UI abandons a launch.
            // Keep the surfaces in the carrier alive until Shell has removed its keys.
            Runnable clear = () -> {
                try {
                    registration.clear();
                } catch (RuntimeException | LinkageError unavailable) {
                    ui.post(() -> report.accept(unavailable));
                } finally {
                    if (ui.getLooper().isCurrentThread()) release.run();
                    else ui.post(release);
                }
            };
            if (shell.isCurrentThread()) clear.run();
            else if (!new Handler(shell).post(clear)) {
                // The Shell queue is shutting down. Never edit its bundles from the UI.
                release.run();
            }
        }

        synchronized StagedHandle takeStagedHandle() {
            StagedHandle layer = stagedHandle;
            stagedHandle = null;
            return layer;
        }
    }
    private record Start(IBinder token, Target target, long deadline) { }
    private record RecentsStart(RunningTaskInfo outgoing, long order, boolean tracksCommit, GestureCard card) { }

    private static final class GestureCard {
        final SurfaceControl parent;
        final CardAttachment attachment;
        final Rect bounds;
        final int taskId;
        SurfaceControl buffer;
        float tone = Float.NaN;
        boolean returning, retired;

        GestureCard(SurfaceControl parent, CardAttachment attachment, Rect bounds, int taskId) {
            this.parent = parent;
            this.attachment = attachment;
            this.bounds = new Rect(bounds);
            this.taskId = taskId;
        }
    }
    private record Handoff(int taskId, float alpha, long expires) { }
    private record PreviewTone(Boolean light, long expires, int nightMode, ComponentName activity) {
        PreviewTone(boolean light, long expires, int nightMode) { this(light, expires, nightMode, null); }
    }
    private record HandleFrame(Rect view, Rect buffer, boolean resting, NavigationTransitionEdge edge,
                               int sourceWidth, int sourceHeight) {
        float lengthScale() { return (edge.vertical() ? view.height() : view.width()) / (float) sourceWidth; }
    }
    record StagedHandle(SurfaceControl layer, HandleFrame frame, OpeningTone tone, float intensity) { }

    private final class OpeningPresentation implements ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        final SurfaceControl layer;
        final View view;
        final ViewTreeObserver observer;
        final int rotation;
        boolean presented;

        OpeningPresentation(SurfaceControl layer, View view, int rotation) {
            this.layer = layer;
            this.view = view;
            observer = view.getViewTreeObserver();
            this.rotation = rotation;
        }

        @Override public boolean onPreDraw() {
            if (openingPresentation == this && !canKeepOpeningPresentation(this)) discardAwaitingRestore();
            return true;
        }

        @Override public void onViewAttachedToWindow(View view) { }

        @Override public void onViewDetachedFromWindow(View view) {
            if (openingPresentation == this) discardAwaitingRestore();
        }
    }
    private record LandingPosition(SurfaceControl parent, int x, int y, int rotation, WeakReference<View> view) { }

    private static final class QuickLanding {
        final SurfaceControl layer, movingAnchor;
        SurfaceControl.Transaction finish;
        final Target target;
        final LandingPosition position;
        final float intensity;
        volatile boolean retired;
        boolean committed;
        Runnable retireMoving;
        IBinder continuingGesture;
        long continuingOrder;

        QuickLanding(SurfaceControl layer, SurfaceControl movingAnchor, SurfaceControl.Transaction finish, Target target,
                     LandingPosition position, float intensity) {
            this.layer = layer;
            this.movingAnchor = movingAnchor;
            this.finish = finish;
            this.target = target;
            this.position = position;
            this.intensity = intensity;
        }
    }

    private record SwitchFrame(HandleFrame frame, Point display, Bitmap current, Bitmap forLight, Bitmap forDark,
                               float currentIntensity, LandingPosition landing) {
        Bitmap bitmap(Boolean light) {
            Bitmap selected = light == null ? current : light ? forLight : forDark;
            return selected == null ? current : selected;
        }

        void recycle() {
            current.recycle();
            if (forLight != null) forLight.recycle();
            if (forDark != null) forDark.recycle();
        }
    }

    private record LauncherSwitchOptions(Method onInfo, Method onChange, Method packageName, Method type,
                                         Method enter, Method exit) {
        static LauncherSwitchOptions resolve(ClassLoader loader, Class<?> info, Class<?> change)
                throws ReflectiveOperationException {
            Class<?> options = Class.forName(info.getName() + "$AnimationOptions", false, loader);
            return new LauncherSwitchOptions(optional(info, options), optional(change, options),
                    method(options, "getPackageName", String.class), method(options, "getType", int.class),
                    method(options, "getEnterResId", int.class), method(options, "getExitResId", int.class));
        }

        private static Method optional(Class<?> owner, Class<?> options) {
            try { return method(owner, "getAnimationOptions", options); }
            catch (NoSuchMethodException unavailable) { return null; }
        }

        boolean isInstantLauncherSwitch(Object info, List<?> changes) throws ReflectiveOperationException {
            if (onInfo != null && matches(onInfo.invoke(info))) return true;
            if (onChange != null) {
                for (Object change : changes) {
                    if (matches(onChange.invoke(change))) return true;
                }
            }
            return false;
        }

        private boolean matches(Object options) throws ReflectiveOperationException {
            return options != null && "com.android.launcher".equals(packageName.invoke(options))
                    && (int) type.invoke(options) == 1
                    && (int) enter.invoke(options) == 0 && (int) exit.invoke(options) == 0;
        }
    }

    private static final class Launch {
        IBinder token;
        final SurfaceControl layer;
        final Target target;
        final float flatAlpha, movingStart;
        final boolean fromQuickSwitch;
        boolean usingFlatCopy;
        boolean pairedAppSwitch;
        Target redirectedOpening;
        final HandleFrame frame;

        Target destination() { return redirectedOpening == null ? target : redirectedOpening; }
        OpeningTone tone;
        Boolean lastOpeningFooter;
        final int openingNight = nightMode();
        float drawnTone;
        final long startedAt = SystemClock.uptimeMillis();
        ValueAnimator toneFade;
        final ValueAnimator animation;
        Runnable timeout;
        float movingAlpha, flatGain = 1f, progress;
        int offsetX, offsetY;
        Boolean backCommitted;
        Launch(IBinder token, Target target, SurfaceControl layer, float flatAlpha, float movingStart,
               boolean fromQuickSwitch, HandleFrame frame, OpeningTone tone, float drawnTone,
               ValueAnimator animation) {
            this.token = token;
            this.target = target;
            this.layer = layer;
            this.flatAlpha = flatAlpha;
            this.movingStart = movingStart;
            this.fromQuickSwitch = fromQuickSwitch;
            this.frame = frame;
            this.tone = tone;
            this.drawnTone = drawnTone;
            movingAlpha = movingStart;
            this.animation = animation;
        }
    }

    private NativeNavigationLaunch(NavigationFollowModule module, ClassLoader loader,
                                   NativeNavigationOverview overview, BooleanSupplier enabled)
            throws ReflectiveOperationException {
        this.module = module;
        snapshotExclusions = new NativeNavigationSnapshotExclusions.Client(loader);
        this.overview = overview;
        this.enabled = enabled;
        Class<?> info = Class.forName("android.window.TransitionInfo", false, loader);
        Class<?> change = Class.forName("android.window.TransitionInfo$Change", false, loader);
        Class<?> task = Class.forName("android.app.TaskInfo", false, loader);
        type = method(info, "getType", int.class);
        infoFlags = method(info, "getFlags", int.class);
        changes = method(info, "getChanges", List.class);
        mode = method(change, "getMode", int.class);
        flags = method(change, "getFlags", int.class);
        taskInfo = method(change, "getTaskInfo", RunningTaskInfo.class);
        leash = method(change, "getLeash", SurfaceControl.class);
        bounds = method(change, "getEndAbsBounds", Rect.class);
        startBounds = method(change, "getStartAbsBounds", Rect.class);
        startRotation = method(change, "getStartRotation", int.class);
        endRotation = method(change, "getEndRotation", int.class);
        fixedRotation = optionalIntMethod(change, "getEndFixedRotation");
        changeStartDisplay = optionalIntMethod(change, "getStartDisplayId");
        changeEndDisplay = optionalIntMethod(change, "getEndDisplayId");
        activityComponent = optionalMethod(change, "getActivityComponent", ComponentName.class);
        independentChange = optionalMethod(info, "isIndependent", boolean.class, change, info);
        Field windowConfig = null;
        Method windowRotation = null;
        try {
            windowConfig = Configuration.class.getField("windowConfiguration");
            windowRotation = optionalIntMethod(windowConfig.getType(), "getRotation");
        } catch (NoSuchFieldException unavailable) { /* TransitionInfo still describes the display rotation. */ }
        windowConfiguration = windowConfig;
        taskWindowRotation = windowRotation;
        display = field(task, "displayId", int.class);
        Field configuration;
        try { configuration = field(task, "configuration", Configuration.class); }
        catch (NoSuchFieldException unavailable) { configuration = null; }
        taskConfiguration = configuration;
        NavigationTaskSnapshotTone reader;
        try { reader = new NavigationTaskSnapshotTone(loader); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { reader = null; }
        snapshots = reader;
        NavigationLaunchFooterTone footer;
        try { footer = new NavigationLaunchFooterTone(loader); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { footer = null; }
        launchFooter = footer;
        activityType = method(task, "getActivityType", int.class);
        windowingMode = method(task, "getWindowingMode", int.class);
        setBuffer = method(SurfaceControl.Transaction.class, "setBuffer", SurfaceControl.Transaction.class,
                SurfaceControl.class, HardwareBuffer.class);
        Method skipScreenshot;
        try {
            skipScreenshot = method(SurfaceControl.Transaction.class, "setSkipScreenshot",
                    SurfaceControl.Transaction.class, SurfaceControl.class, boolean.class);
        } catch (NoSuchMethodException unavailable) {
            skipScreenshot = null;
            module.log(Log.DEBUG, "COSNavigation", "App snapshot exclusion unavailable", unavailable);
        }
        setSkipScreenshot = skipScreenshot;
        bufferLayer = method(SurfaceControl.Builder.class, "setBLASTLayer", SurfaceControl.Builder.class);
        containerLayer = method(SurfaceControl.Builder.class, "setContainerLayer", SurfaceControl.Builder.class);
        Method identity;
        try { identity = method(SurfaceControl.class, "isSameSurface", boolean.class, SurfaceControl.class); }
        catch (NoSuchMethodException unavailable) { identity = null; }
        sameSurface = identity;
        Method viewRoot = null, rootSurface = null;
        try {
            Class<?> root = Class.forName("android.view.ViewRootImpl", false, loader);
            viewRoot = method(View.class, "getViewRootImpl", root);
            rootSurface = method(root, "getSurfaceControl", SurfaceControl.class);
        } catch (ClassNotFoundException | NoSuchMethodException unavailable) { }
        getViewRoot = viewRoot;
        getRootSurface = rootSurface;
        Method burnIn;
        try {
            Class<?> handle = Class.forName(
                    "com.oplus.systemui.navigationbar.gesture.sidegesture.OplusNavigationHandle", false, loader);
            burnIn = method(handle, "getCurrentBurnInMove", float.class);
        } catch (ClassNotFoundException | NoSuchMethodException unavailable) { burnIn = null; }
        burnInTranslation = burnIn;
        NavigationCardCrop.Transport transport;
        try { transport = new NavigationCardCrop.Transport(loader); }
        catch (ReflectiveOperationException | LinkageError unsupported) { transport = null; }
        cropTransport = transport;
        LauncherSwitchOptions quickSwitch;
        try { quickSwitch = LauncherSwitchOptions.resolve(loader, info, change); }
        catch (ReflectiveOperationException | LinkageError unsupported) { quickSwitch = null; }
        launcherSwitchOptions = quickSwitch;
    }

    static NativeNavigationLaunch install(NavigationFollowModule module, ClassLoader loader, ArrayList<HookHandle> hooks,
            NativeNavigationOverview overview, BooleanSupplier enabled) {
        var installed = new ArrayList<HookHandle>();
        try {
            var launch = new NativeNavigationLaunch(module, loader, overview, enabled);
            Class<?> transitions = Class.forName("com.android.wm.shell.transition.Transitions", false, loader);
            Class<?> observer = Class.forName(transitions.getName() + "$TransitionObserver", false, loader);
            Method register = method(transitions, "registerObserver", void.class, observer);
            launch.geometry = NavigationCardCrop.install(module, loader, installed, false);
            launch.installBackResult(loader, installed);
            launch.installFloatingExchange(loader, installed);
            launch.installOpeningRequests(loader, transitions, installed);
            for (var constructor : transitions.getDeclaredConstructors()) {
                installed.add(module.hook(constructor).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    launch.register(loader, register, observer, chain.getThisObject());
                    return result;
                }));
            }
            hooks.addAll(installed);
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.INSTALLED);
            return launch;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            for (var hook : installed) hook.unhook();
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.UNSUPPORTED);
            DiagnosticReporter.failure(POINT, unavailable);
            module.log(Log.DEBUG, "COSNavigation", "Shell app-launch transition unavailable", unavailable);
            return null;
        }
    }

    private void installOpeningRequests(ClassLoader loader, Class<?> transitions, ArrayList<HookHandle> hooks) {
        try {
            Class<?> request = Class.forName("android.window.TransitionRequestInfo", false, loader);
            Method start = method(transitions, "requestStartTransition", void.class, IBinder.class, request);
            Method requestedType = method(request, "getType", int.class);
            Method triggerTask = method(request, "getTriggerTask", RunningTaskInfo.class);
            hooks.add(module.hook(start).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object details = chain.getArg(1);
                if (!enabled.getAsBoolean() || !(chain.getArg(0) instanceof IBinder token) || details == null
                        || !opening((int) requestedType.invoke(details))
                        || !(triggerTask.invoke(details) instanceof RunningTaskInfo task)
                        || display.getInt(task) != Display.DEFAULT_DISPLAY
                        || (int) activityType.invoke(task) != STANDARD
                        || (int) windowingMode.invoke(task) != FULLSCREEN || overview.isFloatingTask(task)
                        || !overview.matchesExternalOpening(token, task.taskId, task.topActivity)) return chain.proceed();
                long order = overview.nextTransitionOrder();
                if (openingRequests.putIfAbsent(token, order) != null) return chain.proceed();
                int taskId = task.taskId;
                ComponentName activity = task.topActivity;
                ui.post(() -> overview.adoptExternalOpening(token, order, taskId, activity));
                boolean accepted = false;
                try {
                    Object result = chain.proceed();
                    accepted = true;
                    return result;
                } finally {
                    if (!accepted) {
                        openingRequests.remove(token);
                        ui.post(() -> overview.finishExternalOpening(token));
                    }
                }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // Firmware without the request callback can still match the ready transition.
        }
    }

    private void installBackResult(ClassLoader loader, ArrayList<HookHandle> installed) {
        try {
            Class<?> controller = Class.forName("com.android.wm.shell.back.BackAnimationController", false, loader);
            Class<?> info = Class.forName("android.window.BackNavigationInfo", false, loader);
            Field current = field(controller, "mBackNavigationInfo", info);
            Method backType = method(info, "getType", int.class);
            Method finish = method(controller, "finishBackNavigation", void.class, boolean.class);
            installed.add(module.hook(finish).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object navigation = current.get(chain.getThisObject());
                if (navigation != null && (int) backType.invoke(navigation) == 1) {
                    boolean committed = (boolean) chain.getArg(0);
                    ui.post(() -> {
                        if (active != null && active.target.preview) active.backCommitted = committed;
                        trace("back to home committed=" + committed);
                    });
                }
                return chain.proceed();
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Predictive back outcome interface unavailable", unavailable);
        }
    }

    private void installFloatingExchange(ClassLoader loader, ArrayList<HookHandle> hooks) {
        try {
            String prefix = "com.android.wm.shell.flexibletask.";
            var util = Class.forName(prefix + "FlexibleTaskTransitionUtils", false, loader);
            var detect = method(util, "isFlexibleExChangeTransition", boolean.class, type.getDeclaringClass());
            if (!java.lang.reflect.Modifier.isStatic(detect.getModifiers())) return;
            String handler = prefix + "FlexibleTaskTransitionHandler";
            var maximized = Class.forName(handler + "$MaximizedAnimationConfig", false, loader);
            var strategy = Class.forName(handler + "$LeashUpdateStrategy", false, loader);
            var holder = Class.forName("com.oplus.flexibletask.animation.SurfaceAnimValueHolder", false, loader);
            var configChange = field(maximized.getSuperclass(), "mChange", taskInfo.getDeclaringClass());
            var configHolder = field(maximized.getSuperclass(), "mLeashHolder", holder);
            var x = method(holder, "getX", float.class);
            var y = method(holder, "getY", float.class);
            var width = method(holder, "getCrop", float.class);
            var height = method(holder, "getCropH", float.class);
            var update = method(strategy, "onUpdate", void.class, maximized, SurfaceControl.Transaction.class);
            hooks.add(module.hook(update).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                var exchange = floatingExchange.get();
                Object config = chain.getArg(0);
                if (exchange != null && exchange.footer != null && exchange.change == configChange.get(config)) {
                    Object value = configHolder.get(config);
                    float left = (float) x.invoke(value), top = (float) y.invoke(value);
                    float right = left + (float) width.invoke(value), bottom = top + (float) height.invoke(value);
                    float coverage = floatingExchangeFooterCoverage(exchange.footer, left, top, right, bottom);
                    if (exchange.coverage != coverage) {
                        exchange.coverage = coverage;
                        ui.post(() -> {
                            if (floatingExchange.get() == exchange)
                                overview.floatingExchangeFooter(exchange.token, coverage);
                        });
                    }
                }
                return chain.proceed();
            }));
            isFloatingExchange = detect;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // Without the verified native animation callback the stock tint owns this transition.
        }
    }

    static float floatingExchangeFooterCoverage(Rect footer, float left, float top, float right, float bottom) {
        if (footer.isEmpty() || !Float.isFinite(left) || !Float.isFinite(top)
                || !Float.isFinite(right) || !Float.isFinite(bottom)) return 0f;
        float width = Math.max(0f, Math.min(right, footer.right) - Math.max(left, footer.left));
        float height = Math.max(0f, Math.min(bottom, footer.bottom) - Math.max(top, footer.top));
        return (width / footer.width()) * (height / footer.height());
    }

    private void observeFloatingExchange(IBinder token, Object info, SurfaceControl.Transaction finish)
            throws ReflectiveOperationException {
        RunningTaskInfo source = null, destination = null;
        Object destinationChange = null;
        Rect sourceBounds = null, destinationBounds = null;
        for (Object change : (List<?>) changes.invoke(info)) {
            if ((int) mode.invoke(change) != CHANGE) continue;
            var task = (RunningTaskInfo) taskInfo.invoke(change);
            if (task == null || task.topActivity == null || display.getInt(task) != Display.DEFAULT_DISPLAY
                    || (int) activityType.invoke(task) != STANDARD) continue;
            if (overview.isFloatingTask(task)) {
                if (source != null) return;
                source = task;
                sourceBounds = (Rect) startBounds.invoke(change);
            } else if ((int) windowingMode.invoke(task) == FULLSCREEN) {
                if (destination != null) return;
                destination = task;
                destinationChange = change;
                destinationBounds = (Rect) bounds.invoke(change);
            }
        }
        if (source == null || destination == null || source.taskId == destination.taskId
                || destinationBounds == null || destinationBounds.isEmpty() || !destinationBounds.equals(sourceBounds))
            return;
        var exchange = new FloatingExchange(token, overview.nextTransitionOrder(), destinationChange, source, destination,
                (SurfaceControl) leash.invoke(destinationChange), new Rect(destinationBounds));
        var previous = floatingExchange.getAndSet(exchange);
        ui.post(() -> {
            if (previous != null) overview.finishFloatingExchange(previous.token, false);
            beginFloatingExchange(exchange);
        });
        if (finish != null) {
            try {
                finish.addTransactionCommittedListener(ui::post, () -> finishFloatingExchange(exchange, true));
                exchange.tracksCommit = true;
            } catch (RuntimeException | LinkageError unavailable) {
                // Older transactions can still finish through the transition observer.
            }
        }
    }

    private void beginFloatingExchange(FloatingExchange exchange) {
        if (floatingExchange.get() != exchange || overview.supersededByHome(exchange.order)) return;
        View handle = overview.renderedHandle();
        if (handle == null || handle.getDisplay() == null) return;
        Point dimensions = new Point();
        handle.getDisplay().getRealSize(dimensions);
        Rect displayBounds = new Rect(0, 0, dimensions.x, dimensions.y);
        if (!displayBounds.equals(exchange.displayBounds)) return;
        var frame = handleFrame(handle, displayBounds, dimensions, true);
        if (frame == null) return;
        Rect painted = module.restingHandlePaintBounds(handle, frame.view);
        if (painted == null || !painted.intersect(frame.buffer)) return;
        var source = exchange.source;
        var destination = exchange.destination;
        int systemNight = nightMode();
        int taskNight = floatingTaskNight(destination, systemNight);
        float sourceTone = overview.departureTone(source.taskId, source.topActivity);
        if (!Float.isFinite(sourceTone) && floatingTaskNight(source, systemNight) == systemNight)
            sourceTone = toneIntensity(settledTone(source.taskId, source.topActivity));
        float destinationTone = taskNight == systemNight
                ? toneIntensity(settledTone(destination.taskId, destination.topActivity)) : Float.NaN;
        overview.beginFloatingExchange(exchange.token, destination.taskId, destination.topActivity,
                Float.isFinite(sourceTone) ? sourceTone : overview.nativeHandleTone(), destinationTone);
        exchange.footer = painted;
        int rotation = handle.getDisplay().getRotation();
        if (!Float.isFinite(destinationTone) && snapshots != null) {
            CompletableFuture.supplyAsync(() -> snapshots.read(destination.taskId, destination.topActivity, taskNight, rotation))
                    .whenComplete((light, error) -> ui.post(() -> acceptFloatingTone(exchange, systemNight, light, error, false)));
        }
        if (launchFooter != null && exchange.destinationSurface != null) {
            Rect area = NavigationLaunchFooterTone.region(frame.buffer, displayBounds);
            if (!area.isEmpty())
                CompletableFuture.supplyAsync(() -> launchFooter.read(exchange.destinationSurface, area, null))
                        .whenComplete((light, error) -> ui.post(() -> acceptFloatingTone(exchange, systemNight, light, error, true)));
        }
    }

    private int floatingTaskNight(RunningTaskInfo task, int systemNight) {
        try {
            if (taskConfiguration != null && taskConfiguration.get(task) instanceof Configuration configuration) {
                int mode = configuration.uiMode & Configuration.UI_MODE_NIGHT_MASK;
                if (mode != Configuration.UI_MODE_NIGHT_UNDEFINED) return mode;
            }
        } catch (IllegalAccessException unavailable) { /* Fall back to the current display configuration. */ }
        return systemNight;
    }

    private static float toneIntensity(Boolean light) { return light == null ? Float.NaN : light ? 1f : 0f; }

    private void acceptFloatingTone(FloatingExchange exchange, int systemNight, Boolean light, Throwable error, boolean live) {
        if (floatingExchange.get() == exchange && nightMode() == systemNight && error == null && light != null)
            overview.floatingExchangeDestinationTone(exchange.token, light, live);
    }

    private void finishFloatingExchange(FloatingExchange exchange, boolean completed) {
        boolean ownsTransition = floatingExchange.compareAndSet(exchange, null);
        overview.finishFloatingExchange(exchange.token, completed && ownsTransition && !overview.supersededByHome(exchange.order));
    }

    private void stopFloatingExchange(IBinder token, boolean completed) {
        var exchange = floatingExchange.get();
        if (exchange != null && exchange.token.equals(token) && (!completed || !exchange.tracksCommit))
            ui.post(() -> finishFloatingExchange(exchange, completed));
    }

    private void cancelEarlierFloatingExchange(long order) {
        var exchange = floatingExchange.get();
        if (exchange != null && exchange.order < order) finishFloatingExchange(exchange, false);
    }

    private void register(ClassLoader loader, Method register, Class<?> observer, Object shell)
            throws ReflectiveOperationException {
        if (registeredShells.contains(shell)) return;
        var transitions = NavigationPlayingTransitions.resolve(shell);
        // These targets belong to this Shell executor. View and layer work stays on SystemUI's UI thread.
        Map<IBinder, Target> queued = new HashMap<>();
        Map<IBinder, RecentsStart> recents = new HashMap<>();
        Map<IBinder, QuickLanding> quickLandings = new WeakHashMap<>();
        Map<IBinder, SurfaceControl.Transaction> finishTransactions = new WeakHashMap<>();
        var callback = Proxy.newProxyInstance(loader, new Class<?>[]{observer}, (proxy, call, args) -> {
            switch (call.getName()) {
                case "onTransitionReady" -> {
                    if (enabled.getAsBoolean() || overview.tracksUnlockDestination()) {
                        if (args[3] instanceof SurfaceControl.Transaction finish)
                            finishTransactions.put((IBinder) args[0], finish);
                        try {
                            IBinder token = (IBinder) args[0];
                            Object info = args[1];
                            int kind = (int) type.invoke(info), bits = (int) infoFlags.invoke(info);
                            if (overview.holdsQuickSwitchBottom() && defaultDisplayTurns(info))
                                ui.post(overview::rotateQuickSwitchBottom);
                            if (kind == KEYGUARD_GOING_AWAY || (bits & KEYGUARD_GOING_AWAY_FLAG) != 0) {
                                boolean toHome = opensHome(info);
                                ui.post(() -> overview.observeUnlockTransition(token, toHome));
                            } else if (!enabled.getAsBoolean()) {
                                return null;
                            } else if (isFloatingExchange != null && Boolean.TRUE.equals(isFloatingExchange.invoke(null, info))) {
                                observeFloatingExchange(token, info, (SurfaceControl.Transaction) args[3]);
                            } else if (kind == COLOR_OS_RECENTS) {
                                long order = overview.nextTransitionOrder();
                                Object outgoing = leavingFullscreenChange(info);
                                RunningTaskInfo task = outgoing == null ? null : (RunningTaskInfo) taskInfo.invoke(outgoing);
                                recents.put(token, new RecentsStart(task, order,
                                        observeCarrierFinish(token, (SurfaceControl.Transaction) args[3]),
                                        prepareGestureCard(outgoing, task, (SurfaceControl.Transaction) args[2])));
                            } else if (kind == PREPARE_BACK
                                    || (opening(kind) || closing(kind)) && (bits & SKIP_TRANSITION_FLAGS) == 0) {
                                Long requestedOrder = openingRequests.remove(token);
                                long order = requestedOrder == null ? overview.nextTransitionOrder() : requestedOrder;
                                boolean instant = kind == TO_FRONT && launcherSwitchOptions != null
                                        && launcherSwitchOptions.isInstantLauncherSwitch(info, (List<?>) changes.invoke(info));
                                boolean fromRecents = kind == TO_FRONT && recentsOwner != null
                                        && overview.canStageQuickSwitch();
                                Kind openMotion = fromRecents || instant && overview.canStageQuickSwitch()
                                        ? Kind.QUICK_SWITCH : overview.openingMotion();
                                Target target = target(info, (SurfaceControl.Transaction) args[2], kind, queued.values(),
                                        openMotion, order);
                                trace("ready kind=" + kind + " flags=" + bits + " target=" + (target != null));
                                if (target != null) {
                                    target.openingFrame.transitions = transitions;
                                    boolean redirectCandidate = markOpeningRedirect(target, queued.values());
                                    queued.put(token, target);
                                    boolean quick = openMotion == Kind.QUICK_SWITCH;
                                    boolean external = target.opening
                                            && overview.matchesExternalOpening(token, target.taskId, target.activity);
                                    target.openingFrame.external = external;
                                    if (external || target.appJump != null) {
                                        var start = (SurfaceControl.Transaction) args[2];
                                        var finish = (SurfaceControl.Transaction) args[3];
                                        if (target.appJump != null)
                                            geometry.watchAppFrames(target.appJump.closing.leash, start, finish, null);
                                        target.openingFrame.watching = geometry != null && target.attachment != null
                                                && geometry.watchAppFrames(target.leash, start, finish,
                                                        () -> appFrameCommitted(target));
                                    }
                                    if (external) ui.post(() ->
                                            overview.adoptExternalOpening(token, target.order, target.taskId, target.activity));
                                    boolean stageOpening = target.opening && target.attachment != null && (quick || target.attachment.geometric)
                                            && target.appJump == null && !external && !redirectCandidate
                                            && appSwitchScope(target) == NativeNavigationOverview.AppSwitchScope.DISTINCT;
                                    if (stageOpening) {
                                        var start = (SurfaceControl.Transaction) args[2];
                                        stageCachedHandle(target, start, quick);
                                        if (quick) {
                                            QuickLanding landing = stageQuickLanding(target, start,
                                                    (SurfaceControl.Transaction) args[3]);
                                            if (landing != null) quickLandings.put(token, landing);
                                        }
                                    }
                                    if (stageOpening && !quick) {
                                        // On a cold start the cached buffer can be absent. Prepare
                                        // the live one while Launcher binds the crop.
                                        ui.post(() -> requestStart(token, target));
                                    } else if (kind == TO_FRONT && target.opening) {
                                        ui.post(() -> {
                                            if (!instant && quick && recentsOwner != null && overview.isDirectAppSwitch())
                                                requestStart(recentsOwner, target);
                                            else if (target.attachment != null && target.attachment.stagedHandle != null)
                                                requestStart(token, target);
                                        });
                                    } else if (target.opening && target.attachment != null
                                            && target.attachment.stagedHandle != null) {
                                        ui.post(() -> requestStart(token, target));
                                    }
                                }
                            }
                        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                            report(unavailable);
                        }
                    }
                }
                case "onTransitionStarting" -> {
                    IBinder token = (IBinder) args[0];
                    Target target = queued.get(token);
                    // Queue the first buffer with the start of the animation, before the compositor
                    // acknowledges Shell's start transaction.
                    if (target != null) ui.post(() -> requestStart(token, target));
                    RecentsStart start = recents.get(token);
                    if (start != null) ui.post(() -> startNativeRecents(token, start));
                }
                case "onTransitionMerged" -> {
                    IBinder token = (IBinder) args[0];
                    stopFloatingExchange(token, false);
                    Target target = queued.remove(token);
                    RecentsStart gesture = recents.remove(token);
                    IBinder playing = (IBinder) args[1];
                    finishTransactions.remove(token);
                    QuickLanding movedLanding = quickLandings.remove(token);
                    if (movedLanding != null) {
                        SurfaceControl.Transaction playingFinish = finishTransactions.get(playing);
                        if (playingFinish != null) {
                            movedLanding.finish = playingFinish;
                            QuickLanding previous = quickLandings.put(playing, movedLanding);
                            if (previous != null) ui.post(() -> removeQuickLanding(previous));
                        } else ui.post(() -> removeQuickLanding(movedLanding));
                    }
                    ui.post(() -> {
                        overview.finishUnlockTransition(token, false);
                        overview.moveExternalOpening(token, playing);
                        if (gesture != null) finishNativeRecents(token, gesture.card);
                        clearWaiting(token, target);
                        for (Launch exit : departing)
                            if (exit.token.equals(token)) exit.token = playing;
                        // A new app leash can merge under the same running transition token.
                        if (target != null) {
                            if (!retainMergedOpening(playing, target)) requestStart(playing, target);
                        } else if (active != null && active.token.equals(token)) finish(active, false);
                    });
                }
                case "onTransitionFinished" -> {
                    IBinder token = (IBinder) args[0];
                    Target target = queued.remove(token);
                    RecentsStart gesture = recents.remove(token);
                    boolean completed = !Boolean.TRUE.equals(args[1]);
                    openingRequests.remove(token);
                    SurfaceControl.Transaction finish = finishTransactions.remove(token);
                    boolean external = target != null && target.openingFrame.external || overview.hasExternalOpening(token);
                    boolean releasesExternalOnCommit = external && completed && onShellFinish(finish,
                            () -> overview.finishExternalOpening(token));
                    stopFloatingExchange(token, completed);
                    QuickLanding landing = quickLandings.remove(token);
                    boolean revealLanding = completed && showQuickLanding(landing);
                    boolean reversing = target != null
                            && queued.values().stream().anyMatch(next -> next.reverses(target));
                    // Shell reports completion immediately before applying the finish transaction.
                    ui.post(() -> {
                        if (revealLanding) beginQuickLanding(landing);
                        else if (landing != null) removeQuickLanding(landing);
                        overview.finishUnlockTransition(token, completed);
                        if (!completed) overview.finishExternalOpening(token);
                        else if (external && !releasesExternalOnCommit) overview.finishExternalOpeningOnDraw(token);
                        if (gesture != null) finishNativeRecents(token, gesture.card);
                        clearWaiting(token, null);
                        for (Launch exit : List.copyOf(departing))
                            if (exit.token.equals(token)) finishDeparting(exit);
                        Launch current = active;
                        if (target != null && (current == null || current.target != target)) {
                            if (revealLanding && landing.target == target) retireQuickMoving(landing, () -> retireAnchor(target));
                            else retireAnchor(target);
                        }
                        if (current != null && current.token.equals(token)) {
                            if (reversing && current.target == target) awaitReversal(current, completed);
                            else finish(current, completed);
                        } else if (enabled.getAsBoolean() && current == null && waiting == null && completed && target != null
                                && !target.opening && !target.preview) overview.finishHomeWithoutLaunch(token, target.order);
                    });
                }
                case "hashCode" -> { return System.identityHashCode(proxy); }
                case "equals" -> { return proxy == args[0]; }
                case "toString" -> { return "GestureHandleLaunchObserver"; }
                default -> { }
            }
            return null;
        });
        register.invoke(shell, callback);
        registeredShells.add(shell);
    }

    private Target target(Object info, SurfaceControl.Transaction transaction, int kind, Iterable<Target> queued,
                          Kind openMotion, long order)
            throws ReflectiveOperationException {
        boolean preview = kind == PREPARE_BACK;
        boolean toHome = opensHome(info);
        if (preview && !toHome) return null;
        boolean displayTurns = false;
        Object selected = null;
        Object selectedActivity = null;
        boolean ambiguousActivity = false;
        RunningTaskInfo selectedTask = null;
        boolean canPair = !toHome && !preview && openMotion == Kind.OPEN_HOME && recentsOwner == null
                && geometry != null && cropTransport != null && independentChange != null;
        for (Object change : (List<?>) changes.invoke(info)) {
            int bits = (int) flags.invoke(change);
            // WILL_IME_SHOWN describes the destination app. An accompanying
            // INPUT_METHOD change has its own leash and must never become our target.
            if (!toHome && (bits & INPUT_METHOD) != 0) continue;
            if (toHome && (bits & (INPUT_METHOD | WILL_IME_SHOWN)) != 0) return null;
            if ((bits & DISPLAY_CHANGE) != 0) {
                int fromDisplay = rotation(changeStartDisplay, change), toDisplay = rotation(changeEndDisplay, change);
                if (preview || !NavigationTransitionEdge.quarterTurn((int) startRotation.invoke(change),
                        (int) endRotation.invoke(change)) || fromDisplay > Display.DEFAULT_DISPLAY
                        || toDisplay > Display.DEFAULT_DISPLAY) return null;
                displayTurns = true;
                continue;
            }
            int direction = (int) mode.invoke(change);
            if (!(toHome ? closing(direction) || preview && isBackPreviewSource(direction, bits)
                    : opening(direction) || opening(kind) && isAppResuming(direction, bits)))
                continue;
            var task = (RunningTaskInfo) taskInfo.invoke(change);
            if (task == null) {
                if (canPair && activityComponent != null && opening(direction)
                        && (bits & SKIP_APP_FLAGS) == 0 && isIndependent(info, change)
                        && activityComponent.invoke(change) instanceof ComponentName
                        && isFullscreenWindow(change, (Rect) bounds.invoke(change))) {
                    ambiguousActivity |= selectedActivity != null;
                    selectedActivity = change;
                }
                continue;
            }
            if (display.getInt(task) != Display.DEFAULT_DISPLAY || (int) activityType.invoke(task) != STANDARD
                    || (int) windowingMode.invoke(task) != FULLSCREEN || (bits & SKIP_APP_FLAGS) != 0
                    || selected != null) return null;
            int from = (int) startRotation.invoke(change), to = (int) endRotation.invoke(change);
            if (from != to && (preview || !NavigationTransitionEdge.quarterTurn(from, to))) return null;
            selected = change;
            selectedTask = task;
        }
        if (selected == null && !ambiguousActivity) selected = selectedActivity;
        if (selected == null) return null;
        var surface = (SurfaceControl) leash.invoke(selected);
        var frame = new Rect((Rect) (toHome ? startBounds : bounds).invoke(selected));
        int taskId = selectedTask == null ? -1 : selectedTask.taskId;
        ComponentName activity = selectedTask == null
                ? (ComponentName) activityComponent.invoke(selected) : selectedTask.topActivity;
        Configuration configuration = taskConfiguration == null || selectedTask == null ? null
                : (Configuration) taskConfiguration.get(selectedTask);
        int coordinateRotation = (int) (toHome ? startRotation : endRotation).invoke(selected);
        int fixed = toHome ? -1 : rotation(fixedRotation, selected);
        int reportedRotation = fixed;
        if (!NavigationTransitionEdge.knownRotation(reportedRotation) && configuration != null && windowConfiguration != null)
            reportedRotation = rotation(taskWindowRotation, windowConfiguration.get(configuration));
        boolean landscapeContent = (configuration != null && configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                || NavigationTransitionEdge.quarterTurn(coordinateRotation, fixed);
        var edge = NavigationTransitionEdge.forTask(frame, landscapeContent, coordinateRotation, reportedRotation);
        boolean reorients = displayTurns || edge.vertical() || NavigationTransitionEdge.quarterTurn(
                (int) startRotation.invoke(selected), (int) endRotation.invoke(selected));
        boolean quickSwitch = !toHome && openMotion == Kind.QUICK_SWITCH;
        int taskRotation = NavigationTransitionEdge.knownRotation(reportedRotation) ? reportedRotation : coordinateRotation;
        if (!toHome && (quickSwitch || overview.holdsQuickSwitchBottom()
                || recentsOwner != null && overview.canStageQuickSwitch())) {
            int sourceRotation = recentsStartRotation;
            if (!NavigationTransitionEdge.knownRotation(sourceRotation)) sourceRotation = (int) startRotation.invoke(selected);
            if (reorients || NavigationTransitionEdge.quarterTurn(sourceRotation, taskRotation)
                    || quickSwitchChangesOrientation(frame, configuration)) {
                if (overview.holdsQuickSwitchBottom()) ui.post(overview::rotateQuickSwitchBottom);
                // The rotation-aware system handle follows the gesture's original edge.
                // A task-owned copy here can outlive that edge and jump during native restore.
                trace("kept native quick switch handle across orientations");
                return null;
            }
            if (overview.holdsQuickSwitchBottom()) return null;
        }
        ClosingWindow closing = canPair && !reorients && activity != null && surface != null && surface.isValid()
                && opening((int) mode.invoke(selected)) && isIndependent(info, selected)
                && (selectedTask == null || !overview.isFloatingTask(selectedTask))
                && isFullscreenWindow(selected, frame)
                ? findClosingWindow(info, selected, surface, frame, coordinateRotation, transaction) : null;
        if (selectedTask == null && closing == null) return null;
        CardAttachment attachment = null;
        if (cropTransport != null && surface != null && surface.isValid() && !frame.isEmpty()) {
            CardAnchor inherited = toHome ? retainOpeningAnchor(queued, taskId, surface, frame, edge) : null;
            attachment = attachCardEdge(selected, surface, frame, inherited, transaction, !toHome,
                    toHome ? Kind.CLOSE_HOME : openMotion, edge);
        }
        if (attachment == null && closing != null) {
            ClosingWindow unused = closing;
            ui.post(() -> retireAttachment(unused.attachment));
            closing = null;
        }
        if (selectedTask == null && closing == null) return null;
        boolean resuming = !toHome && isAppResuming((int) mode.invoke(selected), (int) flags.invoke(selected));
        int night = configuration != null
                ? configuration.uiMode & Configuration.UI_MODE_NIGHT_MASK : nightMode();
        return new Target(surface, attachment, frame, taskId, activity, selectedTask == null ? null : taskTone(selectedTask),
                !toHome, preview, resuming, quickSwitch, night, taskRotation, edge, reorients, order,
                !toHome && !preview && !reorients && openMotion == Kind.OPEN_HOME && recentsOwner == null
                        && (selectedTask == null || !overview.isFloatingTask(selectedTask)),
                closing == null ? null : new AppJump(closing), new OpeningFrame());
    }

    private ClosingWindow findClosingWindow(Object info, Object opening, SurfaceControl entering, Rect frame,
                                            int rotation, SurfaceControl.Transaction transaction)
            throws ReflectiveOperationException {
        Object selected = null;
        int taskId = -1;
        ComponentName activity = null;
        for (Object change : (List<?>) changes.invoke(info)) {
            if (change == opening || !closing((int) mode.invoke(change)) || !isIndependent(info, change)
                    || ((int) flags.invoke(change) & (SKIP_APP_FLAGS | INPUT_METHOD)) != 0
                    || !frame.equals(startBounds.invoke(change)) || rotation(startRotation, change) != rotation
                    || !isFullscreenWindow(change, frame)) continue;
            var task = (RunningTaskInfo) taskInfo.invoke(change);
            if (task != null && (display.getInt(task) != Display.DEFAULT_DISPLAY || (int) activityType.invoke(task) != STANDARD
                    || (int) windowingMode.invoke(task) != FULLSCREEN || overview.isFloatingTask(task))) continue;
            var component = task != null ? task.topActivity
                    : activityComponent == null ? null : (ComponentName) activityComponent.invoke(change);
            if (component == null) continue;
            if (selected != null) return null;
            selected = change;
            taskId = task == null ? -1 : task.taskId;
            activity = component;
        }
        if (selected == null || !(leash.invoke(selected) instanceof SurfaceControl surface) || !surface.isValid()
                || surface == entering || sameSurface != null && (boolean) sameSurface.invoke(surface, entering)) return null;
        var attachment = attachCardEdge(selected, surface, frame, null, transaction, false, Kind.CLOSE_HOME,
                NavigationTransitionEdge.BOTTOM);
        return attachment == null ? null : new ClosingWindow(taskId, activity, surface, attachment);
    }

    private boolean isIndependent(Object info, Object change) throws ReflectiveOperationException {
        return (boolean) independentChange.invoke(null, change, info);
    }

    private boolean isFullscreenWindow(Object change, Rect area) throws ReflectiveOperationException {
        Point size;
        synchronized (switchFrameLock) {
            if (quickSwitchFrame == null) return false;
            size = quickSwitchFrame.display;
        }
        int before = rotation(startRotation, change), after = rotation(endRotation, change);
        int fixed = rotation(fixedRotation, change);
        return rotation(changeStartDisplay, change) == Display.DEFAULT_DISPLAY
                && rotation(changeEndDisplay, change) == Display.DEFAULT_DISPLAY
                && NavigationTransitionEdge.knownRotation(before) && before == after
                && (!NavigationTransitionEdge.knownRotation(fixed) || fixed == after)
                && area != null && area.left == 0 && area.top == 0 && usesCurrentDisplay(area, size);
    }

    private NativeNavigationOverview.AppSwitchScope appSwitchScope(Target target) {
        if (!target.maySwitchPages) return NativeNavigationOverview.AppSwitchScope.DISTINCT;
        var closing = target.appJump == null ? null : target.appJump.closing;
        return overview.appSwitchScope(target.taskId, target.activity,
                closing == null ? -1 : closing.taskId, closing == null ? null : closing.activity);
    }

    private void appFrameCommitted(Target target) {
        target.openingFrame.committed = true;
        var jump = target.appJump;
        if (jump != null && jump.pendingPageCheck != null) {
            var token = jump.pendingPageCheck;
            jump.pendingPageCheck = null;
            requestStart(token, target);
        } else if (waiting != null && waiting.target == target) start(waiting);
    }

    private boolean quickSwitchChangesOrientation(Rect bounds, Configuration configuration) {
        synchronized (switchFrameLock) {
            if (quickSwitchFrame == null) return false;
            Point size = quickSwitchFrame.display;
            int source = NavigationTransitionEdge.orientation(size.x, size.y);
            return NavigationTransitionEdge.differentOrientations(source,
                    NavigationTransitionEdge.orientation(bounds.width(), bounds.height()))
                    || configuration != null
                    && NavigationTransitionEdge.differentOrientations(source, configuration.orientation);
        }
    }

    private boolean defaultDisplayTurns(Object info) throws ReflectiveOperationException {
        for (Object change : (List<?>) changes.invoke(info)) {
            if (((int) flags.invoke(change) & DISPLAY_CHANGE) != 0
                    && rotation(changeStartDisplay, change) <= Display.DEFAULT_DISPLAY
                    && rotation(changeEndDisplay, change) <= Display.DEFAULT_DISPLAY
                    && NavigationTransitionEdge.quarterTurn((int) startRotation.invoke(change), (int) endRotation.invoke(change)))
                return true;
        }
        return false;
    }

    private static Method optionalIntMethod(Class<?> owner, String name) {
        return optionalMethod(owner, name, int.class);
    }

    private static Method optionalMethod(Class<?> owner, String name, Class<?> result, Class<?>... params) {
        try { return method(owner, name, result, params); }
        catch (NoSuchMethodException unavailable) { return null; }
    }

    private static int rotation(Method getter, Object owner) throws ReflectiveOperationException {
        return getter == null || owner == null ? -1 : (int) getter.invoke(owner);
    }

    private Boolean taskTone(RunningTaskInfo task) throws IllegalAccessException {
        Boolean background = cropTransport == null ? null
                : NavigationCardCrop.taskNavigationTone(cropTransport.taskExtras, task);
        if (background == null && task.taskDescription != null)
            background = NavigationAppearance.lightOpaqueBackground(task.taskDescription.getNavigationBarColor());
        return background;
    }

    private CardAnchor retainOpeningAnchor(Iterable<Target> queued, int taskId, SurfaceControl surface, Rect bounds,
                                           NavigationTransitionEdge edge)
            throws ReflectiveOperationException {
        for (Target opening : queued) {
            if (!opening.opening || opening.taskId != taskId || opening.attachment == null || opening.attachment.isRetired()
                    || !opening.bounds.equals(bounds) || opening.edge != edge || !opening.leash.isValid()) continue;
            if (surface != opening.leash
                    && (sameSurface == null || !(boolean) sameSurface.invoke(surface, opening.leash))) continue;
            CardAnchor anchor = opening.attachment.anchor;
            if (anchor.retain()) return anchor;
        }
        return null;
    }

    private CardAttachment attachCardEdge(Object target, SurfaceControl surface, Rect bounds,
                                          CardAnchor inherited, SurfaceControl.Transaction transaction,
                                          boolean opening, Kind kind, NavigationTransitionEdge edge) {
        CardAnchor anchor = inherited;
        SurfaceControl flat = null;
        NavigationCardCrop.Registration registration = null;
        boolean geometric = geometry != null && enabled.getAsBoolean();
        try {
            if (anchor == null) {
                String name = kind == null ? NavigationCardCrop.RECENTS_CARRIER : NativeNavigationSnapshotExclusions.ANCHOR;
                var builder = new SurfaceControl.Builder().setName(name)
                        .setParent(surface).setHidden(false);
                containerLayer.invoke(builder);
                SurfaceControl layer = builder.build();
                anchor = new CardAnchor(layer, snapshotExclusions.register(layer));
                transaction.setLayer(anchor.layer, Integer.MAX_VALUE).setVisibility(anchor.layer, true);
                if (geometric && opening && kind != Kind.QUICK_SWITCH)
                    transaction.setAlpha(anchor.layer, 0f);
            }
            if (geometric && getRootSurface != null && opening && kind != Kind.QUICK_SWITCH) {
                var builder = new SurfaceControl.Builder().setName("COSGestureHandleOpeningRest");
                containerLayer.invoke(builder);
                flat = builder.build();
            }
            if (geometry != null) geometry.track(surface, anchor.layer, flat, bounds, geometric ? kind : null, edge);
            // The preview can inherit the app's crop from the opening animation.
            // Keep the already-positioned layer on that exact task surface.
            // Without a Shell queue we cannot safely withdraw a published carrier.
            if (Looper.myLooper() != null)
                registration = cropTransport.attach(target, anchor.layer, flat, bounds, opening, geometric ? kind : null, edge);
            return new CardAttachment(anchor, registration, flat, geometric);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            if (registration != null) registration.clear();
            if (flat != null) removeLayer(flat);
            if (anchor != null && anchor.release()) removeCardAnchor(anchor);
            report(unavailable);
            return null;
        }
    }

    static boolean isBackPreviewSource(int mode, int flags) {
        return mode == CHANGE && (flags & BACK_GESTURE_ANIMATED) != 0;
    }

    static boolean isAppResuming(int mode, int flags) {
        // ColorOS can amend the front task while its preceding Recents animation is still running.
        return mode == CHANGE && (flags & MOVED_TO_TOP) != 0;
    }

    private boolean opensHome(Object info) throws ReflectiveOperationException {
        for (Object change : (List<?>) changes.invoke(info)) {
            var task = (RunningTaskInfo) taskInfo.invoke(change);
            if (task != null && display.getInt(task) == Display.DEFAULT_DISPLAY && (int) activityType.invoke(task) == HOME
                    && opening((int) mode.invoke(change))) return true;
        }
        return false;
    }

    private Object leavingFullscreenChange(Object info) throws ReflectiveOperationException {
        for (Object change : (List<?>) changes.invoke(info)) {
            if (!closing((int) mode.invoke(change))) continue;
            var task = (RunningTaskInfo) taskInfo.invoke(change);
            if (task != null && display.getInt(task) == Display.DEFAULT_DISPLAY && (int) activityType.invoke(task) == STANDARD
                    && (int) windowingMode.invoke(task) == FULLSCREEN) return change;
        }
        return null;
    }

    private static boolean opening(int mode) { return mode == OPEN || mode == TO_FRONT; }
    private static boolean closing(int mode) { return mode == 2 || mode == 4; }

    private boolean markOpeningRedirect(Target next, Iterable<Target> queued) throws ReflectiveOperationException {
        if (geometry == null || next.attachment == null || next.attachment.registration == null) return false;
        Target source = null;
        for (Target candidate : queued) {
            if (!openingRedirectMatches(candidate, next) || candidate.attachment.isRetired()) continue;
            if (source != null) return false;
            source = candidate;
        }
        if (source == null) return false;
        geometry.markOpeningRedirect(next.attachment.registration, source.attachment.anchor.layer);
        return true;
    }

    static boolean sameAppTaskRedirect(int sourceTask, ComponentName source, int targetTask, ComponentName target) {
        return sourceTask >= 0 && targetTask >= 0 && sourceTask != targetTask && source != null && target != null
                && source.getPackageName().equals(target.getPackageName());
    }

    private static boolean openingRedirectMatches(Target source, Target next) {
        return source.opening && next.opening && next.order > source.order && source.maySwitchPages && next.maySwitchPages
                && !source.reorients && !next.reorients && !next.resuming && next.appJump == null
                && source.edge == next.edge && source.attachment != null && source.attachment.geometric
                && next.attachment != null && next.attachment.geometric && source.bounds.equals(next.bounds)
                && sameAppTaskRedirect(source.taskId, source.activity, next.taskId, next.activity);
    }

    private boolean retainMergedOpening(IBinder playing, Target next) {
        Launch current = active;
        if (geometry == null || current == null || !current.token.equals(playing) || !current.layer.isValid()
                || !openingRedirectMatches(current.destination(), next) || overview.hasNewerNavigationOwner(next.order)
                || appSwitchScope(next) != NativeNavigationOverview.AppSwitchScope.DISTINCT
                || !geometry.placeHandleAboveMerge(current.target.attachment.anchor.layer, next.leash)) return false;
        current.redirectedOpening = next;
        current.lastOpeningFooter = null;
        var view = overview.renderedHandle();
        if (view != null) applyTone(current, targetTone(next, view.getContext(), false));
        retireAnchor(next);
        requestSnapshotTone(next);
        scheduleOpeningFooter(current);
        refreshOpeningTone();
        trace("retained running opening geometry for a merged destination");
        return true;
    }

    private void requestStart(IBinder token, Target target) {
        if (target.attachment != null && target.attachment.isRetired()) return;
        if (!enabled.getAsBoolean()) {
            retireAnchor(target);
            return;
        }
        if (active != null && active.target == target) {
            active.token = token;
            return;
        }
        if (overview.supersededByHome(target.order)) {
            retireAnchor(target);
            return;
        }
        if (active != null && active.target.preview && !target.preview && !target.opening
                && active.target.taskId == target.taskId && active.layer.isValid()) {
            retireAnchor(target);
            return;
        }
        var switchScope = appSwitchScope(target);
        if (switchScope != NativeNavigationOverview.AppSwitchScope.DISTINCT) {
            var jump = target.appJump;
            if (switchScope == NativeNavigationOverview.AppSwitchScope.UNCONFIRMED_SAME_PACKAGE
                    && jump != null && target.openingFrame.watching && !target.openingFrame.committed) {
                if (jump.pendingPageCheck != token) {
                    jump.pendingPageCheck = token;
                    // A merge can move this target out of Shell's queued map before
                    // it commits a frame. Expiry only reclaims that unused target.
                    ui.postDelayed(() -> {
                        if (jump.pendingPageCheck == token) retireAnchor(target);
                    }, FINISH_TIMEOUT_MS);
                }
                return;
            }
            trace("kept native navigation for " + switchScope);
            if (waiting != null && waiting.target == target) waiting = null;
            retireAnchor(target);
            return;
        }
        if (target.opening) overview.adoptExternalOpening(token, target.order, target.taskId, target.activity);
        if (target.appJump != null) target.appJump.pendingPageCheck = null;
        cancelEarlierFloatingExchange(target.order);
        if (awaitingBarRestore != null && awaitingBarRestore.target.order < target.order) discardAwaitingRestore();
        if (waiting != null && waiting.target == target) {
            waiting = new Start(token, target, waiting.deadline);
            start(waiting);
            return;
        }
        if (waiting != null) retireAnchor(waiting.target);
        waiting = new Start(token, target, SystemClock.uptimeMillis() + START_RETRY_MS);
        requestSnapshotTone(target);
        start(waiting);
    }

    private void clearWaiting(IBinder token, Target transferring) {
        if (waiting != null && waiting.token.equals(token)) {
            if (waiting.target != transferring) retireAnchor(waiting.target);
            waiting = null;
        }
    }

    private void start(Start request) {
        if (waiting != request) return;
        Target target = request.target;
        if (overview.supersededByHome(target.order)) {
            waiting = null;
            retireAnchor(target);
            return;
        }
        if (!enabled.getAsBoolean() || target.leash == null || !target.leash.isValid()
                || !ValueAnimator.areAnimatorsEnabled() || active != null && active.target == target) {
            waiting = null;
            if (active == null || active.target != target) retireAnchor(target);
            return;
        }
        if (appSwitchScope(target) != NativeNavigationOverview.AppSwitchScope.DISTINCT) {
            waiting = null;
            retireAnchor(target);
            return;
        }
        var appSource = applicationSource(target);
        boolean external = overview.waitsForExternalFrame(target.order);
        if (external && !target.openingFrame.watching) {
            waiting = null;
            retireAnchor(target);
            return;
        }
        if ((appSource != null || external) && !target.openingFrame.committed) {
            if (external) return;
            ui.postDelayed(() -> {
                if (waiting == request) {
                    waiting = null;
                    retireAnchor(target);
                }
            }, Math.max(0L, request.deadline - SystemClock.uptimeMillis()));
            return;
        }
        if (target.taskId < 0 && appSource == null) {
            waiting = null;
            retireAnchor(target);
            return;
        }
        View handle = overview.launchHandle(target.opening || target.preview, active != null, target.opensTask());
        if (handle == null) {
            // Focus and native gesture-surface restore can lag the Shell callback by a few frames.
            if (SystemClock.uptimeMillis() < request.deadline) ui.postDelayed(() -> start(request), 16);
            else {
                waiting = null;
                retireAnchor(target);
                overview.traceLaunchHandle();
            }
            return;
        }
        waiting = null;
        var displaySize = new Point();
        handle.getDisplay().getRealSize(displaySize);
        boolean fromQuickSwitch = target.quickSwitch();
        if (fromQuickSwitch && !usesCurrentDisplay(target.bounds, displaySize)) {
            retireAnchor(target);
            return;
        }
        HandleFrame frame = handleFrame(handle, target.bounds, displaySize, fromQuickSwitch || target.reorients,
                target.edge, target.reorients, target.rotation);
        if (frame == null) {
            trace("rejected handle frame for app=" + target.bounds + " display=" + displaySize);
            retireAnchor(target);
            return;
        }
        Launch previous = active;
        Launch outgoing = appSource != null && previous != null && previous.target.opening
                && appSource.matches(previous.target.taskId, previous.target.activity) && previous.layer.isValid()
                ? previous : null;
        boolean reuseBuffer = previous != null && target.edge == previous.target.edge && target.returnsFrom(previous.target)
                && java.util.Objects.equals(target.activity, previous.target.activity)
                && target.sharesAnchor(previous.target) && previous.layer.isValid();
        SurfaceControl layer = null;
        try {
            StagedHandle staged = target.attachment == null ? null : target.attachment.takeStagedHandle();
            boolean carryTone = previous != null && (reuseBuffer || target.reverses(previous.target))
                    && java.util.Objects.equals(target.activity, previous.target.activity);
            var tone = carryTone ? new OpeningTone(previous.tone.light(), ToneSource.PREVIOUS_SAMPLE)
                    : targetTone(target, handle.getContext(), fromQuickSwitch);
            var firstTone = staged == null ? tone : staged.tone;
            float firstPaint = staged != null ? staged.intensity : carryTone ? previous.drawnTone : firstTone.intensity();
            if (!target.opening && staged == null && !carryTone) {
                float departingTone = overview.departureTone(target.taskId, target.activity);
                if (Float.isFinite(departingTone)) firstPaint = departingTone;
            }
            if (!Float.isFinite(firstPaint)) firstPaint = overview.nativeHandleTone();
            if (staged != null) frame = staged.frame;
            else if (reuseBuffer) frame = previous.frame;
            layer = staged != null ? staged.layer : reuseBuffer ? previous.layer
                    : createLayer(handle, target, frame, firstPaint);
            if (layer == null) {
                retireAnchor(target);
                return;
            }
            if (reuseBuffer && target.preview && setSkipScreenshot != null) {
                try (var transaction = new SurfaceControl.Transaction()) {
                    setSkipScreenshot.invoke(transaction, layer, true);
                    transaction.apply();
                }
            }
            String start = "started " + (target.preview ? "back preview" : target.resuming ? "resuming"
                    : target.opening ? "opening" : "closing")
                    + " cropAnchor=" + (target.attachment != null)
                    + " registered=" + (target.attachment != null && target.attachment.registration != null)
                    + " staged=" + (staged != null)
                    + " widthDriven=" + (target.attachment != null && target.attachment.geometric)
                    + " continued=" + reuseBuffer
                    + " lightBackground=" + firstTone.light() + " toneSource=" + firstTone.source();
            DiagnosticReporter.report(POINT, DiagnosticPoint.State.ACTIVE);
            DiagnosticReporter.detail(POINT, DiagnosticPoint.State.ACTIVE, start);
            trace(start);
            float movingStart = target.opening && !target.resuming && !fromQuickSwitch && staged == null ? 0f : 1f;
            if (fromQuickSwitch) trace("continuing handle from quick switch preview");
            if (interrupted != null && target.taskId >= 0 && interrupted.taskId == target.taskId
                    && interrupted.expires >= SystemClock.uptimeMillis()) {
                movingStart = Math.max(movingStart, interrupted.alpha);
            }
            if (previous != null && target.opensWhileClosing(previous.target)) {
                // ColorOS can keep the old app shrinking while a different app expands.
                // Both layers retain their own leash; only the new app owns the resting handle.
                departing.add(previous);
                active = null;
                if (handingToRecents == previous) handingToRecents = null;
                trace("retained departing handle for parallel open");
            } else if (previous != null) {
                if (!fromQuickSwitch && target.sameTask(previous.target) && previous.layer.isValid()
                        && Float.isFinite(previous.movingAlpha))
                    movingStart = previous.movingAlpha;
                if (!reuseBuffer && outgoing == null) {
                    try (var transaction = new SurfaceControl.Transaction()) {
                        transaction.setAlpha(layer, movingStart);
                        if (previous.layer.isValid()) transaction.reparent(previous.layer, null);
                        transaction.apply();
                    }
                }
                stop(previous);
                if (outgoing == null) {
                    if (!reuseBuffer) previous.layer.release();
                    if (previous.target != target) retireAnchor(previous.target);
                }
            }
            interrupted = null;
            ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
            if (quickLanding != null && target.order > quickLanding.target.order) removeQuickLanding(quickLanding);
            Launch launch = new Launch(request.token, target, layer, overview.beginLaunch(target.order, target.opening), movingStart,
                    fromQuickSwitch, frame, firstTone, firstPaint, animator);
            active = launch;
            if (appSource != null) launch.pairedAppSwitch = startApplicationSource(launch, handle, appSource, outgoing);
            if (!launch.pairedAppSwitch) {
                if (outgoing != null) disposeLaunchLayers(outgoing);
                startFlatCopy(launch, handle);
            }
            if (staged != null && carryTone && Float.isFinite(previous.drawnTone)) {
                paintTone(launch, previous.drawnTone);
                launch.tone = tone;
            } else if (staged != null) applyTone(launch, tone);
            refreshOpeningTone();
            // Flush the snapshot even if the geometry and alpha are already at their initial values.
            launch.movingAlpha = launch.pairedAppSwitch ? 1f : Float.NaN;
            if (launch.pairedAppSwitch) launch.flatGain = 0f;
            drawFrame(launch, 0f);
            discardAwaitingRestore();
            if (active != launch) return;
            if (target.opening && !fromQuickSwitch)
                scheduleOpeningFooter(launch);
            animator.setDuration(target.opening ? OPEN_FADE_MS : CLOSE_FADE_MS);
            animator.setInterpolator(new LinearInterpolator());
            animator.addUpdateListener(value -> drawFrame(launch, (float) value.getAnimatedValue()));
            if (!target.preview) {
                launch.timeout = () -> checkLaunchTimeout(launch);
                ui.postDelayed(launch.timeout, FINISH_TIMEOUT_MS);
            }
            animator.start();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            if (active != null && active.layer == layer) finish(active, false);
            else {
                if (layer != null) removeLayer(layer);
                retireAnchor(target);
            }
            report(unavailable);
        }
    }

    private NativeNavigationOverview.AppSource applicationSource(Target target) {
        AppJump jump = target.appJump;
        if (jump == null || !target.openingFrame.watching || recentsOwner != null
                || !overview.canPairApplicationWindows(target.activity, jump.closing.activity)) return null;
        ClosingWindow closing = jump.closing;
        var source = overview.applicationSource(target.order, target.taskId, target.activity,
                closing.taskId, closing.activity);
        if (source != null) return source;
        Launch previous = active;
        if (previous == null || previous.target.order >= target.order || !previous.target.opening
                || previous.target.quickSwitch || previous.target.reorients || previous.target.activity == null
                || !previous.target.activity.equals(closing.activity)
                || closing.taskId >= 0 && previous.target.taskId != closing.taskId
                || !Float.isFinite(previous.movingAlpha) || !overview.canPresentOpening(false)) return null;
        return new NativeNavigationOverview.AppSource(previous.target.taskId, closing.activity,
                previous.movingAlpha, previous.drawnTone);
    }

    private boolean startApplicationSource(Launch launch, View view, NativeNavigationOverview.AppSource source,
                                           Launch outgoing) {
        var frame = launch.frame;
        Bitmap image = null;
        SurfaceControl layer = null;
        try (var tx = new SurfaceControl.Transaction()) {
            if (source.alpha() > 0f) {
                image = captureHandle(view, frame, source.tone());
                if (image == null) return false;
            }
            Rect bounds = launch.target.bounds;
            if (image != null) layer = stageHandle(launch.target.appJump.closing.attachment.anchor.layer,
                    frame.buffer.left - bounds.left, frame.buffer.top - bounds.top, image, tx, source.alpha(), false);
            tx.setAlpha(launch.layer, 1f);
            Runnable retire = outgoing == null ? null : retireOnCommit(outgoing, tx);
            overview.launchFrame(0f);
            if (!applyWithHandle(tx)) {
                overview.launchFrame(launch.flatAlpha);
                if (layer != null) removeLayer(layer);
                return false;
            }
            if (retire != null) ui.postDelayed(retire, START_RETRY_MS);
            launch.target.appJump.outgoingLayer = layer;
            trace("paired app switch drew the outgoing activity on its own leash");
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            overview.launchFrame(launch.flatAlpha);
            if (layer != null) removeLayer(layer);
            report(unavailable);
            return false;
        } finally { if (image != null) image.recycle(); }
    }

    static Rect visibleHandleFrame(Rect viewFrame, Rect taskFrame, Point displaySize) {
        if (viewFrame.isEmpty() || viewFrame.height() > 256
                || !usesCurrentDisplay(taskFrame, displaySize)) return null;
        // The OEM handle can extend a few pixels past the display during handoff.
        Rect visible = new Rect(viewFrame);
        return visible.intersect(taskFrame) ? visible : null;
    }

    private static boolean usesCurrentDisplay(Rect task, Point size) {
        return task.width() == size.x && task.height() == size.y;
    }

    private HandleFrame handleFrame(View view, Rect bounds, Point display, boolean resting) {
        return handleFrame(view, bounds, display, resting, NavigationTransitionEdge.BOTTOM, false, -1);
    }

    private HandleFrame handleFrame(View view, Rect bounds, Point display, boolean resting,
                                    NavigationTransitionEdge edge, boolean reorients, int rotation) {
        boolean swappedFullscreen = bounds.width() == display.y && bounds.height() == display.x
                && !usesCurrentDisplay(bounds, display);
        if (reorients || swappedFullscreen) {
            View root = view.getRootView();
            int[] viewInWindow = new int[2], rootInWindow = new int[2];
            view.getLocationInWindow(viewInWindow);
            root.getLocationInWindow(rootInWindow);
            int inset = rootInWindow[1] + root.getHeight() - viewInWindow[1] - view.getHeight();
            boolean landscape = edge.vertical() || (NavigationTransitionEdge.knownRotation(rotation)
                    ? (rotation & 1) != 0 : bounds.width() > bounds.height());
            int length = module.transitionHandleWidth(view, landscape);
            if (view.getWidth() <= 0) return null;
            Rect output = edge.centeredHandle(bounds, length, view.getHeight(), inset);
            return output == null ? null : new HandleFrame(output, new Rect(output), true, edge,
                    view.getWidth(), view.getHeight());
        }
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        if (resting && burnInTranslation != null) {
            try {
                float burnIn = (float) burnInTranslation.invoke(view);
                location[1] += Math.round(burnIn - view.getTranslationY());
            } catch (ReflectiveOperationException | RuntimeException ignored) { }
        }
        var viewport = new Rect(location[0], location[1], location[0] + view.getWidth(), location[1] + view.getHeight());
        Rect buffer = visibleHandleFrame(viewport, bounds, display);
        return buffer == null ? null : new HandleFrame(viewport, buffer, resting, edge, view.getWidth(), view.getHeight());
    }

    private record HandleCapture(Bitmap buffer, Integer color, float tone) { }

    private static Bitmap captureHandle(View view, HandleFrame frame, float tone) {
        return captureHandlePaint(view, frame, tone).buffer;
    }

    private static HandleCapture captureHandlePaint(View view, HandleFrame frame, float tone) {
        Bitmap bitmap = Bitmap.createBitmap(frame.buffer.width(), frame.buffer.height(), Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            canvas.translate(frame.view.left - frame.buffer.left, frame.view.top - frame.buffer.top);
            if (frame.edge == NavigationTransitionEdge.LEFT) canvas.translate(frame.view.width(), 0);
            else if (frame.edge == NavigationTransitionEdge.RIGHT) canvas.translate(0, frame.view.height());
            canvas.rotate(frame.edge.degrees);
            canvas.scale(frame.lengthScale(), 1f);
            var snapshot = NativeNavigationAppearance.drawTransitionSnapshot(view, canvas, tone, frame.resting);
            return new HandleCapture(bitmap.copy(Bitmap.Config.HARDWARE, false), snapshot.color, snapshot.renderedTone);
        } finally { bitmap.recycle(); }
    }

    private SurfaceControl stageHandle(Target target, Rect frame, Bitmap hardware,
                                       SurfaceControl.Transaction transaction, float alpha)
            throws ReflectiveOperationException {
        return stageHandle(target.parent(), frame.left - target.bounds.left,
                frame.top - target.bounds.top, hardware, transaction, alpha, target.preview);
    }

    private SurfaceControl stageHandle(SurfaceControl parent, float x, float y, Bitmap hardware,
                                       SurfaceControl.Transaction transaction, float alpha, boolean backPreview)
            throws ReflectiveOperationException {
        return stageHandle(parent, x, y, hardware, transaction, alpha, backPreview, "GestureHandleAnimatingApp");
    }

    private SurfaceControl stageHandle(SurfaceControl parent, float x, float y, Bitmap hardware,
                                       SurfaceControl.Transaction transaction, float alpha, boolean backPreview, String name)
            throws ReflectiveOperationException {
        SurfaceControl layer = null;
        try {
            var builder = new SurfaceControl.Builder().setName(name).setParent(parent);
            bufferLayer.invoke(builder);
            layer = builder.build();
            // The predictive-back buffer can survive into a task snapshot. This flag also
            // excludes the layer from display mirrors, so regular app transitions never use it.
            if (backPreview && setSkipScreenshot != null) setSkipScreenshot.invoke(transaction, layer, true);
            try (HardwareBuffer buffer = hardware.getHardwareBuffer()) {
                setBuffer.invoke(transaction, layer, buffer);
                transaction.setLayer(layer, Integer.MAX_VALUE)
                        .setPosition(layer, x, y)
                        .setAlpha(layer, alpha).setVisibility(layer, true);
            }
            return layer;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            if (layer != null) removeLayer(layer);
            throw error;
        }
    }

    private void startFlatCopy(Launch launch, View view) {
        CardAttachment attachment = launch.target.attachment;
        if (attachment == null || attachment.flat == null || launch.flatAlpha <= 0 || !overview.canDrawFlatLaunch())
            return;
        Bitmap hardware = null;
        SurfaceControl child = null;
        try {
            Object root = getViewRoot.invoke(view);
            if (root == null || !(getRootSurface.invoke(root) instanceof SurfaceControl surface) || !surface.isValid())
                return;
            Point display = new Point();
            view.getDisplay().getRealSize(display);
            HandleFrame resting = handleFrame(view, new Rect(0, 0, display.x, display.y), display, false);
            if (resting == null) return;
            hardware = captureHandle(view, resting, Float.NaN);
            if (hardware == null) return;
            int[] location = new int[2];
            view.getRootView().getLocationOnScreen(location);
            try (var tx = new SurfaceControl.Transaction()) {
                var flat = attachment.flat;
                tx.reparent(flat, surface).setLayer(flat, Integer.MAX_VALUE).setVisibility(flat, true)
                        .setPosition(flat, resting.buffer.left - location[0], resting.buffer.top - location[1]);
                child = stageHandle(flat, 0, 0, hardware, tx, launch.flatAlpha, false);
                overview.launchFrame(0f);
                if (!applyWithHandle(tx)) {
                    // Only publish the copy on the same draw that hides the real handle.
                    overview.launchFrame(launch.flatAlpha);
                    removeLayer(child);
                    child = null;
                    return;
                }
                launch.usingFlatCopy = true;
                attachment.flatBuffer = child;
                child = null;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            overview.launchFrame(launch.flatAlpha);
            report(unavailable);
        } finally {
            if (child != null) child.release();
            if (hardware != null) hardware.recycle();
        }
    }

    private SurfaceControl createLayer(View view, Target target, HandleFrame frame, float tone)
            throws ReflectiveOperationException {
        Bitmap hardware = captureHandle(view, frame, tone);
        if (hardware == null) return null;
        SurfaceControl layer = null;
        try (var transaction = new SurfaceControl.Transaction()) {
            layer = stageHandle(target, frame.buffer, hardware, transaction, 0f);
            transaction.apply();
            return layer;
        } catch (RuntimeException | LinkageError unavailable) {
            if (layer != null) removeLayer(layer);
            throw unavailable;
        } finally { hardware.recycle(); }
    }

    void cacheQuickSwitchFrame() {
        View view = overview.renderedHandle();
        if (view == null || view.getDisplay() == null || !overview.canKeepLaunch() || !enabled.getAsBoolean()) return;
        var size = new Point();
        view.getDisplay().getRealSize(size);
        HandleFrame frame = handleFrame(view, new Rect(0, 0, size.x, size.y), size, true);
        if (frame == null) return;
        Bitmap current = null, forLight = null, forDark = null;
        try {
            current = captureHandle(view, frame, Float.NaN);
            if (current == null) return;
            HandleCapture onLight = captureHandlePaint(view, frame, 1f);
            forLight = onLight.buffer;
            HandleCapture onDark = captureHandlePaint(view, frame, 0f);
            forDark = onDark.buffer;
            reportQuickSwitchPosition(view, size, frame, onLight.color, onDark.color);
            LandingPosition landing = landingPosition(view, frame);
            synchronized (switchFrameLock) {
                if (quickSwitchFrame != null) quickSwitchFrame.recycle();
                quickSwitchFrame = new SwitchFrame(frame, size, current, forLight, forDark, overview.nativeHandleTone(), landing);
            }
        } catch (RuntimeException | LinkageError unavailable) {
            if (current != null) current.recycle();
            if (forLight != null) forLight.recycle();
            if (forDark != null) forDark.recycle();
            report(unavailable);
        }
    }

    private LandingPosition landingPosition(View view, HandleFrame frame) {
        if (getViewRoot == null || getRootSurface == null || view.getDisplay() == null) return null;
        try {
            Object root = getViewRoot.invoke(view);
            if (root == null || !(getRootSurface.invoke(root) instanceof SurfaceControl parent) || !parent.isValid())
                return null;
            var location = new int[2];
            view.getRootView().getLocationOnScreen(location);
            return new LandingPosition(parent, frame.buffer.left - location[0], frame.buffer.top - location[1],
                    view.getDisplay().getRotation(), new WeakReference<>(view));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private QuickLanding stageQuickLanding(Target target, SurfaceControl.Transaction start, SurfaceControl.Transaction finish)
            throws ReflectiveOperationException {
        var staged = target.attachment == null ? null : target.attachment.stagedHandle;
        if (staged == null || finish == null || target.reorients || target.activity == null
                || currentPreview(target) == null && settledTone(target) == null) return null;
        synchronized (switchFrameLock) {
            var frame = quickSwitchFrame;
            var position = frame == null ? null : frame.landing;
            if (position == null || !position.parent.isValid() || position.view.get() != overview.renderedHandle()
                    || position.rotation != target.rotation || !staged.frame.equals(frame.frame)) return null;
            SurfaceControl layer = stageHandle(position.parent, position.x, position.y, frame.bitmap(staged.tone.light()),
                    start, 0f, false, "COSQuickSwitchLandingHandle");
            var landing = new QuickLanding(layer, target.attachment.anchor.layer, finish, target, position, staged.intensity);
            ui.postDelayed(() -> removeQuickLanding(landing), FINISH_TIMEOUT_MS);
            return landing;
        }
    }

    private boolean showQuickLanding(QuickLanding landing) {
        if (landing == null || landing.retired || !landing.layer.isValid() || !enabled.getAsBoolean()
                || overview.supersededByHome(landing.target.order) || landing.position.view.get() != overview.renderedHandle())
            return false;
        try {
            landing.finish.addTransactionCommittedListener(ui::post, () -> {
                landing.committed = true;
                releaseQuickMoving(landing);
                if (quickLanding == landing) {
                    overview.refreshQuickSwitchPaint();
                    finishQuickLandingOnDraw(landing);
                }
            });
            if (landing.movingAnchor.isValid()) landing.finish.setAlpha(landing.movingAnchor, 0f);
            landing.finish.setAlpha(landing.layer, 1f);
            return true;
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private void beginQuickLanding(QuickLanding landing) {
        if (landing.retired || !landing.layer.isValid() || overview.hasNewerNavigationOwner(landing.target.order)) {
            removeQuickLanding(landing);
            return;
        }
        if (quickLanding != null) removeQuickLanding(quickLanding);
        quickLanding = landing;
        overview.refreshQuickSwitchPaint();
    }

    void onNativeHandlePreDraw() {
        if (quickLanding != null) finishQuickLandingOnDraw(quickLanding);
    }

    private void finishQuickLandingOnDraw(QuickLanding landing) {
        View view = overview.renderedHandle();
        Display display = view == null ? null : view.getDisplay();
        IBinder continuing = landing.continuingGesture;
        long order = continuing == null ? landing.target.order : landing.continuingOrder;
        if (!landing.layer.isValid() || !enabled.getAsBoolean() || !overview.canKeepLaunch()
                || overview.hasNewerNavigationOwner(order) || view != landing.position.view.get()
                || display == null || display.getRotation() != landing.position.rotation) {
            removeQuickLanding(landing);
            return;
        }
        boolean carrying = continuing != null && overview.canLandCarriedQuickSwitch(continuing);
        if (!landing.committed || !view.isShown() || !carrying && (continuing != null && continuing.equals(recentsOwner)
                || !overview.canLandQuickSwitch(landing.target.taskId, landing.target.activity))) return;
        try (var tx = new SurfaceControl.Transaction()) {
            tx.reparent(landing.layer, null);
            tx.addTransactionCommittedListener(ui::post, () -> removeQuickLanding(landing));
            if (applyWithHandle(tx)) {
                quickLanding = null;
                overview.landQuickSwitchPaint(landing.target.taskId, landing.target.activity, landing.intensity, carrying);
            }
        } catch (RuntimeException | LinkageError unavailable) {
            removeQuickLanding(landing);
        }
    }

    private void retireQuickMoving(QuickLanding landing, Runnable retire) {
        if (landing.committed || landing.retired) retire.run();
        else landing.retireMoving = retire;
    }

    private void releaseQuickMoving(QuickLanding landing) {
        Runnable cleanup = landing.retireMoving;
        landing.retireMoving = null;
        if (cleanup != null) cleanup.run();
    }

    private void removeQuickLanding(QuickLanding landing) {
        if (landing.retired) return;
        landing.retired = true;
        removeLayer(landing.layer);
        releaseQuickMoving(landing);
        if (quickLanding == landing) {
            quickLanding = null;
            overview.refreshQuickSwitchPaint();
        }
    }

    private void stageCachedHandle(Target target, SurfaceControl.Transaction transaction, boolean quickSwitch)
            throws ReflectiveOperationException {
        if (target.attachment == null || target.reorients) return;
        requestSnapshotTone(target);
        View handle = overview.renderedHandle();
        if (handle == null) return;
        var tone = targetTone(target, handle.getContext(), quickSwitch);
        synchronized (switchFrameLock) {
            SwitchFrame frame = quickSwitchFrame;
            if (frame == null || target.edge.vertical() || target.bounds.left != 0 || target.bounds.top != 0
                    || target.bounds.width() != frame.display.x || target.bounds.height() != frame.display.y) return;
            Bitmap snapshot = frame.bitmap(tone.light());
            SurfaceControl layer = stageHandle(target, frame.frame.buffer, snapshot, transaction, 1f);
            if (!quickSwitch) transaction.setAlpha(target.attachment.anchor.layer, 0f);
            float intensity = snapshot == frame.current ? frame.currentIntensity : tone.intensity();
            if (!target.attachment.stage(new StagedHandle(layer, frame.frame, tone, intensity))) removeLayer(layer);
        }
        trace(quickSwitch ? "staged quick switch handle with target surface" : "staged opening handle with target surface");
    }

    private void reportQuickSwitchPosition(View view, Point display, HandleFrame frame, Integer onLight, Integer onDark) {
        int bottomOffset = frame.view.bottom - display.y;
        try {
            var options = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true);
            var intent = new android.content.Intent(NavigationQuickSwitchPreview.POSITION)
                    .setPackage("com.android.launcher").putExtra("width", display.x).putExtra("height", display.y)
                    .putExtra("rotation", view.getDisplay().getRotation()).putExtra("bottom_offset", bottomOffset);
            if (onLight != null && onDark != null)
                intent.putExtra("active_on_light", onLight.intValue()).putExtra("active_on_dark", onDark.intValue());
            view.getContext().sendBroadcast(intent, NavigationQuickSwitchPreview.HANDOFF_PERMISSION, options.toBundle());
            trace("published resting handle bottom offset=" + bottomOffset);
        } catch (RuntimeException | LinkageError unavailable) {
            // Launcher's resource-based position remains available without the signal.
        }
    }

    void releaseOverviewRestingCopy() {
        View view = overview.renderedHandle();
        if (view == null) return;
        try {
            var options = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true);
            view.getContext().sendBroadcast(new android.content.Intent(NavigationQuickSwitchPreview.RESTORE)
                    .setPackage("com.android.launcher"), NavigationQuickSwitchPreview.HANDOFF_PERMISSION,
                    options.toBundle());
        } catch (RuntimeException | LinkageError unavailable) { }
    }

    void rememberOverviewRestingCopy(SurfaceControl layer, long created) {
        if (layer == null) return;
        if (!enabled.getAsBoolean() || recentsStartedAt == 0 || created < recentsStartedAt - 40 || !layer.isValid()) {
            layer.release();
            return;
        }
        if (overviewRestingCopy != null) overviewRestingCopy.release();
        overviewRestingCopy = layer;
    }

    boolean handoffOverviewRestingCopy(Runnable showNative) {
        SurfaceControl layer = overviewRestingCopy;
        overviewRestingCopy = null;
        if (layer == null) return false;
        try (var tx = new SurfaceControl.Transaction()) {
            if (!layer.isValid()) return false;
            tx.setVisibility(layer, false);
            tx.addTransactionCommittedListener(ui::post, this::releaseOverviewRestingCopy);
            showNative.run();
            if (!applyWithHandle(tx)) tx.apply();
            trace("handed overview handle to native on draw");
            return true;
        } catch (RuntimeException | LinkageError error) {
            report(error);
            return false;
        } finally { layer.release(); }
    }

    static float movingAlpha(float progress, float from) {
        return from + (1f - from) * NavigationHandleVisibility.ease(progress, .045f, .48f);
    }

    static float closingAlpha(float progress, float from) {
        return from * movingAlpha(1f - progress, 0f);
    }

    private static int nightMode() {
        return Resources.getSystem().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
    }

    void rememberSettledTone(int taskId, ComponentName activity, boolean light) {
        if (taskId < 0 || activity == null) return;
        View view = overview.renderedHandle();
        if (view == null || view.getDisplay() == null) return;
        int night = nightMode();
        var key = new NavigationLaunchFooterTone.WarmCache.Key(taskId, activity, night, night, view.getDisplay().getRotation());
        if (!settledActivityTones.remember(key, light, SystemClock.uptimeMillis())) return;
        ui.post(() -> {
            if (night != nightMode() || !java.util.Objects.equals(settledTone(taskId, activity), light)) return;
            try {
                var options = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true);
                view.getContext().sendBroadcast(new android.content.Intent(NavigationQuickSwitchPreview.STABLE_TONE)
                                .setPackage("com.android.launcher").putExtra("task_id", taskId)
                                .putExtra("activity", activity).putExtra("night", night).putExtra("light", light),
                        NavigationQuickSwitchPreview.HANDOFF_PERMISSION, options.toBundle());
            } catch (RuntimeException | LinkageError unavailable) {
                // Launcher can still check its thumbnail.
            }
        });
    }

    private Boolean settledTone(int taskId, ComponentName activity) {
        View handle = overview.renderedHandle();
        if (taskId < 0 || activity == null || handle == null || handle.getDisplay() == null) return null;
        int night = nightMode();
        return settledActivityTones.get(new NavigationLaunchFooterTone.WarmCache.Key(taskId, activity, night, night,
                handle.getDisplay().getRotation()), SystemClock.uptimeMillis());
    }

    private Boolean settledTone(Target target) {
        return settledActivityTones.get(footerKey(target, nightMode()), SystemClock.uptimeMillis());
    }

    void rememberPreviewTone(int taskId, ComponentName activity, int night, Boolean light) {
        if (night != nightMode() || activity == null) return;
        previewTones.put(taskId, new PreviewTone(light, SystemClock.uptimeMillis() + 2500, night, activity));
        Launch current = active;
        if (light != null && current != null && current.fromQuickSwitch && current.target.taskId == taskId
                && currentPreview(current.target) != null) applyTone(current, new OpeningTone(light, ToneSource.PREVIEW));
    }

    private PreviewTone currentPreview(Target target) {
        PreviewTone preview = previewTones.get(target.taskId);
        return preview != null && preview.expires >= SystemClock.uptimeMillis() && preview.nightMode == nightMode()
                && java.util.Objects.equals(preview.activity, target.activity) ? preview : null;
    }

    private Boolean previewTone(Target target) {
        PreviewTone preview = currentPreview(target);
        return preview == null ? null : preview.light;
    }

    private static String snapshotKey(Target target) {
        return target.taskId + "/" + target.activity.flattenToString() + "/" + target.taskNight + "/" + target.rotation;
    }

    private Boolean snapshotTone(Target target) {
        if (target.activity == null) return null;
        PreviewTone cached = snapshotTones.get(snapshotKey(target));
        return cached != null && cached.expires >= SystemClock.uptimeMillis() && cached.nightMode == nightMode()
                ? cached.light : null;
    }

    private static NavigationLaunchFooterTone.WarmCache.Key footerKey(Target target, int systemNight) {
        return new NavigationLaunchFooterTone.WarmCache.Key(target.taskId, target.activity,
                target.taskNight, systemNight, target.rotation);
    }

    private Boolean warmFooterTone(Target target) {
        return warmFooters.get(footerKey(target, nightMode()), SystemClock.uptimeMillis());
    }

    private void requestSnapshotTone(Target target) {
        if (snapshots == null || !target.opening || target.activity == null || target.taskId < 0
                || settledTone(target) != null || previewTone(target) != null
                || warmFooterTone(target) != null) return;
        String key = snapshotKey(target);
        if (snapshotTone(target) != null || !pendingSnapshots.add(key)) return;
        int night = nightMode();
        CompletableFuture.supplyAsync(() -> snapshots.read(target.taskId, target.activity, target.taskNight, target.rotation))
                .whenComplete((light, error) -> ui.post(() -> {
                    pendingSnapshots.remove(key);
                    if (error != null || light == null || !enabled.getAsBoolean() || night != nightMode()) return;
                    snapshotTones.put(key, new PreviewTone(light, SystemClock.uptimeMillis() + 1800, night));
                    Launch current = active;
                    if (current != null && current.destination() == target
                            && SystemClock.uptimeMillis() - current.startedAt <= EARLY_TONE_MS
                            && current.tone.source() != ToneSource.PREVIOUS_SAMPLE
                            && current.tone.source() != ToneSource.WINDOW_REQUEST
                            && current.tone.source() != ToneSource.WARM_FOOTER
                            && current.tone.source() != ToneSource.RENDERED_FOOTER
                            && current.tone.source() != ToneSource.PREVIEW) {
                        applyTone(current, new OpeningTone(light, ToneSource.PREVIEW));
                    }
                }));
    }

    private void scheduleOpeningFooter(Launch launch) {
        if (launchFooter == null) return;
        Target destination = launch.destination();
        if (destination.edge.vertical()) return;
        Rect area = NavigationLaunchFooterTone.region(launch.frame.buffer, destination.bounds);
        if (area.isEmpty()) return;
        for (long delay : OPENING_FOOTER_DELAYS_MS) ui.postDelayed(() -> {
            if (launch.destination() != destination || !mayUseOpeningFooter(launch)) return;
            CompletableFuture.supplyAsync(() -> launchFooter.read(destination.leash, area, launch.layer))
                    .whenComplete((light, error) -> ui.post(() -> {
                        if (launch.destination() != destination || !mayUseOpeningFooter(launch)) return;
                        if (error == null && light != null) {
                            var key = footerKey(destination, launch.openingNight);
                            long now = SystemClock.uptimeMillis();
                            boolean confirmed = warmFooters.observe(key, launch.lastOpeningFooter, light, now);
                            launch.lastOpeningFooter = light;
                            if (confirmed) settledActivityTones.forgetConflict(key, light);
                            trace("sampled opening footer lightBackground=" + light + " confirmed=" + confirmed);
                            if (confirmed || launch.tone.acceptsFirstFooter(light))
                                applyTone(launch, new OpeningTone(light, ToneSource.RENDERED_FOOTER));
                        } else trace("no reliable opening footer sample");
                    }));
        }, delay);
    }

    private boolean mayUseOpeningFooter(Launch launch) {
        return active == launch && enabled.getAsBoolean() && overview.canKeepLaunch()
                && nightMode() == launch.openingNight && !overview.supersededByHome(launch.target.order)
                && SystemClock.uptimeMillis() - launch.startedAt <= OPENING_FOOTER_MAX_AGE_MS;
    }

    private OpeningTone targetTone(Target target, Context context, boolean fromQuickSwitch) {
        // A parallel reopen can race the app's last pre-keyboard background sample.
        GestureCard card = gestureCard;
        if (card != null && target.opensTask() && target.taskId == card.taskId && Float.isFinite(card.tone))
            return new OpeningTone(card.tone >= .5f, ToneSource.PREVIOUS_SAMPLE);
        if (fromQuickSwitch || target.resuming) {
            Boolean preview = previewTone(target);
            if (preview != null) return new OpeningTone(preview, ToneSource.PREVIEW);
        }
        Boolean settled = settledTone(target);
        if (settled != null) return new OpeningTone(settled, ToneSource.PREVIOUS_SAMPLE);
        if (!target.opening) {
            // A missing light-navigation flag does not describe the app's actual background.
            return Boolean.TRUE.equals(target.taskTone) ? new OpeningTone(true, ToneSource.TASK_HINT)
                    : new OpeningTone(null, ToneSource.UNKNOWN);
        }
        Boolean warm = warmFooterTone(target);
        if (warm != null) return new OpeningTone(warm, ToneSource.WARM_FOOTER);
        if (target.activity == null)
            return new OpeningTone(target.taskTone, target.taskTone == null ? ToneSource.UNKNOWN : ToneSource.TASK_HINT);
        Boolean pictured = snapshotTone(target);
        if (pictured != null) return new OpeningTone(pictured, ToneSource.PREVIEW);
        try {
            var pm = context.getPackageManager();
            var info = pm.getActivityInfo(target.activity, 0);
            if (info.targetActivity != null)
                info = pm.getActivityInfo(new ComponentName(info.packageName, info.targetActivity), 0);
            var configuration = new Configuration();
            configuration.uiMode = target.taskNight != Configuration.UI_MODE_NIGHT_UNDEFINED ? target.taskNight : nightMode();
            var resources = context.createPackageContext(info.packageName, 0)
                    .createConfigurationContext(configuration).getResources();
            var theme = resources.newTheme();
            theme.applyStyle(info.getThemeResource(), true);
            // A transparent system bar can be reported with the previous window's appearance
            // before luma sampling catches up. Resolve the opening window's own background first.
            Boolean bar = info.applicationInfo.targetSdkVersion < 35
                    ? themeTone(theme, android.R.attr.navigationBarColor) : null;
            var values = theme.obtainStyledAttributes(new int[]{
                    android.R.attr.windowLightNavigationBar, android.R.attr.windowIsTranslucent
            });
            try {
                boolean requestsDarkHandle = values.getBoolean(0, false);
                Boolean background = null;
                Boolean themeBackground = null;
                if (!values.getBoolean(1, false)) {
                    background = themeTone(theme, android.R.attr.windowBackground);
                    if (background == null) themeBackground = themeTone(theme, android.R.attr.colorBackground);
                }
                return NavigationAppearance.openingToneFromTheme(bar, requestsDarkHandle, background,
                        themeBackground, target.taskTone);
            } finally { values.recycle(); }
        } catch (PackageManager.NameNotFoundException | Resources.NotFoundException unavailable) { }
        return NavigationAppearance.openingToneFromTheme(null, false, null, null, target.taskTone);
    }

    private static Boolean themeTone(Resources.Theme theme, int attribute) {
        var value = new TypedValue();
        if (!theme.resolveAttribute(attribute, value, true)) return null;
        if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT && value.type <= TypedValue.TYPE_LAST_COLOR_INT)
            return NavigationAppearance.lightOpaqueBackground(value.data);
        if (attribute == android.R.attr.windowBackground && value.resourceId != 0
                && theme.getResources().getDrawable(value.resourceId, theme).getCurrent() instanceof ColorDrawable fill)
            return NavigationAppearance.lightOpaqueBackground(fill.getColor());
        return null;
    }

    void refreshOpeningTone() {
        Launch current = active;
        if (current == null || !current.target.opening) return;
        Target target = current.destination();
        if ((current.redirectedOpening != null || SystemClock.uptimeMillis() - current.startedAt <= EARLY_TONE_MS)
                && overview.hasTargetLightRequest(target.taskId, target.activity, current.startedAt)) {
            applyTone(current, current.tone.withWindowRequest(true));
        }
    }

    private void applyTone(Launch launch, OpeningTone tone) {
        if (tone.light() == null) return;
        boolean sameTarget = tone.light().equals(launch.tone.light());
        launch.tone = tone;
        float next = tone.intensity();
        if (sameTarget && launch.toneFade != null && launch.toneFade.isRunning()) return;
        if (launch.toneFade != null) launch.toneFade.cancel();
        float from = launch.drawnTone;
        if (from == next) return;
        boolean visible = launch.movingAlpha >= .25f && SystemClock.uptimeMillis() - launch.startedAt > EARLY_TONE_MS;
        String correction = "correcting opening tone source=" + tone.source()
                + " lightBackground=" + tone.light() + " visible=" + visible;
        DiagnosticReporter.detail(POINT, DiagnosticPoint.State.ACTIVE, correction);
        trace(correction);
        if (!visible || !Float.isFinite(from)) {
            paintTone(launch, next);
            return;
        }
        // Keep the gesture geometry and alpha on their existing timeline. Limit the number of replacement buffers.
        var fade = ValueAnimator.ofInt(0, TONE_FADE_STEPS);
        launch.toneFade = fade;
        fade.setDuration(TONE_FADE_MS);
        fade.setInterpolator(new LinearInterpolator());
        fade.addUpdateListener(animator -> {
            float remaining = 1f - (int) animator.getAnimatedValue() / (float) TONE_FADE_STEPS;
            paintTone(launch, NavigationAppearance.blendHandoffTone(from, next, remaining));
        });
        fade.start();
    }

    private void paintTone(Launch launch, float tone) {
        View handle = overview.renderedHandle();
        if (tone == launch.drawnTone || handle == null || !launch.layer.isValid()
                || handle.getWidth() != launch.frame.sourceWidth() || handle.getHeight() != launch.frame.sourceHeight()) return;
        Bitmap hardware = null;
        try {
            hardware = captureHandle(handle, launch.frame, tone);
            if (hardware == null) return;
            try (HardwareBuffer buffer = hardware.getHardwareBuffer(); var t = new SurfaceControl.Transaction()) {
                setBuffer.invoke(t, launch.layer, buffer);
                t.apply();
            }
            launch.drawnTone = tone;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { report(unavailable); }
        finally { if (hardware != null) hardware.recycle(); }
    }

    private void drawFrame(Launch launch, float progress) {
        boolean ownsRestingHandle = active == launch;
        if (!ownsRestingHandle && !departing.contains(launch)) return;
        if (!enabled.getAsBoolean() || !launch.layer.isValid()) {
            finish(launch, false);
            return;
        }
        launch.progress = progress;
        boolean visible = overview.canKeepLaunch(launch.target.opensTask()) && !overview.supersededByHome(launch.target.order);
        boolean geometric = launch.target.attachment != null && launch.target.attachment.geometric;
        float moving = !visible ? 0f : geometric ? 1f : launch.target.opening || launch.target.preview
                ? movingAlpha(progress, launch.movingStart) : closingAlpha(progress, launch.movingStart);
        float flatGain = !launch.usingFlatCopy && !launch.pairedAppSwitch && ownsRestingHandle && visible && launch.target.opening
                && !launch.target.resuming && !launch.fromQuickSwitch
                && overview.canDrawFlatLaunch()
                ? Math.min(launch.flatGain, 1f - movingAlpha(progress, 0f)) : 0f;
        if (moving == launch.movingAlpha && flatGain == launch.flatGain && !launch.fromQuickSwitch) return;
        boolean flatChanged = !launch.pairedAppSwitch && ownsRestingHandle && launch.flatAlpha != 0 && flatGain != launch.flatGain;
        launch.movingAlpha = moving;
        launch.flatGain = flatGain;
        try (var t = new SurfaceControl.Transaction()) {
            if (launch.fromQuickSwitch && moving > 0 && !alignWithRestingHandle(launch, t)) {
                // Rotation can be reported after the target was accepted. Retire this copy
                // immediately so the system can show the correctly oriented handle.
                launch.movingAlpha = 0f;
                finish(launch, false, 1f);
                return;
            }
            if (flatChanged) overview.launchFrame(launch.flatAlpha * flatGain);
            t.setAlpha(launch.layer, moving);
            // A held predictive gesture only redraws the app. The preview's
            // first visible buffer must not wait for the resting window to draw.
            if (launch.target.preview || !flatChanged || !applyWithHandle(t)) t.apply();
        } catch (RuntimeException | LinkageError unavailable) {
            finish(launch, false);
            report(unavailable);
        }
    }

    private boolean alignWithRestingHandle(Launch launch, SurfaceControl.Transaction transaction) {
        View view = overview.renderedHandle();
        if (view == null || !view.isAttachedToWindow() || view.getDisplay() == null) return true;
        var size = new Point();
        view.getDisplay().getRealSize(size);
        if (!usesCurrentDisplay(launch.target.bounds, size)) return false;
        HandleFrame resting = handleFrame(view, launch.target.bounds, size, true, launch.target.edge, false, -1);
        // Clipping can change the buffer height when the burn-in offset changes.
        // Match the position of the View that was drawn into the buffer.
        if (resting == null || resting.view.width() != launch.frame.view.width()
                || resting.view.height() != launch.frame.view.height()) return true;
        int x = resting.view.left - launch.frame.view.left, y = resting.view.top - launch.frame.view.top;
        if (x != launch.offsetX || y != launch.offsetY) {
            launch.offsetX = x;
            launch.offsetY = y;
            transaction.setPosition(launch.layer, launch.frame.buffer.left - launch.target.bounds.left + x,
                    launch.frame.buffer.top - launch.target.bounds.top + y);
        }
        return true;
    }

    private boolean observeCarrierFinish(IBinder token, SurfaceControl.Transaction finish) {
        return onShellFinish(finish, () -> overview.nativeCarrierTransactionCommitted(token));
    }

    private boolean onShellFinish(SurfaceControl.Transaction finish, Runnable committed) {
        if (finish == null) return false;
        try {
            finish.addTransactionCommittedListener(ui::post, committed::run);
            return true;
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private GestureCard prepareGestureCard(Object change, RunningTaskInfo task, SurfaceControl.Transaction start) {
        if (task == null || task.taskId < 0 || geometry == null || cropTransport == null) return null;
        try {
            if (((int) flags.invoke(change) & INPUT_METHOD) != 0) return null;
            Rect bounds = (Rect) startBounds.invoke(change);
            if (!isFullscreenWindow(change, bounds)
                    || !(leash.invoke(change) instanceof SurfaceControl surface) || !surface.isValid()) return null;
            // WM can restore the navigation window on a page transition's finish
            // while Launcher is still cropping this carrier. Borrow it only then.
            SurfaceControl carrier = cropTransport.recentsLayer(change);
            if (geometry.isRecentsCarrier(carrier)) return new GestureCard(carrier, null, bounds, task.taskId);
            // With the IME visible WM retains its relative layer. Move only the glyph.
            if (!overview.needsKeyboardCard() || !cropTransport.canAttachRecents(change)) return null;
            // A Recents carrier follows the gesture's current destination, not a fixed opening/closing curve.
            CardAttachment attachment = attachCardEdge(change, surface, bounds, null, start, false, null,
                    NavigationTransitionEdge.BOTTOM);
            if (attachment == null) return null;
            if (attachment.registration == null) {
                ui.post(() -> retireAttachment(attachment));
                return null;
            }
            trace("prepared keyboard gesture card");
            return new GestureCard(attachment.anchor.layer, attachment, bounds, task.taskId);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            report(unavailable);
            return null;
        }
    }

    private boolean showGestureCard(GestureCard card, View view) {
        if (card == null || view == null || view.getDisplay() == null || !view.isAttachedToWindow()
                || !overview.canKeepLaunch(true) || !ValueAnimator.areAnimatorsEnabled()
                || card.retired || !card.parent.isValid()) return false;
        Bitmap image = null;
        try (var tx = new SurfaceControl.Transaction()) {
            var size = new Point();
            view.getDisplay().getRealSize(size);
            var frame = handleFrame(view, card.bounds, size, true);
            if (frame == null) return false;
            float source = active != null && active.destination().taskId == card.taskId
                    ? active.drawnTone : Float.isFinite(card.tone) ? card.tone : overview.currentGestureTone(view);
            var capture = captureHandlePaint(view, frame, source);
            image = capture.buffer;
            card.tone = capture.tone;
            if (image == null) return false;
            card.buffer = stageHandle(card.parent, frame.buffer.left, frame.buffer.top,
                    image, tx, 1f, false);
            gestureCard = card;
            overview.refreshQuickSwitchPaint();
            // Swap the real glyph and the moving copy in the same committed frame.
            if (applyWithHandle(tx)) {
                trace((card.attachment == null ? "early restore" : "keyboard") + " handle attached to gesture card tone=" + card.tone);
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            report(unavailable);
        } finally {
            if (image != null) image.recycle();
        }
        retireGestureCard(card);
        return false;
    }

    void coverEarlyRestore(IBinder token) {
        if (nativeCard == null || !token.equals(recentsOwner) || gestureCard != null || active != null
                || waiting != null || quickLanding != null || awaitingBarRestore != null || !enabled.getAsBoolean()) return;
        showGestureCard(nativeCard, overview.renderedHandle());
    }

    boolean handBackGestureCard(IBinder token, Runnable restore) {
        GestureCard card = gestureCard;
        if (card == null || !token.equals(recentsOwner) || !overview.isRestingHandleVisible()) return false;
        overview.holdGestureTone(card.tone);
        // WM reassigns the IME-relative window after Shell finishes. Drawing
        // onto it before that reparent can still leave an empty display frame.
        if (card.attachment != null && !overview.isNativeNavigationRestored()) {
            card.returning = true;
            trace("keeping keyboard card through window restore");
            return false;
        }
        unmaskGestureCard(card, restore);
        return true;
    }

    private void unmaskGestureCard(GestureCard card, Runnable complete) {
        gestureCard = null;
        overview.refreshQuickSwitchPaint();
        overview.afterNavigationFrame(card.buffer, complete);
    }

    private void retireGestureCard(GestureCard card) {
        if (card == null || card.retired) return;
        if (gestureCard == card) {
            unmaskGestureCard(card, () -> retireGestureCard(card));
            return;
        }
        card.retired = true;
        if (card.buffer != null) {
            trace("gesture card released");
            removeLayer(card.buffer);
        }
        // Only the keyboard path owns the parent. Leave WM's native carrier intact.
        retireAttachment(card.attachment);
    }

    private void startNativeRecents(IBinder token, RecentsStart start) {
        long order = start.order;
        RunningTaskInfo outgoing = start.outgoing;
        if (!enabled.getAsBoolean() || overview.supersededByHome(order)) return;
        if (token.equals(recentsOwner)) return;
        retireGestureCard(gestureCard);
        nativeCard = null;
        cancelEarlierFloatingExchange(order);
        if (awaitingBarRestore != null && awaitingBarRestore.target.order < order) discardAwaitingRestore();
        recentsStartedAt = SystemClock.uptimeMillis();
        if (overviewRestingCopy != null) overviewRestingCopy.release();
        overviewRestingCopy = null;
        View handle = overview.renderedHandle();
        Display display = handle == null ? null : handle.getDisplay();
        recentsStartRotation = display == null ? -1 : display.getRotation();
        recentsOwner = token;
        handingToRecents = null;
        QuickLanding landing = quickLanding;
        boolean continuesLanding = landing != null && outgoing != null && outgoing.taskId == landing.target.taskId
                && java.util.Objects.equals(outgoing.topActivity, landing.target.activity)
                && recentsStartRotation == landing.position.rotation && order > landing.target.order;
        Boolean tone = null;
        float paint = continuesLanding ? landing.intensity : Float.NaN;
        if (outgoing != null && !Float.isFinite(paint)) {
            if (active != null && active.destination().taskId == outgoing.taskId
                    && java.util.Objects.equals(active.destination().activity, outgoing.topActivity)) paint = active.drawnTone;
            if (!Float.isFinite(paint)) paint = overview.departureTone(outgoing.taskId, outgoing.topActivity);
            if (!Float.isFinite(paint)) {
                tone = settledTone(outgoing.taskId, outgoing.topActivity);
                if (tone == null) {
                    try {
                        if (Boolean.TRUE.equals(taskTone(outgoing))) tone = true;
                    }
                    catch (IllegalAccessException unavailable) { report(unavailable); }
                }
                if (tone != null) paint = tone ? 1f : 0f;
            }
        }
        int outgoingTaskId = outgoing != null ? outgoing.taskId : -1;
        boolean hasKeyboardCard = start.card != null && start.card.attachment != null && showGestureCard(start.card, handle);
        if (hasKeyboardCard) paint = start.card.tone;
        boolean takesAppOwnership = overview.startNativeRecents(token, order, outgoingTaskId >= 0, paint,
                start.tracksCommit, hasKeyboardCard);
        if (landing != null) {
            if (continuesLanding && takesAppOwnership) {
                landing.continuingGesture = token;
                landing.continuingOrder = order;
            } else removeQuickLanding(landing);
        }
        cacheQuickSwitchFrame();
        if (!takesAppOwnership) return;
        if (start.card != null && start.card.attachment == null) {
            nativeCard = start.card;
            nativeCard.tone = paint;
        }
        if (active != null && active.destination().taskId == outgoingTaskId) handingToRecents = active;
        trace("native recents took app ownership tone=" + paint);
        if (handingToRecents != null && (hasKeyboardCard || !overview.canDrawFlatLaunch())) deferToNative();
    }

    private void finishNativeRecents(IBinder token, GestureCard card) {
        if (token.equals(recentsOwner)) {
            recentsOwner = null;
            nativeCard = null;
            recentsStartRotation = -1;
            handingToRecents = null;
            overview.settleQuickSwitchBottom();
        }
        overview.finishNativeRecents(token);
        if (card != null && gestureCard == card && card.returning && !overview.isNativeNavigationRestored()) {
            ui.postDelayed(() -> retireGestureCard(card), START_RETRY_MS);
            return;
        }
        retireGestureCard(card);
    }

    void onImeVisible() {
        // SysUiState can publish the keyboard before the app's first frame or
        // midway through its expansion. Shell still owns the opening until finish.
        cancel(true);
    }

    void cancel() { cancel(false); }

    private void cancel(boolean keepOpeningTask) {
        if (!keepOpeningTask) retireGestureCard(gestureCard);
        var exchange = floatingExchange.get();
        if (exchange != null) finishFloatingExchange(exchange, false);
        if (waiting != null && !(keepOpeningTask && waiting.target.opensTask())) {
            retireAnchor(waiting.target);
            waiting = null;
        }
        if (overviewRestingCopy != null) overviewRestingCopy.release();
        overviewRestingCopy = null;
        if (!keepOpeningTask || awaitingBarRestore == null || !awaitingBarRestore.target.opensTask())
            discardAwaitingRestore();
        if (quickLanding != null) removeQuickLanding(quickLanding);
        for (Launch exit : List.copyOf(departing)) finishDeparting(exit);
        Launch current = active;
        if (current != null && !(keepOpeningTask && current.target.opensTask())) finish(current, false);
        if (!enabled.getAsBoolean()) interrupted = null;
    }

    void navigationSurfaceRestored() {
        GestureCard card = gestureCard;
        if (card != null && card.returning && recentsOwner == null) {
            trace("restored navigation window before gesture card release");
            retireGestureCard(card);
        }
        if (openingPresentation != null) {
            if (!canKeepOpeningPresentation(openingPresentation)) {
                discardAwaitingRestore();
                return;
            }
            if (!openingPresentation.presented || !overview.canFinishPresentedOpening()) return;
            trace("opening navigation surface presented");
        }
        Launch finished = takeAwaitingRestore();
        if (finished != null) retireAfterDraw(finished);
    }

    private Launch takeAwaitingRestore() {
        Launch finished = awaitingBarRestore;
        awaitingBarRestore = null;
        ui.removeCallbacks(restoreTimeout);
        clearOpeningPresentation();
        return finished;
    }

    private void clearOpeningPresentation() {
        var presentation = openingPresentation;
        openingPresentation = null;
        if (presentation != null) {
            if (presentation.observer.isAlive()) presentation.observer.removeOnPreDrawListener(presentation);
            presentation.view.removeOnAttachStateChangeListener(presentation);
            stopOpeningPresentation(presentation.layer);
            overview.refreshQuickSwitchPaint();
        }
    }

    boolean masksRestingHandle() { return gestureCard != null || openingPresentation != null || quickLanding != null; }

    private boolean canKeepOpeningPresentation(OpeningPresentation presentation) {
        Display display = presentation.view.getDisplay();
        return awaitingBarRestore != null && presentation.view == overview.renderedHandle()
                && presentation.view.isShown() && presentation.view.getWindowVisibility() == View.VISIBLE
                && display != null && display.getRotation() == presentation.rotation
                && enabled.getAsBoolean() && overview.canPresentOpening(awaitingBarRestore.target.opensTask())
                && overview.ownsOpeningPresentation(awaitingBarRestore.target.order) && canRetireOnDraw(awaitingBarRestore);
    }

    @SuppressWarnings("deprecation")
    private void observeOpeningPresentation(Launch finished) {
        if (finished.fromQuickSwitch || finished.target.reorients || finished.target.preview
                || getViewRoot == null || getRootSurface == null) return;
        View view = overview.renderedHandle();
        Display display = view == null ? null : view.getDisplay();
        if (display == null || !view.isShown() || !overview.canPresentOpening(finished.target.opensTask())) return;
        SurfaceControl layer = null;
        try (var tx = new SurfaceControl.Transaction()) {
            Object root = getViewRoot.invoke(view);
            if (root == null || !(getRootSurface.invoke(root) instanceof SurfaceControl parent) || !parent.isValid()) return;
            int[] location = new int[2];
            view.getRootView().getLocationOnScreen(location);
            Rect frame = finished.frame.buffer;
            Bitmap transparent = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
            try {
                Bitmap pixels = transparent.copy(Bitmap.Config.HARDWARE, false);
                if (pixels == null) return;
                try {
                    layer = stageHandle(parent, frame.centerX() - location[0], frame.centerY() - location[1],
                            pixels, tx, 1f, false, "COSNavigationLandingPresentation");
                } finally { pixels.recycle(); }
            } finally { transparent.recycle(); }
            var observation = new OpeningPresentation(layer, view, display.getRotation());
            if (!canKeepOpeningPresentation(observation)) {
                stopOpeningPresentation(layer);
                return;
            }
            // This transparent, non-input child sees the compositor alpha of
            // the navigation window even while its real glyph is still masked.
            tx.setTrustedPresentationCallback(layer, new SurfaceControl.TrustedPresentationThresholds(.999f, .01f, 1),
                    ui::post, presented -> {
                        if (openingPresentation != observation) return;
                        observation.presented = presented;
                        if (presented && overview.canFinishPresentedOpening()) navigationSurfaceRestored();
                    });
            tx.apply();
            openingPresentation = observation;
            observation.observer.addOnPreDrawListener(observation);
            view.addOnAttachStateChangeListener(observation);
            overview.refreshQuickSwitchPaint();
            trace("waiting for opening navigation surface presentation");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            if (openingPresentation != null && openingPresentation.layer == layer) {
                clearOpeningPresentation();
            } else {
                stopOpeningPresentation(layer);
            }
            trace("native presentation callback unavailable");
        }
    }

    @SuppressWarnings("deprecation")
    private void stopOpeningPresentation(SurfaceControl layer) {
        if (layer == null || !layer.isValid()) return;
        try (var tx = new SurfaceControl.Transaction()) {
            tx.clearTrustedPresentationCallback(layer).reparent(layer, null).apply();
            layer.release();
        } catch (RuntimeException | LinkageError unavailable) {
            removeLayer(layer);
        }
    }

    private void discardAwaitingRestore() {
        Launch finished = takeAwaitingRestore();
        if (finished != null) {
            removeLayer(finished.layer);
            retireAnchor(finished.target);
        }
    }

    void deferToNative() {
        Launch current = active;
        if (current == null) return;
        // A sampling callback from the outgoing gesture can arrive after the
        // replacement opening or back-preview layer has already taken over.
        if (current == handingToRecents) finish(current, false, 1f);
        else if (current.target.opening || current.target.preview) drawFrame(current, current.progress);
        else finish(current, false, current.movingAlpha);
    }

    void visibilityChanged() {
        Launch current = active;
        if (current != null) {
            drawFrame(current, current.progress);
            ui.postDelayed(() -> drawFrame(current, current.progress), NativeNavigationOverview.NAV_REQUEST_GRACE_MS);
        }
    }

    private void stop(Launch current) {
        active = null;
        if (handingToRecents == current) handingToRecents = null;
        if (current.timeout != null) ui.removeCallbacks(current.timeout);
        current.animation.cancel();
        if (current.toneFade != null) current.toneFade.cancel();
    }

    private void finishDeparting(Launch exit) {
        if (!departing.remove(exit)) return;
        if (exit.timeout != null) ui.removeCallbacks(exit.timeout);
        exit.animation.cancel();
        if (exit.toneFade != null) exit.toneFade.cancel();
        removeLayer(exit.layer);
        retireAnchor(exit.target);
    }

    private boolean canContinueOpening(Launch current) {
        return active == current && current.target.opensTask() && current.layer.isValid()
                && enabled.getAsBoolean() && overview.canKeepLaunch(true)
                && !overview.hasNewerNavigationOwner(current.target.order);
    }

    private void checkLaunchTimeout(Launch current) {
        if (!canContinueOpening(current)) {
            finish(current, false);
            return;
        }
        long remaining = overview.remainingLaunchTimeout(current.target.order, FINISH_TIMEOUT_MS);
        if (remaining > 0) {
            trace("continued parallel opening after gesture reversal");
            ui.postDelayed(current.timeout, remaining);
            return;
        }
        // With the IME visible there may be no native navigation carrier or
        // early detach. Check this card's actual Shell lifetime before retiring it.
        var transitions = current.target.openingFrame.transitions;
        if (transitions == null) {
            finish(current, false);
            return;
        }
        IBinder token = current.token;
        Runnable check = current.timeout;
        Runnable expire = () -> finish(current, false);
        current.timeout = expire;
        ui.postDelayed(expire, START_RETRY_MS);
        transitions.check(token, playing -> ui.post(() -> {
            if (active != current || current.timeout != expire) return;
            ui.removeCallbacks(expire);
            if (!canContinueOpening(current) || !playing && token.equals(current.token)) {
                finish(current, false);
                return;
            }
            current.timeout = check;
            if (token.equals(current.token)) {
                trace("continued opening on active Shell track");
                ui.postDelayed(check, FINISH_TIMEOUT_MS);
            } else ui.post(check);
        }));
    }

    private void awaitReversal(Launch current, boolean completed) {
        // ColorOS can finish either leg a frame or two before its already queued
        // reversal starts. Keep the outgoing buffer until the replacement takes over.
        current.animation.cancel();
        if (current.timeout != null) ui.removeCallbacks(current.timeout);
        current.timeout = () -> finish(current, completed);
        ui.postDelayed(current.timeout, START_RETRY_MS);
        trace("holding app handle for pending reversal");
    }

    private void finish(Launch current, boolean completed) {
        finish(current, completed, Float.NaN);
    }

    private void finish(Launch current, boolean completed, float carryAlpha) {
        if (active != current) {
            finishDeparting(current);
            return;
        }
        stop(current);
        Boolean home = completed ? current.target.preview ? current.backCommitted
                : Boolean.valueOf(!current.target.opening) : null;
        trace("finished opening=" + current.target.opening + " preview=" + current.target.preview
                + " home=" + home + " lightBackground=" + current.tone.light() + " toneSource=" + current.tone.source());
        boolean directAppSwitch = current.pairedAppSwitch && recentsOwner == null;
        Target destination = current.destination();
        if (!overview.endLaunch(current.token, current.target.order, home, carryAlpha,
                Boolean.FALSE.equals(home) && current.target.opening && current.tone.light() != null
                        ? current.drawnTone : Float.NaN, destination.taskId, destination.activity, directAppSwitch)) {
            removeLayer(current.layer);
            retireAnchor(current.target);
            return;
        }
        if (completed && current.target.opening) module.handleLanded(overview.renderedHandle());
        if (!completed && Float.isFinite(current.movingAlpha)) {
            interrupted = new Handoff(current.target.taskId, current.movingAlpha,
                    SystemClock.uptimeMillis() + INTERRUPTED_HANDOFF_MS);
        }
        if (Boolean.TRUE.equals(home)) cacheQuickSwitchFrame();
        if (completed && quickLanding != null && quickLanding.target == current.target) {
            retireQuickMoving(quickLanding, () -> disposeLaunchLayers(current));
            return;
        }
        if (completed && current.target.opening && overview.waitsForOpeningCarrier(directAppSwitch) && canRetireOnDraw(current)) {
            // Selecting an adjacent app can finish its opening while the
            // navigation surface is still attached to the outgoing Recents task.
            discardAwaitingRestore();
            awaitingBarRestore = current;
            observeOpeningPresentation(current);
            ui.postDelayed(restoreTimeout, START_RETRY_MS);
            trace("waiting for native navigation surface before retiring app handle");
            return;
        }
        retireAfterDraw(current);
    }

    private boolean canRetireOnDraw(Launch current) {
        return current.movingAlpha > 0f && current.layer.isValid() && overview.isRestingHandleVisible();
    }

    private void retireAfterDraw(Launch current) {
        // Retire the temporary layer alongside the screen-bottom handle's next
        // committed buffer so a slow redraw cannot leave an empty frame.
        if (canRetireOnDraw(current)) {
            try (var t = new SurfaceControl.Transaction()) {
                Runnable retire = retireOnCommit(current, t);
                t.addTransactionCommittedListener(ui::post, () -> overview.openingFrameCommitted(current.token));
                if (applyWithHandle(t)) {
                    ui.postDelayed(retire, START_RETRY_MS);
                    return;
                }
            } catch (RuntimeException | LinkageError error) { report(error); }
        }
        disposeLaunchLayers(current);
        overview.awaitOpeningFrame(current.token);
    }

    private Runnable retireOnCommit(Launch current, SurfaceControl.Transaction tx) {
        if (current.layer.isValid()) tx.reparent(current.layer, null);
        AppJump jump = current.target.appJump;
        if (jump != null && jump.outgoingLayer != null && jump.outgoingLayer.isValid()) {
            tx.reparent(jump.outgoingLayer, null);
        }
        if (current.usingFlatCopy && current.target.attachment.flat.isValid()) {
            tx.reparent(current.target.attachment.flat, null);
        }
        Runnable retire = new Runnable() {
            private boolean retired;

            @Override public void run() {
                if (retired) return;
                retired = true;
                ui.removeCallbacks(this);
                disposeLaunchLayers(current);
            }
        };
        tx.addTransactionCommittedListener(ui::post, retire::run);
        return retire;
    }

    private void disposeLaunchLayers(Launch current) {
        removeLayer(current.layer);
        retireAnchor(current.target);
    }

    private void retireAnchor(Target target) {
        AppJump jump = target.appJump;
        if (jump != null) {
            jump.pendingPageCheck = null;
            if (jump.outgoingLayer != null) {
                removeLayer(jump.outgoingLayer);
                jump.outgoingLayer = null;
            }
            retireAttachment(jump.closing.attachment);
        }
        retireAttachment(target.attachment);
    }

    private void retireAttachment(CardAttachment attachment) {
        if (attachment == null || !attachment.beginRetirement()) return;
        StagedHandle staged = attachment.takeStagedHandle();
        if (staged != null) removeLayer(staged.layer);
        if (attachment.flatBuffer != null) {
            removeLayer(attachment.flatBuffer);
            attachment.flatBuffer = null;
        }
        attachment.clearRegistration(ui, this::report, () -> {
            if (attachment.flat != null && attachment.flat.isValid()) removeLayer(attachment.flat);
            if (attachment.anchor.release()) removeCardAnchor(attachment.anchor);
        });
    }

    private void removeCardAnchor(CardAnchor anchor) {
        var layer = anchor.layer;
        if (!anchor.excludedFromSnapshots) {
            removeLayer(layer);
            return;
        }
        Runnable release = new Runnable() {
            private boolean done;

            @Override public void run() {
                if (done) return;
                done = true;
                ui.removeCallbacks(this);
                try {
                    snapshotExclusions.unregister(layer);
                } finally {
                    releaseCardLayer(layer);
                }
            }
        };
        try (var tx = new SurfaceControl.Transaction()) {
            // Keep the server copy valid until the detach reaches the compositor.
            tx.reparent(layer, null);
            tx.addTransactionCommittedListener(ui::post, release::run);
            tx.apply();
            ui.postDelayed(release, 30_000);
        } catch (RuntimeException | LinkageError unavailable) {
            ui.post(release);
            report(unavailable);
        }
    }

    private boolean applyWithHandle(SurfaceControl.Transaction transaction) {
        View view = overview.renderedHandle();
        if (view == null || view.getWindowVisibility() != View.VISIBLE) return false;
        var root = view.getRootSurfaceControl();
        if (root == null || !root.applyTransactionOnDraw(transaction)) return false;
        view.getRootView().invalidate();
        return true;
    }

    private void removeLayer(SurfaceControl layer) {
        try (var t = new SurfaceControl.Transaction()) {
            if (layer.isValid()) t.reparent(layer, null).apply();
        } catch (RuntimeException | LinkageError error) { report(error); }
        finally { releaseCardLayer(layer); }
    }

    private void releaseCardLayer(SurfaceControl layer) {
        if (geometry == null) layer.release();
        else geometry.releaseLayer(layer);
    }

    private void report(Throwable error) {
        if (Log.isLoggable(TRACE, Log.DEBUG)) Log.d(TRACE, "App launch failed", error);
        if (failureReported) return;
        failureReported = true;
        DiagnosticReporter.detail(POINT, DiagnosticPoint.State.PARTIAL, "app transition deferred to native visibility");
        DiagnosticReporter.failure(POINT, error);
        module.log(Log.DEBUG, "COSNavigation", "App-launch handle deferred to native visibility", error);
    }

    private static void trace(String message) {
        if (Log.isLoggable(TRACE, Log.DEBUG)) Log.d(TRACE, message);
    }
}
