package io.github.mangi.eta.hook.navigation;

import android.os.Handler;
import android.os.IBinder;
import android.util.Log;
import android.view.Display;
import android.view.SurfaceControl;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Coordinates the real navigation surface with the recents transaction that carries it. */
final class NativeNavigationHandoff {
    private static final String WM = "com.android.server.wm.";
    private static final long ANIMATION_RECHECK_MS = 64;
    private static final int MAX_ANIMATION_RECHECKS = 32;
    private final NavigationFollowModule module;
    private final Field transitionController, navAttached, windowToken, fadeDisplay;
    private final Method startTransaction, displayPolicy, navigationBar, displayId, asyncRotation;
    private final Method pendingTransaction, parent, surface;
    private final NavigationCardCrop.Transport crop;
    private final ThreadLocal<Start> starting = new ThreadLocal<>();
    private final ThreadLocal<Attachment> restoring = new ThreadLocal<>();
    private final ThreadLocal<Boolean> launcherDetach = new ThreadLocal<>();
    private final ArrayList<Carrier> carriers = new ArrayList<>();
    private FinishHandoff finishHandoff;
    // WindowManager reads and writes the native attachment flag under its global lock.
    private Attachment attached;
    private boolean reportedFailure;

    private static final class Attachment {
        final Object controller, token, display;
        final Handler handler;
        Carrier carrier;
        boolean reparented;

        Attachment(Object controller, Object token, Object display, Handler handler) {
            this.controller = controller;
            this.token = token;
            this.display = display;
            this.handler = handler;
        }
    }

    record Start(Attachment attachment, Object info, SurfaceControl.Transaction transaction,
                 SurfaceControl.Transaction finish, SurfaceControl navSurface, SurfaceControl navParent,
                 Attachment replaced, Start previous) { }

    private record FinishHandoff(Method transaction, Method ime, Method visible,
                                 Method layer, Method containerLayer, Field windowManager, Field windowLock,
                                 Method animationLeash, Method scheduleAnimation, Field handler) { }

    enum Commit { START, FINISH, RESTORE, REPLACED }

    static final class CarrierCommits {
        private boolean started, finished, restored, replaced;

        void record(Commit commit) {
            switch (commit) {
                case START -> started = true;
                case FINISH -> finished = true;
                case RESTORE -> restored = true;
                case REPLACED -> {
                    restored = true;
                    replaced = true;
                }
            }
        }

        boolean ready() { return started && finished && restored; }

        boolean needsCurrentNavigation(boolean mayOwnCurrentToken) {
            return mayOwnCurrentToken && !replaced;
        }

        Commit replacementCommit() {
            // If the earlier start is still queued, it could reattach the real
            // surface after this replacement. Require a canonical restore in that case.
            return started ? Commit.REPLACED : Commit.RESTORE;
        }
    }

    private final class Carrier {
        final Attachment owner;
        final SurfaceControl surface;
        final CarrierCommits commits = new CarrierCommits();
        NavigationCardCrop.Registration cropRegistration;

        Carrier(Attachment owner, SurfaceControl surface) {
            this.owner = owner;
            this.surface = surface;
        }

        void listen(SurfaceControl.Transaction transaction, Commit commit) {
            transaction.addTransactionCommittedListener(owner.handler::post, () -> cleanUp(owner, this, commit, 0));
        }
    }

