package io.github.mangi.eta.hook.navigation;

import android.content.Context;
import android.os.Handler;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Requests the real navigation inset from the keyguard window that controls it. */
final class NativeNavigationLockscreen {
    private static final int NAV_BAR = WindowInsets.Type.navigationBars();
    private static final long INSETS_RETRY_MS = 360;
    private static final int GESTURAL_NAVIGATION = 2;

    private final Handler ui;
    private final BooleanSupplier locked, enabled, sleeping;
    private final AodUiState aodState = new AodUiState();
    private final Field shadeController, nativeShow, dozing, screenOffAnimation, gestural;
    private final Method rootView, bouncerShowing;
    private WeakReference<Object> manager = new WeakReference<>(null);
    private WeakReference<WindowInsetsController> requestedController = new WeakReference<>(null);
    private final Runnable retry = this::retry;

    private NativeNavigationLockscreen(Class<?> owner, Handler ui, BooleanSupplier locked,
                                       BooleanSupplier enabled, BooleanSupplier sleeping)
            throws ReflectiveOperationException {
        this.ui = ui;
        this.locked = locked;
        this.enabled = enabled;
        this.sleeping = sleeping;
        Class<?> shade = Class.forName("com.android.systemui.statusbar.NotificationShadeWindowController",
                false, owner.getClassLoader());
        shadeController = field(owner, "mNotificationShadeWindowController", shade);
        rootView = method(shade, "getWindowRootView", ViewGroup.class);
        nativeShow = owner.getDeclaredField("mMakeNavigationBarVisibleRunnable");
        if (!Runnable.class.isAssignableFrom(nativeShow.getType()))
            throw new NoSuchFieldException(nativeShow.getName());
        nativeShow.setAccessible(true);
        dozing = field(owner, "mDozing", boolean.class);
        screenOffAnimation = field(owner, "mScreenOffAnimationPlaying", boolean.class);
        gestural = field(owner, "mGesturalNav", boolean.class);
        bouncerShowing = method(owner, "isBouncerShowing", boolean.class);
    }

