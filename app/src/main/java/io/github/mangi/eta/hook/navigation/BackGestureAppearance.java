package io.github.mangi.eta.hook.navigation;

import java.util.Map;

/** Independent controls for the two native back-indicator materials. */
public record BackGestureAppearance(int mode, int blurRadiusDp, int tintPercent,
                                    int materialRadiusPercent, int materialOpacityPercent, boolean liveBackground) {
    public static final int DEFAULT = 0, BLUR = 1, SYSTEM = 2, HIDDEN = 3;
    public static final String MODE = "side_back_material";
    public static final String BLUR_RADIUS = "side_back_blur_radius_dp";
    public static final String BLUR_TINT = "side_back_blur_tint_percent";
    public static final String MATERIAL_RADIUS = "side_back_material_radius_percent";
    public static final String MATERIAL_OPACITY = "side_back_material_opacity_percent";
    public static final String LIVE_BACKGROUND = "side_back_live_background";
    public static final int DEFAULT_BLUR_RADIUS = 22, MIN_BLUR_RADIUS = 4, MAX_BLUR_RADIUS = 40;
    public static final int DEFAULT_TINT = 24, MIN_MATERIAL_RADIUS = 0;
    static final BackGestureAppearance ORIGINAL = from(Map.of());

    public static BackGestureAppearance from(Map<String, ?> values) {
        return new BackGestureAppearance(mode(values),
                number(values, BLUR_RADIUS, DEFAULT_BLUR_RADIUS, MIN_BLUR_RADIUS, MAX_BLUR_RADIUS),
                number(values, BLUR_TINT, DEFAULT_TINT, 0, 100),
                number(values, MATERIAL_RADIUS, 100, MIN_MATERIAL_RADIUS, 100),
                number(values, MATERIAL_OPACITY, 100, 0, 100),
                Boolean.TRUE.equals(values.get(LIVE_BACKGROUND)));
    }

    public static boolean visible(String key, Map<String, ?> values) {
        return switch (key) {
            case BLUR_RADIUS, BLUR_TINT -> mode(values) == BLUR;
            case MATERIAL_RADIUS, MATERIAL_OPACITY -> mode(values) == SYSTEM;
            case LIVE_BACKGROUND -> mode(values) == BLUR || mode(values) == SYSTEM;
            default -> true;
        };
    }

    static boolean isPreference(String key) {
        return switch (key) {
            case MODE, BLUR_RADIUS, BLUR_TINT, MATERIAL_RADIUS, MATERIAL_OPACITY, LIVE_BACKGROUND -> true;
            default -> false;
        };
    }

    private static int mode(Map<String, ?> values) {
        return values.get(MODE) instanceof Integer index && index >= DEFAULT && index <= HIDDEN ? index : DEFAULT;
    }

    private static int number(Map<String, ?> values, String key, int fallback, int min, int max) {
        return values.get(key) instanceof Integer n ? PlatformMath.clamp(n, min, max) : fallback;
    }

    int tintAlpha(int nativeAlpha) {
        float strength = mode == BLUR ? tintPercent / 100f
                : DEFAULT_TINT / 100f * materialOpacityPercent / 100f;
        return Math.round(nativeAlpha * strength);
    }

    int materialAlpha() {
        return Math.round(255 * materialOpacityPercent / 100f);
    }

    int materialRadiusPx(int nativeRadius) {
        // The native drawable unregisters at zero. Keep sampling for the material shader.
        return Math.max(1, Math.round(nativeRadius * materialRadiusPercent / 100f));
    }
}
