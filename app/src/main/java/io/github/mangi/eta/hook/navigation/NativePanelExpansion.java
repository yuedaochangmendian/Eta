package io.github.mangi.eta.hook.navigation;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** ColorOS panel expansion callbacks and their source panels. */
public final class NativePanelExpansion {
    public record Shade(Method callback, Object notificationPanel, Object quickSettingsPanel) { }

    private NativePanelExpansion() { }

    public static Shade shade(ClassLoader loader) throws ReflectiveOperationException {
        return shade(Class.forName("com.android.systemui.shade.ShadeExpansionStateManager", false, loader),
                Class.forName("com.android.systemui.shade.PanelType", false, loader));
    }

    static Shade shade(Class<?> owner, Class<?> panel) throws ReflectiveOperationException {
        Method callback = owner.getDeclaredMethod("onPanelExpansionChanged",
                float.class, boolean.class, boolean.class, String.class, panel);
        if (callback.getReturnType() != void.class || Modifier.isStatic(callback.getModifiers()))
            throw new NoSuchMethodException("Native shade expansion callback");
        callback.setAccessible(true);
        return new Shade(callback, panel.getField("NOTIFICATION_PANEL").get(null), panel.getField("QS_PANEL").get(null));
    }

    /** Both signatures report raw QS expansion as the first argument. */
    public static Method controls(ClassLoader loader) throws ReflectiveOperationException {
        return controls(Class.forName("com.oplus.systemui.separate.OplusSeparateNotificationAndQSExImpl",
                false, loader));
    }

    static Method controls(Class<?> owner) throws NoSuchMethodException {
        Method callback;
        try {
            callback = owner.getDeclaredMethod("updateQSExpandFraction",
                    float.class, float.class, float.class, boolean.class);
        } catch (NoSuchMethodException oldSignatureMissing) {
            callback = owner.getDeclaredMethod("updateQSExpandFraction",
                    float.class, float.class, boolean.class);
        }
        if (callback.getReturnType() != void.class || Modifier.isStatic(callback.getModifiers()))
            throw new NoSuchMethodException("Native QS expansion callback");
        callback.setAccessible(true);
        return callback;
    }
}
