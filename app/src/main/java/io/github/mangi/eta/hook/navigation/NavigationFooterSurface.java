package io.github.mangi.eta.hook.navigation;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

import android.graphics.Color;
import android.graphics.Rect;
import android.view.SurfaceControl;
import java.lang.reflect.Method;

/** Places the fill inside the app Activity's own surface tree. */
final class NavigationFooterSurface {
    private final Method colorLayer, setColor, relativeLayer, crop;

    NavigationFooterSurface() throws NoSuchMethodException {
        var builder = SurfaceControl.Builder.class;
        var transaction = SurfaceControl.Transaction.class;
        colorLayer = method(builder, "setColorLayer", builder);
        setColor = method(transaction, "setColor", transaction, SurfaceControl.class, float[].class);
        relativeLayer = method(transaction, "setRelativeLayer", transaction, SurfaceControl.class,
                SurfaceControl.class, int.class);
        crop = method(transaction, "setWindowCrop", transaction, SurfaceControl.class, int.class, int.class);
    }

    SurfaceControl create(SurfaceControl parent, SurfaceControl window, Rect band, int color)
            throws ReflectiveOperationException {
        var builder = new SurfaceControl.Builder().setName("COSApplicationNavigationFill").setParent(parent);
        colorLayer.invoke(builder);
        SurfaceControl layer = builder.build();
        boolean committed = false;
        try (var transaction = new SurfaceControl.Transaction()) {
            relativeLayer.invoke(transaction, layer, window, 1);
            crop.invoke(transaction, layer, band.width(), band.height());
            setColor.invoke(transaction, layer, rgb(color));
            transaction.setPosition(layer, band.left, band.top).setVisibility(layer, true).apply();
            committed = true;
            return layer;
        } finally {
            if (!committed) remove(layer);
        }
    }

    void recolor(SurfaceControl layer, int color) throws ReflectiveOperationException {
        try (var transaction = new SurfaceControl.Transaction()) {
            setColor.invoke(transaction, layer, rgb(color));
            transaction.apply();
        }
    }

    static void remove(SurfaceControl layer) {
        try (var transaction = new SurfaceControl.Transaction()) {
            if (layer.isValid()) transaction.reparent(layer, null).apply();
        } finally {
            layer.release();
        }
    }

    private static float[] rgb(int color) {
        return new float[]{Color.red(color) / 255f, Color.green(color) / 255f, Color.blue(color) / 255f};
    }
}
