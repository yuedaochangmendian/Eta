package io.github.mangi.eta.hook.navigation;

import android.util.Log;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import java.lang.reflect.Method;
import java.util.ArrayList;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Follows each native panel's expansion, including a reversed drag. */
final class NavigationPanelProgress {
    interface Listener { void changed(boolean controls, float fraction); }

    private NavigationPanelProgress() { }

    static void install(NavigationFollowModule module, ClassLoader loader, ArrayList<HookHandle> hooks,
                        Listener listener) {
        installNotifications(module, loader, hooks, listener);
        try {
            var changed = NativePanelExpansion.controls(loader);
            hooks.add(module.hook(changed).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                listener.changed(true, (float) chain.getArg(0));
                return result;
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Control center progress unavailable", unavailable);
        }
        installCollapse(module, loader, hooks, listener, false);
        installCollapse(module, loader, hooks, listener, true);
    }

    private static void installNotifications(NavigationFollowModule module, ClassLoader loader,
                                             ArrayList<HookHandle> hooks, Listener listener) {
        try {
            var shade = NativePanelExpansion.shade(loader);
            hooks.add(module.hook(shade.callback()).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                // The shared animation fraction can stop short of 1 while the notification panel is fully open.
                if (chain.getArg(4) == shade.notificationPanel()) listener.changed(false, (float) chain.getArg(0));
                return result;
            }));
            return;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError olderFirmware) {
            // Retain the animation callback when the panel-specific interface is unavailable.
        }
        try {
            Class<?> type = Class.forName(
                    "com.oplus.systemui.panelanimation.OplusPanelAnimationExImpl$PanelExpandedFraction", false, loader);
            var changed = method(type, "notifyFractionChange", void.class);
            var read = method(type, "getRawFraction", float.class);
            hooks.add(module.hook(changed).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                listener.changed(false, (float) read.invoke(chain.getThisObject()));
                return result;
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Notification panel progress unavailable", unavailable);
        }
    }

    private static void installCollapse(NavigationFollowModule module, ClassLoader loader,
                                        ArrayList<HookHandle> hooks, Listener listener, boolean controls) {
        try {
            Class<?> window = Class.forName("com.android.systemui.shade.NotificationShadeWindowControllerImpl",
                    false, loader);
            Method visible = method(window, controls ? "setQSPanelVisible" : "setPanelVisible",
                    void.class, boolean.class);
            hooks.add(module.hook(visible).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                // Back and other immediate dismissals can skip the last expansion callback.
                if (Boolean.FALSE.equals(chain.getArg(0))) listener.changed(controls, 0f);
                return result;
            }));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            module.log(Log.DEBUG, "COSNavigation", "Panel window close signal unavailable", unavailable);
        }
    }
}
