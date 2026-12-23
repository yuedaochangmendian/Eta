package io.github.mangi.eta.hook.navigation;

import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Region;
import android.graphics.RegionIterator;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.WindowManager;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Composes the backdrop from the current screen frame, below the native gesture indicator. */
final class NativeBackGestureCompositorBlur {
    static final int MAX_REGIONS = 96;
    private static final DiagnosticPoint POINT = DiagnosticPoint.NAVIGATION_BACK_MATERIAL;
    private final Method createDrawable, setRadius;

    private NativeBackGestureCompositorBlur(Class<?> root) throws ReflectiveOperationException {
        createDrawable = root.getDeclaredMethod("createBackgroundBlurDrawable");
        createDrawable.setAccessible(true);
        var drawable = createDrawable.getReturnType().asSubclass(Drawable.class);
        setRadius = method(drawable, "setBlurRadius", void.class, int.class);
    }

    static NativeBackGestureCompositorBlur find(Class<?> root) {
        try {
            return new NativeBackGestureCompositorBlur(root);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    Session start(int radius) {
        return new Session(radius);
    }

    final class Session {
        private final int radius;
        private final List<Drawable> strips = new ArrayList<>();
        private int generation, width, height, visible;
        private boolean disabled, observed;

        Session(int radius) {
            this.radius = radius;
        }

        boolean draw(View view, Object root, Canvas canvas, Path mask) {
            if (disabled) return false;
            try {
                WindowManager wm = view.getContext().getSystemService(WindowManager.class);
                if (wm == null || !wm.isCrossWindowBlurEnabled()) {
                    close();
                    return false;
                }
                int currentGeneration = mask.getGenerationId();
                int currentWidth = view.getWidth(), currentHeight = view.getHeight();
                if (visible == 0 || currentGeneration != generation || currentWidth != width || currentHeight != height) {
                    List<Rect> regions = containedRegions(mask, new Rect(0, 0, currentWidth, currentHeight));
                    updateRegions(root, regions);
                    generation = currentGeneration;
                    width = currentWidth;
                    height = currentHeight;
                }
                for (int i = 0; i < visible; i++) strips.get(i).draw(canvas);
                if (visible > 0 && !observed) {
                    observed = true;
                    DiagnosticReporter.detail(POINT, DiagnosticPoint.State.ACTIVE, "sideBackBlur=windowBackdrop");
                }
                return visible > 0;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                disabled = true;
                DiagnosticReporter.failure(POINT, unavailable);
                close();
                return false;
            }
        }

        private void updateRegions(Object root, List<Rect> regions) throws ReflectiveOperationException {
            while (strips.size() < regions.size()) {
                Drawable strip = (Drawable) createDrawable.invoke(root);
                strips.add(strip);
                setRadius.invoke(strip, radius);
            }
            for (int i = 0; i < regions.size(); i++) {
                Drawable strip = strips.get(i);
                strip.setBounds(regions.get(i));
                strip.setVisible(true, false);
            }
            for (int i = regions.size(); i < visible; i++) strips.get(i).setVisible(false, false);
            visible = regions.size();
        }

        void close() {
            strips.forEach(strip -> strip.setVisible(false, false));
            strips.clear();
            visible = 0;
        }
    }

    static List<Rect> containedRegions(Path mask, Rect clip) {
        var region = new Region();
        if (clip.isEmpty() || !region.setPath(mask, new Region(clip))) return List.of();
        var bands = new ArrayList<Rect>();
        var iterator = new RegionIterator(region);
        var rect = new Rect();
        while (iterator.next(rect)) bands.add(new Rect(rect));
        if (bands.size() <= MAX_REGIONS) return bands;

        // The native Bézier has one occupied span per row. When shrinking the
        // region list, take the shared interior so blur never leaks past the edge.
        var merged = new ArrayList<Rect>();
        int rows = (bands.size() + MAX_REGIONS - 1) / MAX_REGIONS;
        for (int i = 0; i < bands.size(); i += rows) {
            Rect combined = new Rect(bands.get(i));
            for (int j = i + 1; j < Math.min(i + rows, bands.size()); j++) {
                Rect next = bands.get(j);
                if (next.top != combined.bottom) return List.of();
                combined.left = Math.max(combined.left, next.left);
                combined.right = Math.min(combined.right, next.right);
                combined.bottom = next.bottom;
            }
            if (!combined.isEmpty()) merged.add(combined);
        }
        return merged;
    }
}
