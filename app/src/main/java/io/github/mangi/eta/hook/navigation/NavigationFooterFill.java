package io.github.mangi.eta.hook.navigation;

import android.content.ComponentName;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Bundle;
import java.util.Arrays;

/** The only data sent from the focused window sampler to SystemUI. */
record NavigationFooterFill(ComponentName activity, int task, int rotation, int width, int height, int color,
                            int ruleVersion, boolean seedlingOverlay) {
    private static final int TOLERANCE = 18;

    NavigationFooterFill(ComponentName activity, int task, int rotation, int width, int height, int color,
                         int ruleVersion) {
        this(activity, task, rotation, width, height, color, ruleVersion, false);
    }

    NavigationFooterFill forSeedlingOverlay() {
        return new NavigationFooterFill(activity, task, rotation, width, height, color, ruleVersion, true);
    }

    float luma() {
        // Match the sRGB luma used by SurfaceFlinger's region sampling.
        return ((7 * Color.red(color) + 23 * Color.green(color) + 2 * Color.blue(color)) >> 5) / 255f;
    }

    Bundle bundle() {
        var data = new Bundle();
        data.putString("activity", activity.flattenToString());
        data.putInt("task", task);
        data.putInt("rotation", rotation);
        data.putInt("width", width);
        data.putInt("height", height);
        data.putInt("color", color);
        data.putInt("rules", ruleVersion);
        data.putBoolean("seedling_overlay", seedlingOverlay);
        return data;
    }

    static NavigationFooterFill read(Bundle data) {
        if (data == null) return null;
        String name = data.getString("activity");
        ComponentName activity = name == null ? null : ComponentName.unflattenFromString(name);
        int task = data.getInt("task", -1), rotation = data.getInt("rotation", -1);
        int width = data.getInt("width"), height = data.getInt("height"), color = data.getInt("color");
        if (activity == null || !NavigationInsetRules.validPackage(activity.getPackageName())
                || !NavigationInsetRules.validActivity(activity.getClassName()) || task < 0
                || rotation != 0 && rotation != 2 || width <= 0 || height <= 0 || Color.alpha(color) != 255) return null;
        return new NavigationFooterFill(activity, task, rotation, width, height, color, data.getInt("rules"),
                data.getBoolean("seedling_overlay"));
    }

    static int ruleVersion(NavigationInsetRules rules, int dp) { return 31 * rules.hashCode() + dp; }

    static Rect surfaceBand(Rect activity, Rect screen, Rect inset) {
        if (!activity.equals(screen) || !NavigationBottomInset.isBottomInset(inset, screen)) return null;
        var band = new Rect(inset);
        band.offset(-activity.left, -activity.top);
        return band;
    }

    static Rect sampleArea(Rect screen, Rect app, Rect inset, float density) {
        if (!screen.contains(app) || app.left != screen.left || app.right != screen.right
                || !NavigationBottomInset.isBottomInset(inset, screen)) return null;
        int horizontalMargin = screen.width() / 10;
        int bottom = inset.top - Math.max(1, Math.round(3 * density));
        int top = bottom - Math.max(16, Math.round(24 * density));
        if (top < app.top || bottom > app.bottom) return null;
        return new Rect(horizontalMargin, top - app.top, app.width() - horizontalMargin, bottom - app.top);
    }

    static Integer dominantColor(int[] pixels) {
        if (pixels == null || pixels.length < 32) return null;
        int[] red = new int[pixels.length], green = red.clone(), blue = red.clone();
        int opaque = 0;
        for (int pixel : pixels) {
            if (Color.alpha(pixel) < 250) continue;
            red[opaque] = Color.red(pixel);
            green[opaque] = Color.green(pixel);
            blue[opaque++] = Color.blue(pixel);
        }
        int majority = (pixels.length * 3 + 3) / 4;
        if (opaque < majority) return null;
        Arrays.sort(red, 0, opaque);
        Arrays.sort(green, 0, opaque);
        Arrays.sort(blue, 0, opaque);
        int median = Color.rgb(red[opaque / 2], green[opaque / 2], blue[opaque / 2]);
        int agreeing = 0;
        for (int pixel : pixels) if (Color.alpha(pixel) >= 250 && similar(pixel, median)) agreeing++;
        return agreeing >= majority ? median : null;
    }

    static boolean similar(int first, int second) {
        return Math.abs(Color.red(first) - Color.red(second)) <= TOLERANCE
                && Math.abs(Color.green(first) - Color.green(second)) <= TOLERANCE
                && Math.abs(Color.blue(first) - Color.blue(second)) <= TOLERANCE;
    }

    /** Confirms a change across two reads, with a shorter interval while it is pending. */
    static final class Samples {
        static final long CONFIRM_MS = 48, CHECK_MS = 180, MIXED_GRACE_MS = 200;
        private Integer accepted, candidate;
        private long mixedSince = -1;

        record Next(Integer color, long delay) { }

        void reset() {
            accepted = candidate = null;
            mixedSince = -1;
        }

        void resume(int color) {
            reset();
            accepted = color;
        }

        Next observe(boolean readable, Integer measured, long now) {
            if (!readable) {
                reset();
                return new Next(null, CHECK_MS);
            }
            if (measured == null) {
                candidate = null;
                if (accepted == null) return new Next(null, CHECK_MS);
                if (mixedSince < 0) mixedSince = now;
                if (now - mixedSince < MIXED_GRACE_MS) return new Next(accepted, CONFIRM_MS);
                reset();
                return new Next(null, CHECK_MS);
            }
            mixedSince = -1;
            if (accepted != null && similar(accepted, measured)) {
                candidate = null;
                return new Next(accepted, CHECK_MS);
            }
            if (candidate != null && similar(candidate, measured)) {
                accepted = measured;
                candidate = null;
                return new Next(accepted, CHECK_MS);
            }
            long delay = candidate == null ? CONFIRM_MS : CHECK_MS;
            candidate = measured;
            return new Next(accepted, delay);
        }
    }
}
