package io.github.mangi.eta.hook.navigation;

import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import androidx.core.graphics.ColorUtils;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Shared settings and layout math for the gesture handle. */
public record NavigationAppearance(boolean enabled, int lengthPercent, int thicknessPercent,
                                   int bottomOffsetTenths, int darkBackgroundTint, int lightBackgroundTint,
                                   boolean opacityEnabled, int idleOpacity, int activeOpacity,
                                   int idleDelayTenths, boolean animateOpacity) {
    public static final String ENABLED = "appearance_enabled";
    public static final String SECTION = "小横条外观";
    public static final String LENGTH = "handle_length_percent";
    public static final String THICKNESS = "handle_thickness_percent";
    public static final String BOTTOM = "handle_bottom_offset_tenths_dp";
    public static final String DARK_BACKGROUND = "handle_color_on_dark";
    public static final String LIGHT_BACKGROUND = "handle_color_on_light";
    public static final String OPACITY_ENABLED = "handle_opacity_enabled";
    public static final String IDLE_OPACITY = "handle_idle_opacity_percent";
    public static final String ACTIVE_OPACITY = "handle_active_opacity_percent";
    public static final String IDLE_DELAY = "handle_idle_delay_tenths_seconds";
    public static final String OPACITY_ANIMATION = "handle_opacity_animation";
    static final int LIGHT_NAVIGATION_BARS = 1 << 4;
    public static final int DEFAULT_IDLE_DELAY = 20, MIN_IDLE_DELAY = 5, MAX_IDLE_DELAY = 300, IDLE_DELAY_STEP = 5;
    public static final int DEFAULT_IDLE_OPACITY = 65, DEFAULT_ACTIVE_OPACITY = 100;
    public static final int DEFAULT_PERCENT = 100;
    public static final int MIN_PERCENT = 50, LENGTH_MAX = 180, THICKNESS_MAX = 200, PERCENT_STEP = 5;
    public static final int MIN_BOTTOM = -40, MAX_BOTTOM = 80, BOTTOM_STEP = 5;
    public static final String COLOR_HELP = "输入十六进制颜色，例如 #FFFFFF。留空跟随系统明暗。";
    public record ColorOption(String key, String title) { }
    public static final List<ColorOption> COLORS = List.of(new ColorOption(DARK_BACKGROUND, "深色背景颜色"),
            new ColorOption(LIGHT_BACKGROUND, "浅色背景颜色"));
    private static final Pattern RGB = Pattern.compile("#?[0-9a-fA-F]{6}");

    public static NavigationAppearance from(Map<String, ?> values) {
        boolean enabled = Boolean.TRUE.equals(values.get(ENABLED));
        return new NavigationAppearance(enabled,
                number(values, LENGTH, DEFAULT_PERCENT, MIN_PERCENT, LENGTH_MAX, PERCENT_STEP),
                number(values, THICKNESS, DEFAULT_PERCENT, MIN_PERCENT, THICKNESS_MAX, PERCENT_STEP),
                number(values, BOTTOM, 0, MIN_BOTTOM, MAX_BOTTOM, BOTTOM_STEP),
                tint(storedColor(values, DARK_BACKGROUND)), tint(storedColor(values, LIGHT_BACKGROUND)),
                Boolean.TRUE.equals(values.get(OPACITY_ENABLED)),
                number(values, IDLE_OPACITY, DEFAULT_IDLE_OPACITY, 0, 100, 1),
                number(values, ACTIVE_OPACITY, DEFAULT_ACTIVE_OPACITY, 0, 100, 1),
                number(values, IDLE_DELAY, DEFAULT_IDLE_DELAY, MIN_IDLE_DELAY, MAX_IDLE_DELAY, IDLE_DELAY_STEP),
                !Boolean.FALSE.equals(values.get(OPACITY_ANIMATION)));
    }

    private static int tint(String color) {
        return color.isEmpty() ? 0 : 0xff000000 | Integer.parseInt(color.substring(1), 16);
    }

    public static boolean isColor(String key) {
        return DARK_BACKGROUND.equals(key) || LIGHT_BACKGROUND.equals(key);
    }

    public static String normalizeColor(String value) {
        String text = value.trim();
        if (text.isEmpty()) return "";
        if (!RGB.matcher(text).matches()) return null;
        return (text.startsWith("#") ? text : "#" + text).toUpperCase(Locale.ROOT);
    }

    public static String storedColor(Map<String, ?> values, String key) {
        String color = values.get(key) instanceof String text ? normalizeColor(text) : null;
        return color == null ? "" : color;
    }

    public static String colorLabel(String color) { return color.isEmpty() ? "跟随系统" : color; }

    private static int number(Map<String, ?> values, String key, int fallback, int min, int max, int step) {
        return values.get(key) instanceof Integer value && value >= min && value <= max && (value - min) % step == 0
                ? value : fallback;
    }

    boolean changesDrawing() {
        return opacityEnabled || enabled && (thicknessPercent != DEFAULT_PERCENT || bottomOffsetTenths != 0 || hasTint());
    }

    boolean hasTint() { return darkBackgroundTint != 0 || lightBackgroundTint != 0; }

    static boolean lightNavigationBackground(int appearance) {
        return (appearance & LIGHT_NAVIGATION_BARS) != 0;
    }

    static Boolean lightOpaqueBackground(int color) {
        return (color >>> 24) == 255 ? ColorUtils.calculateLuminance(color) > .5 : null;
    }

    static boolean restoresOriginalApp(boolean willFinishToHome, int recentsState) {
        // The native finish restores the pausing task in state 0. A task switch changes state.
        return !willFinishToHome && recentsState == 0;
    }

    static boolean sampledAfterLanding(long sampleAt, long landingAt, long ownerSince, long settleMs) {
        return landingAt > 0 && sampleAt >= Math.max(landingAt, ownerSince) + settleMs;
    }

    static final class HandoffTone {
        final float intensity;
        final long expiresAt;
        private final long checkAfter;
        private long stableSince;
        private float observed = Float.NaN;
        float correction = Float.NaN;
        long correctionAt;

        HandoffTone(float intensity, long checkAfter, long expiresAt) {
            this.intensity = intensity;
            this.checkAfter = checkAfter;
            this.expiresAt = expiresAt;
        }

        void resetObservation() { observed = Float.NaN; }

        float stableTarget(float nativeIntensity, long now, boolean restored, boolean confirmedOwner,
                           long stableDuration) {
            if (now < checkAfter || !restored || nativeIntensity != 0f && nativeIntensity != 1f
                    || nativeIntensity != intensity && !confirmedOwner) {
                resetObservation();
                return Float.NaN;
            }
            if (observed != nativeIntensity) {
                observed = nativeIntensity;
                stableSince = now;
            }
            return now - stableSince >= stableDuration ? observed : Float.NaN;
        }
    }

    enum ToneSource {
        UNKNOWN, THEME_HINT, TASK_HINT, WINDOW_BACKGROUND, WINDOW_REQUEST, PREVIOUS_SAMPLE, PREVIEW,
        WARM_FOOTER, RENDERED_FOOTER
    }

    record OpeningTone(Boolean light, ToneSource source) {
        float intensity() { return light == null ? Float.NaN : light ? 1f : 0f; }

        boolean acceptsFirstFooter(boolean sample) {
            // A splash can have the opposite background to the final page.
            return light == null || light == sample || switch (source) {
                case WARM_FOOTER, PREVIOUS_SAMPLE, RENDERED_FOOTER, WINDOW_REQUEST -> false;
                default -> true;
            };
        }

        OpeningTone withWindowRequest(boolean lightRequested) {
            return lightRequested && (source == ToneSource.UNKNOWN || source == ToneSource.THEME_HINT
                    || source == ToneSource.TASK_HINT || source == ToneSource.PREVIOUS_SAMPLE
                    || source == ToneSource.WARM_FOOTER) ? new OpeningTone(true, ToneSource.WINDOW_REQUEST) : this;
        }
    }

    static OpeningTone openingToneFromTheme(Boolean navigationBar, boolean requestsDarkHandle,
            Boolean windowBackground, Boolean themeBackground, Boolean taskLightHint) {
        if (windowBackground != null) return new OpeningTone(navigationBar != null ? navigationBar : windowBackground,
                ToneSource.WINDOW_BACKGROUND);
        if (requestsDarkHandle) return new OpeningTone(true, ToneSource.WINDOW_REQUEST);
        Boolean generic = themeBackground != null ? themeBackground : navigationBar;
        // A positive task flag can describe a light app even when the system theme is dark.
        if (Boolean.TRUE.equals(taskLightHint))
            return new OpeningTone(true, ToneSource.TASK_HINT);
        return new OpeningTone(generic, generic == null ? ToneSource.UNKNOWN : ToneSource.THEME_HINT);
    }

    static Boolean sampleTaskFooter(Bitmap bitmap) {
        var tones = sampleThumbnailTones(bitmap);
        return tones == null ? null : tones.footer();
    }

    record ThumbnailTones(Boolean footer, Boolean rotatedEdge, Boolean cardFooter) { }

    static boolean canReadHardwareTone(ColorSpace colorSpace) {
        // Some vendor RenderThreads abort when readback tries to tone-map unfamiliar transfer functions.
        return colorSpace != null && colorSpace.isSrgb();
    }

    static ThumbnailTones sampleThumbnailTones(Bitmap bitmap) {
        if (bitmap.isRecycled() || bitmap.getWidth() < 24 || bitmap.getHeight() < 48) return null;
        if (bitmap.getConfig() == Bitmap.Config.HARDWARE && !canReadHardwareTone(bitmap.getColorSpace())) return null;
        Bitmap scaled = Bitmap.createScaledBitmap(bitmap, 24, 64, true);
        Bitmap pixels = scaled;
        try {
            if (scaled.getConfig() == Bitmap.Config.HARDWARE) pixels = scaled.copy(Bitmap.Config.ARGB_8888, false);
            if (pixels == null) return null;
            var footer = new int[48];
            pixels.getPixels(footer, 0, 24, 0, 62, 24, 2);
            var cardFooter = new int[48];
            // Keep the two samples distinct: the app snapshot's bottom two
            // rows can contain a navigation-bar background omitted by Recents.
            pixels.getPixels(cardFooter, 0, 24, 0, 59, 24, 2);
            var left = new int[48];
            var right = new int[48];
            pixels.getPixels(left, 0, 3, 1, 18, 3, 16);
            pixels.getPixels(right, 0, 3, 20, 18, 3, 16);
            Boolean footerHint = footerTone(footer);
            Boolean cardHint = footerTone(cardFooter);
            return new ThumbnailTones(footerHint, matchingSideTone(left, right),
                    cardHint != null ? cardHint : footerHint);
        } finally {
            if (pixels != null && pixels != scaled) pixels.recycle();
            if (scaled != bitmap) scaled.recycle();
        }
    }

    static Boolean matchingSideTone(int[] left, int[] right) {
        // With a thumbnail from another display pose either vertical edge can
        // become the visible footer. The two edges must agree before using it.
        Boolean a = renderedFooterTone(left);
        return a != null && a.equals(renderedFooterTone(right)) ? a : null;
    }

    static Boolean footerTone(int[] footer) {
        int light = 0, dark = 0;
        // Ignore the center, where a captured gesture indicator may already be drawn.
        for (int i = 0; i < footer.length; i++) {
            int column = i % 24;
            if (column < 3 || column > 20 || column > 8 && column < 15) continue;
            Boolean bright = lightOpaqueBackground(footer[i]);
            if (bright == null) continue;
            if (bright) light++;
            else dark++;
        }
        return light >= 18 ? Boolean.TRUE : dark >= 18 ? Boolean.FALSE : null;
    }

    static Boolean renderedFooterTone(int[] pixels) {
        if (pixels.length == 0) return null;
        int light = 0, dark = 0;
        for (int pixel : pixels) {
            Boolean bright = lightOpaqueBackground(pixel);
            if (bright == null) continue;
            if (bright) light++;
            else dark++;
        }
        int majority = (pixels.length * 4 + 4) / 5;
        return light >= majority ? Boolean.TRUE : dark >= majority ? Boolean.FALSE : null;
    }

    record Shape(float top, float bottom, float radius) { }

    static Shape projectToCard(Shape shape, int windowHeight, int cardHeight, int restingOffsetY) {
        float scale = cardHeight / (float) windowHeight;
        return new Shape((shape.top() + restingOffsetY) * scale, (shape.bottom() + restingOffsetY) * scale,
                shape.radius() * scale);
    }

    static float blendHandoffTone(float from, float current, float remaining) {
        return current + (from - current) * NavigationHandleVisibility.ease(remaining, 0f, 1f);
    }

    Shape shape(int width, int height, int nativeHeight, float pressedHeight, int nativeBottom, int nativeRadius,
                float density) {
        float bottom = PlatformMath.clamp(height - nativeBottom - (enabled ? bottomOffsetTenths * density / 10f : 0), 1f, height);
        float thickness = PlatformMath.clamp(pressedHeight * (enabled ? thicknessPercent / 100f : 1f), 1f, bottom);
        float radius = Math.min(Math.min(width, thickness) / 2f, nativeRadius * thickness / nativeHeight);
        return new Shape(bottom - thickness, bottom, radius);
    }

    int color(int nativeColor, float darkIntensity) {
        if (!enabled || !Float.isFinite(darkIntensity) || !hasTint()) return nativeColor;
        // SystemUI uses a light glyph on dark backgrounds, and reverses it as intensity rises.
        int nearDark = darkBackgroundTint == 0 ? nativeColor : darkBackgroundTint;
        int nearLight = lightBackgroundTint == 0 ? nativeColor : lightBackgroundTint;
        int rgb = ColorUtils.blendARGB(nearDark, nearLight, PlatformMath.clamp(darkIntensity, 0f, 1f));
        return (nativeColor & 0xff000000) | (rgb & 0x00ffffff);
    }

    int opacityColor(int current, int bright, int faded, boolean idle, float darkIntensity) {
        // Fall back to the system's opacity progress when interaction events are unavailable.
        int projection = 0, distance = 0;
        for (int shift = 0; shift <= 24; shift += 8) {
            int start = (faded >>> shift) & 255;
            int delta = ((bright >>> shift) & 255) - start;
            projection += delta * (((current >>> shift) & 255) - start);
            distance += delta * delta;
        }
        float activity = distance == 0 ? (idle ? 0f : 1f) : PlatformMath.clamp(projection / (float) distance, 0f, 1f);
        return opacityAt(bright, darkIntensity, activity);
    }

    long idleDelayMillis() { return idleDelayTenths * 100L; }

    int opacityAt(int bright, float darkIntensity, float activity) {
        int alpha = Math.round((idleOpacity + (activeOpacity - idleOpacity) * activity) * 255 / 100);
        return (alpha << 24) | (color(bright, darkIntensity) & 0x00ffffff);
    }

    int activeColor(int bright, float darkIntensity) {
        int color = color(bright, darkIntensity);
        if (!opacityEnabled) return color;
        return (Math.round(activeOpacity * 255 / 100f) << 24) | (color & 0x00ffffff);
    }

    int styledWidth(int stock) {
        return enabled ? Math.max(1, Math.round(stock * lengthPercent / 100f)) : stock;
    }

    static final class Width {
        private int stock, applied;

        int update(int width, boolean nativeLayout, NavigationAppearance style) {
            if (nativeLayout || width != applied) stock = width;
            applied = style.styledWidth(stock);
            return applied;
        }
    }
}