    private void cleanUp(Attachment owner, Carrier committed, Commit commit, int attempts) {
        FinishHandoff api = finishHandoff;
        if (api == null) return;
        try {
            Object wm = api.windowManager.get(owner.display);
            synchronized (api.windowLock.get(wm)) {
                if (committed != null) committed.commits.record(commit);
                var ready = new ArrayList<Carrier>();
                var current = new ArrayList<Carrier>();
                boolean waitingForCurrent = navAttached.getBoolean(owner.controller);
                Object navWindow = navigationBar.invoke(displayPolicy.invoke(owner.display));
                Object navToken = navWindow == null ? null : windowToken.get(navWindow);
                for (Carrier carrier : carriers) {
                    if (carrier.owner.controller != owner.controller || carrier.owner.display != owner.display) continue;
                    // The completed handoff to a newer carrier proves the older one
                    // no longer contains the live navigation. It can retire on its own.
                    if (carrier.commits.needsCurrentNavigation(navToken == null || carrier.owner.token == navToken)) {
                        if (carrier.commits.ready()) current.add(carrier);
                        else waitingForCurrent = true;
                    } else if (carrier.commits.ready()) ready.add(carrier);
                }
                boolean restoreCurrent = navToken != null && !waitingForCurrent && !current.isEmpty();
                if (restoreCurrent && (asyncRotation.invoke(owner.display) != null
                        || api.animationLeash.invoke(navToken) != null)) {
                    if (attempts < MAX_ANIMATION_RECHECKS)
                        owner.handler.postDelayed(() -> cleanUp(owner, null, null, attempts + 1), ANIMATION_RECHECK_MS);
                    restoreCurrent = false;
                }
                if (ready.isEmpty() && !restoreCurrent) return;
                var transaction = (SurfaceControl.Transaction) pendingTransaction.invoke(owner.display);
                if (restoreCurrent) {
                    var child = (SurfaceControl) surface.invoke(navToken);
                    var target = originalSurface(current.get(0).owner);
                    if (child != null && child.isValid() && target != null && target.isValid()) {
                        // A restore commit alone does not prove the token left its carrier.
                        // Reparent the token and remove these carriers atomically.
                        transaction.reparent(child, target).setLayer(child, (int) api.layer.invoke(navToken));
                        ready.addAll(current);
                    }
                }
                if (ready.isEmpty()) return;
                for (Carrier carrier : ready)
                    if (carrier.surface.isValid()) transaction.reparent(carrier.surface, null);
                api.scheduleAnimation.invoke(wm);
                for (Carrier carrier : ready) {
                    carriers.remove(carrier);
                    if (carrier.cropRegistration != null) carrier.cropRegistration.clear();
                    carrier.surface.release();
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { reportFailure(error); }
    }

    private NativeNavigationHandoff(NavigationFollowModule module, ClassLoader loader, Class<?> transition,
            Class<?> display, Class<?> policy, Class<?> window) throws ReflectiveOperationException {
        this.module = module;
        Class<?> controller = Class.forName(WM + "TransitionController", false, loader);
        Class<?> container = Class.forName(WM + "WindowContainer", false, loader);
        Class<?> token = Class.forName(WM + "WindowToken", false, loader);
        Class<?> fade = Class.forName(WM + "FadeAnimationController", false, loader);
        Class<?> rotation = Class.forName(WM + "AsyncRotationController", false, loader);
        transitionController = field(transition, "mController", controller);
        navAttached = field(controller, "mNavigationBarAttachedToApp", boolean.class);
        windowToken = field(window, "mToken", token);
        fadeDisplay = field(fade, "mDisplayContent", display);
        startTransaction = method(transition, "getStartTransaction", SurfaceControl.Transaction.class);
        displayPolicy = method(display, "getDisplayPolicy", policy);
        navigationBar = method(policy, "getNavigationBar", window);
        displayId = method(policy, "getDisplayId", int.class);
        asyncRotation = method(display, "getAsyncRotationController", rotation);
        pendingTransaction = method(container, "getPendingTransaction", SurfaceControl.Transaction.class);
        parent = method(container, "getParent", container);
        surface = method(container, "getSurfaceControl", SurfaceControl.class);
        NavigationCardCrop.Transport transport;
        try { transport = new NavigationCardCrop.Transport(loader); }
        catch (ReflectiveOperationException | LinkageError unavailable) { transport = null; }
        crop = transport;
    }

    static NativeNavigationHandoff install(NavigationFollowModule module, ClassLoader loader, Class<?> transition,
            Class<?> display, Class<?> policy, Class<?> window, Method restore, ArrayList<HookHandle> hooks) {
        var newHooks = new ArrayList<HookHandle>();
        try {
            var handoff = new NativeNavigationHandoff(module, loader, transition, display, policy, window);
            Class<?> navFade = Class.forName(WM + "NavBarFadeAnimationController", false, loader);
            Method fade = method(navFade, "fadeWindowToken", void.class, boolean.class);
            if (!module.deoptimize(restore)) return null;
            newHooks.add(module.hook(handoff.pendingTransaction).setExceptionMode(ExceptionMode.PASSTHROUGH)
                    .intercept(chain -> {
                        Start start = handoff.starting.get();
                        if (start != null && chain.getThisObject() == start.attachment.token) return start.transaction;
                        return chain.proceed();
                    }));
            newHooks.add(module.hook(restore).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Attachment attachment = handoff.claimRestore(chain.getThisObject());
                if (attachment == null) return chain.proceed();
                Attachment previous = handoff.restoring.get();
                handoff.restoring.set(attachment);
                try { return chain.proceed(); }
                finally {
                    if (previous == null) handoff.restoring.remove();
                    else handoff.restoring.set(previous);
                    if (attachment.carrier == null && attachment.handler != null)
                        attachment.handler.post(() -> handoff.cleanUp(attachment, null, null, 0));
                }
            }));
            newHooks.add(module.hook(fade).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Attachment attachment = handoff.restoring.get();
                if (attachment != null && (boolean) chain.getArg(0)
                        && !Boolean.TRUE.equals(handoff.launcherDetach.get())
                        && handoff.restoreWithoutFade(chain.getThisObject(), attachment)) return null;
                return chain.proceed();
            }));
            handoff.installLauncherDetach(newHooks);
            handoff.installFinishHandoff(transition, display, newHooks);
            hooks.addAll(newHooks);
            return handoff;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            newHooks.forEach(HookHandle::unhook);
            module.log(Log.DEBUG, "COSNavigation", "Navigation handoff interface unavailable", unsupported);
            return null;
        }
    }

    private void installLauncherDetach(ArrayList<HookHandle> hooks) {
        try {
            var detach = method(navAttached.getDeclaringClass(), "legacyDetachNavigationBarFromApp",
                    void.class, IBinder.class);
            if (!module.deoptimize(detach)) return;
            hooks.add(module.hook(detach).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                if (attached == null || attached.controller != chain.getThisObject()) return chain.proceed();
                // When Launcher requests an early detach, let WindowManager use its home fade.
                launcherDetach.set(true);
                try { return chain.proceed(); }
                finally { launcherDetach.remove(); }
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Early launcher navigation detach unavailable", unavailable);
        }
    }

    private void installFinishHandoff(Class<?> transition, Class<?> display, ArrayList<HookHandle> hooks) {
        try {
            Method ime = display.getDeclaredMethod("getImeContainer");
            Class<?> container = surface.getDeclaringClass();
            if (!container.isAssignableFrom(ime.getReturnType())) return;
            ime.setAccessible(true);
            Class<?> wm = Class.forName(WM + "WindowManagerService", false, display.getClassLoader());
            Class<?> lock = Class.forName(WM + "WindowManagerGlobalLock", false, display.getClassLoader());
            var api = new FinishHandoff(method(transition, "getFinishTransaction", SurfaceControl.Transaction.class),
                    ime, method(container, "isVisible", boolean.class), method(container, "getLastLayer", int.class),
                    method(SurfaceControl.Builder.class, "setContainerLayer", SurfaceControl.Builder.class),
                    field(container, "mWmService", wm), field(wm, "mGlobalLock", lock),
                    method(container, "getAnimationLeash", SurfaceControl.class),
                    method(wm, "scheduleAnimationLocked", void.class),
                    field(navAttached.getDeclaringClass(), "mHandler", Handler.class));
            Method reparent = method(SurfaceControl.Transaction.class, "reparent", SurfaceControl.Transaction.class,
                    SurfaceControl.class, SurfaceControl.class);
            hooks.add(module.hook(reparent).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(chain -> {
                Start start = starting.get();
                if (start != null && chain.getThisObject() == start.transaction && start.navSurface != null
                        && chain.getArg(0) == start.navSurface && chain.getArg(1) instanceof SurfaceControl destination
                        && destination != start.navParent) {
                    SurfaceControl carrier = stageFinishHandoff(start, destination, api);
                    Object result = carrier == null ? chain.proceed()
                            : chain.proceed(new Object[]{start.navSurface, carrier});
                    start.attachment.reparented = true;
                    // A new native recents transition can claim the bar before its previous finish.
                    if (start.replaced != null && start.replaced.carrier != null) {
                        Commit completion = start.replaced.carrier.commits.replacementCommit();
                        retireCarrier(start.replaced, start.transaction, completion);
                    }
                    return result;
                }
                Attachment attachment = restoring.get();
                if (attachment == null || attachment.carrier == null) return chain.proceed();
                Object result = chain.proceed();
                retireCarrierWhenRestored(attachment, (SurfaceControl.Transaction) chain.getThisObject(),
                        chain.getArg(0), chain.getArg(1));
                return result;
            }));
            finishHandoff = api;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Navigation finish transaction interface unavailable", unavailable);
        }
    }

    Start begin(Object transition, Object display, Object info) {
        try {
            Object controller = transitionController.get(transition);
            boolean alreadyAttached = navAttached.getBoolean(controller);
            if (!alreadyAttached) attached = null;
            else if (finishHandoff == null || attached == null || attached.controller != controller
                    || attached.display != display) return null;
            Object policy = displayPolicy.invoke(display);
            if ((int) displayId.invoke(policy) != Display.DEFAULT_DISPLAY) return null;
            Object window = navigationBar.invoke(policy);
            Object token = window == null ? null : windowToken.get(window);
            if (token != null && startTransaction.invoke(transition) instanceof SurfaceControl.Transaction transaction) {
                if (alreadyAttached && attached.token != token) return null;
                SurfaceControl.Transaction finish = finishHandoff == null ? null
                        : (SurfaceControl.Transaction) finishHandoff.transaction.invoke(transition);
                SurfaceControl navSurface = finishHandoff == null ? null : (SurfaceControl) surface.invoke(token);
                Handler handler = finishHandoff == null ? null : (Handler) finishHandoff.handler.get(controller);
                var attachment = new Attachment(controller, token, display, handler);
                SurfaceControl navParent = navSurface == null ? null : originalSurface(attachment);
                Start frame = new Start(attachment, info, transaction, finish, navSurface, navParent, attached, starting.get());
                starting.set(frame);
                return frame;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { reportFailure(error); }
        return null;
    }

    private SurfaceControl stageFinishHandoff(Start start, SurfaceControl app, FinishHandoff api) {
        Attachment attachment = start.attachment;
        if (start.finish == null || attachment.handler == null || attachment.carrier != null || !app.isValid()) return null;
        SurfaceControl carrier = null;
        try {
            Object ime = api.ime.invoke(attachment.display);
            if (ime != null && (boolean) api.visible.invoke(ime)) return null;
            SurfaceControl target = start.navParent;
            if (target == null || !target.isValid()) return null;
            int layer = (int) api.layer.invoke(attachment.token);
            var builder = new SurfaceControl.Builder().setName("COSGestureHandleTransit").setParent(app);
            api.containerLayer.invoke(builder);
            carrier = builder.build();
            start.transaction.setLayer(carrier, Integer.MAX_VALUE).setVisibility(carrier, true);
            // Only this transition's carrier moves at finish. The persistent navigation token
            // may already belong to a newer gesture when an older transition finishes.
            start.finish.reparent(carrier, target).setLayer(carrier, layer);
            var lease = new Carrier(attachment, carrier);
            lease.listen(start.transaction, Commit.START);
            lease.listen(start.finish, Commit.FINISH);
            carriers.add(lease);
            attachment.carrier = lease;
            if (crop != null && start.info != null) {
                try {
                    lease.cropRegistration = crop.attachToRecents(start.info, carrier);
                    if (lease.cropRegistration != null) start.finish.setPosition(carrier, 0f, 0f);
                }
                catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { reportFailure(unavailable); }
            }
            return carrier;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            if (carrier != null) carrier.release();
            reportFailure(error);
            return null;
        }
    }

    private void retireCarrierWhenRestored(Attachment attachment, SurfaceControl.Transaction transaction,
                                            Object child, Object target) {
        try {
            if (child != surface.invoke(attachment.token) || target == null) return;
            Carrier carrier = attachment.carrier;
            if (carrier == null || target != originalSurface(attachment) && (!Boolean.TRUE.equals(launcherDetach.get())
                    || target == carrier.surface || asyncRotation.invoke(attachment.display) != null))
                return;
            retireCarrier(attachment, transaction, Commit.RESTORE);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { reportFailure(error); }
    }

    private void retireCarrier(Attachment attachment, SurfaceControl.Transaction transaction, Commit completion) {
        Carrier carrier = attachment.carrier;
        attachment.carrier = null;
        try {
            carrier.listen(transaction, completion);
        } catch (RuntimeException | LinkageError error) { reportFailure(error); }
    }

    private SurfaceControl originalSurface(Attachment attachment) throws ReflectiveOperationException {
        Object originalParent = parent.invoke(attachment.token);
        return originalParent == null ? null : (SurfaceControl) surface.invoke(originalParent);
    }

    void end(Start start) {
        if (start.previous == null) starting.remove();
        else starting.set(start.previous);
        try {
            if ((start.replaced == null || start.attachment.reparented)
                    && navAttached.getBoolean(start.attachment.controller)) attached = start.attachment;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { reportFailure(error); }
    }

    private Attachment claimRestore(Object transition) {
        Attachment attachment = attached;
        if (attachment == null) return null;
        try {
            if (attachment.controller != transitionController.get(transition)) return null;
            attached = null;
            return navAttached.getBoolean(attachment.controller) ? attachment : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { reportFailure(error); }
        return null;
    }

    private boolean restoreWithoutFade(Object fade, Attachment attachment) {
        try {
            Object display = fadeDisplay.get(fade);
            if (display != attachment.display || asyncRotation.invoke(display) != null) return false;
            Object window = navigationBar.invoke(displayPolicy.invoke(display));
            if (window == null || windowToken.get(window) != attachment.token) return false;
            var child = (SurfaceControl) surface.invoke(attachment.token);
            var target = originalSurface(attachment);
            if (child == null || !child.isValid() || target == null || !target.isValid()) return false;
            // Use the same reparent operation as the native non-animated restoration branch.
            ((SurfaceControl.Transaction) pendingTransaction.invoke(display)).reparent(child, target);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            reportFailure(error);
            return false;
        }
    }

    private void reportFailure(Throwable error) {
        if (reportedFailure) return;
        reportedFailure = true;
        module.log(Log.WARN, "COSNavigation", "Navigation handoff deferred to native behavior", error);
    }
}