    static NativeNavigationLockscreen install(NavigationFollowModule module, ClassLoader loader,
            ArrayList<HookHandle> hooks, Handler ui, BooleanSupplier locked,
            BooleanSupplier enabled, BooleanSupplier sleeping, Runnable onHandleVisibilityChanged) {
        try {
            Class<?> owner = Class.forName("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager",
                    false, loader);
            var lockscreen = new NativeNavigationLockscreen(owner, ui, locked, enabled, sleeping);
            Method update = method(owner, "updateStates", void.class);
            hooks.add(module.hook(update).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                Object instance = chain.getThisObject();
                if (ui.getLooper().isCurrentThread()) lockscreen.update(instance);
                else ui.post(() -> lockscreen.update(instance));
                return result;
            }));
            lockscreen.installAodObserver(module, loader, hooks, onHandleVisibilityChanged);
            return lockscreen;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Lockscreen navigation inset unavailable", unavailable);
            return null;
        }
    }

    private void installAodObserver(NavigationFollowModule module, ClassLoader loader,
            ArrayList<HookHandle> hooks, Runnable onHandleVisibilityChanged) {
        try {
            String name = "com.oplus.systemui.aod.display.SmoothTransitionController";
            Class<?> controller = Class.forName(name, false, loader);
            Class<?> state = Class.forName(name + "$SmoothTransitionUiState", false, loader);
            if (!state.isEnum()) return;
            Method update = method(controller, "updateCurrentUiState", void.class, state, boolean.class);
            hooks.add(module.hook(update).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (chain.getArg(0) instanceof Enum<?> next) {
                    Runnable apply = () -> onAodStateChanged(next.name(), onHandleVisibilityChanged);
                    if (ui.getLooper().isCurrentThread()) apply.run();
                    else ui.post(apply);
                }
                return chain.proceed();
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Panoramic AOD navigation state unavailable", unavailable);
        }
    }

    private void onAodStateChanged(String next, Runnable onHandleVisibilityChanged) {
        boolean wasSuppressed = suppressesHandle();
        aodState.update(next);
        boolean suppressed = suppressesHandle();
        if (wasSuppressed == suppressed || !locked.getAsBoolean()) return;
        onHandleVisibilityChanged.run();
        if (suppressed) ui.removeCallbacks(retry);
        else if ("KEYGUARD".equals(next)) onScreenOn();
    }

    boolean suppressesHandle() {
        return enabled.getAsBoolean() && aodState.hideElements();
    }

    private void update(Object owner) {
        if (manager.get() != owner) manager = new WeakReference<>(owner);
        refresh(false);
    }

    void onScreenOn() {
        ui.removeCallbacks(retry);
        if (!enabled.getAsBoolean() || !locked.getAsBoolean() || suppressesHandle()) return;
        refresh(false);
        // Insets control can arrive after keyguard has turned the screen on.
        ui.postDelayed(retry, INSETS_RETRY_MS);
    }

    void refresh() {
        refresh(false);
    }

    private void retry() {
        refresh(true);
    }

    private void refresh(boolean retryRequest) {
        WindowInsetsController previous = requestedController.get();
        if (!locked.getAsBoolean() || sleeping.getAsBoolean()) {
            ui.removeCallbacks(retry);
            requestedController.clear();
            return;
        }
        Object owner = manager.get();
        if (owner == null) return;
        try {
            boolean bouncer = (boolean) bouncerShowing.invoke(owner);
            if (!enabled.getAsBoolean() || bouncer) {
                if (retryRequest && Log.isLoggable("COSNavVisibility", Log.DEBUG)) {
                    Log.d("COSNavVisibility", "lockscreen inset skipped: bouncer=" + bouncer);
                }
                ui.removeCallbacks(retry);
                requestedController.clear();
                if (previous != null) previous.hide(NAV_BAR);
                return;
            }
            // AOD can report the display on before keyguard dismissal. Even a delayed retry must
            // leave the lockscreen inset alone until the firmware actually enters keyguard.
            if (suppressesHandle()) {
                ui.removeCallbacks(retry);
                return;
            }
            if (!retryRequest && (dozing.getBoolean(owner) || screenOffAnimation.getBoolean(owner))) {
                requestedController.clear();
                return;
            }
            Object shade = shadeController.get(owner);
            if (shade == null || !(rootView.invoke(shade) instanceof View root) || !root.isAttachedToWindow()) {
                if (retryRequest && Log.isLoggable("COSNavVisibility", Log.DEBUG)) {
                    Log.d("COSNavVisibility", "lockscreen inset skipped: shade window detached");
                }
                return;
            }
            Display display = root.getDisplay();
            if (display == null || display.getDisplayId() != Display.DEFAULT_DISPLAY) return;
            Context context = root.getContext();
            PowerManager power = context.getSystemService(PowerManager.class);
            boolean interactive = power != null && power.isInteractive();
            boolean gestures = gestural.getBoolean(owner) || Settings.Secure.getInt(
                    context.getContentResolver(), "navigation_mode", -1) == GESTURAL_NAVIGATION;
            if (retryRequest && Log.isLoggable("COSNavVisibility", Log.DEBUG)) {
                Log.d("COSNavVisibility", "lockscreen display=" + display.getState() + " interactive="
                        + interactive + " gestural=" + gestures + " stockDozing=" + dozing.getBoolean(owner)
                        + " stockScreenOffAnimation=" + screenOffAnimation.getBoolean(owner));
            }
            if (display.getState() != Display.STATE_ON || !interactive || !gestures) return;
            var controller = root.getWindowInsetsController();
            if (controller == null) return;
            var insets = root.getRootWindowInsets();
            boolean visible = insets != null && insets.isVisible(NAV_BAR);
            if (!retryRequest && (controller == previous || visible)) return;
            if (!(nativeShow.get(owner) instanceof Runnable show)) return;
            if (!visible) requestedController = new WeakReference<>(controller);
            // The stock runnable makes the navigation view visible and asks the
            // shade's own InsetsController to show the primary navigation source.
            show.run();
            if (Log.isLoggable("COSNavVisibility", Log.DEBUG)) Log.d("COSNavVisibility", "requested lockscreen navigation inset");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            requestedController.clear();
            if (retryRequest) Log.d("COSNavVisibility", "Lockscreen navigation inset request failed", unavailable);
        }
    }
}
