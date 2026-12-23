package io.github.mangi.eta.hook.navigation;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Width-relative curves shared by the Shell and Launcher renderers. */
public record NavigationTransitionMotion(int openStart, int openEnd, int closeStart, int closeEnd,
                                         Fade openFade, Fade closeFade) {
    public static final String OPEN_START = "handle_open_width_start";
    public static final String OPEN_END = "handle_open_width_end";
    public static final String CLOSE_START = "handle_close_width_start";
    public static final String CLOSE_END = "handle_close_width_end";
    public static final String OPEN_CURVE = "handle_open_fade_curve";
    public static final String CLOSE_CURVE = "handle_close_fade_curve";
    public static final String OPEN_STRENGTH = "handle_open_fade_strength";
    public static final String CLOSE_STRENGTH = "handle_close_fade_strength";
    private static final Fade DEFAULT_FADE = new Fade(Preset.SLOW_ENDS, 100);
    public static final NavigationTransitionMotion DEFAULT =
            new NavigationTransitionMotion(45, 90, 90, 35, DEFAULT_FADE, DEFAULT_FADE);

    enum Kind { OPEN_HOME, CLOSE_HOME, OPEN_RECENTS, ENTER_RECENTS, QUICK_SWITCH }

    public enum Preset {
        LINEAR("线性"), SLOW_ENDS("两端慢"), FAST_START("前段快"), FAST_END("后段快");

        private static final Preset[] BY_INDEX = values();
        public static final List<String> LABELS = Arrays.stream(BY_INDEX).map(preset -> preset.label).toList();
        private final String label;

        Preset(String label) { this.label = label; }

        static Preset from(Object index) {
            return index instanceof Integer value && value >= 0 && value < BY_INDEX.length
                    ? BY_INDEX[value] : SLOW_ENDS;
        }

        private float evaluate(float progress) {
            return switch (this) {
                case LINEAR -> progress;
                case SLOW_ENDS -> progress * progress * (3f - 2f * progress);
                case FAST_START -> 1f - (1f - progress) * (1f - progress);
                case FAST_END -> progress * progress;
            };
        }
    }

    public record Fade(Preset preset, int strength) {
        float alpha(float widthProgress, boolean closing) {
            if (preset == Preset.LINEAR || strength == 0) return widthProgress;
            // Preserve the original smoothstep arithmetic on the symmetric default curve.
            float eased = closing && preset != Preset.SLOW_ENDS
                    ? 1f - preset.evaluate(1f - widthProgress) : preset.evaluate(widthProgress);
            return strength == 100 ? eased : widthProgress + (eased - widthProgress) * (strength / 100f);
        }
    }

    public static boolean enabled(Map<String, ?> values) {
        return Boolean.TRUE.equals(values.get("enabled"))
                && Boolean.TRUE.equals(values.get(NavigationFollowModule.TRANSITION_OPTIMIZATIONS));
    }

    public static boolean isTimingParameter(String key) {
        return switch (key) {
            case OPEN_START, OPEN_END, CLOSE_START, CLOSE_END, OPEN_CURVE, CLOSE_CURVE, OPEN_STRENGTH, CLOSE_STRENGTH -> true;
            default -> false;
        };
    }

    public static boolean timingEditable(String key, Map<String, ?> values) {
        return enabled(values) && switch (key) {
            case OPEN_STRENGTH -> Preset.from(values.get(OPEN_CURVE)) != Preset.LINEAR;
            case CLOSE_STRENGTH -> Preset.from(values.get(CLOSE_CURVE)) != Preset.LINEAR;
            default -> true;
        };
    }

    public static NavigationTransitionMotion from(Map<String, ?> values) {
        int openStart = percent(values.get(OPEN_START), DEFAULT.openStart);
        int openEnd = percent(values.get(OPEN_END), DEFAULT.openEnd);
        int closeStart = percent(values.get(CLOSE_START), DEFAULT.closeStart);
        int closeEnd = percent(values.get(CLOSE_END), DEFAULT.closeEnd);
        return new NavigationTransitionMotion(openStart < openEnd ? openStart : DEFAULT.openStart,
                openStart < openEnd ? openEnd : DEFAULT.openEnd,
                closeEnd < closeStart ? closeStart : DEFAULT.closeStart,
                closeEnd < closeStart ? closeEnd : DEFAULT.closeEnd,
                new Fade(Preset.from(values.get(OPEN_CURVE)), percent(values.get(OPEN_STRENGTH), DEFAULT_FADE.strength())),
                new Fade(Preset.from(values.get(CLOSE_CURVE)), percent(values.get(CLOSE_STRENGTH), DEFAULT_FADE.strength())));
    }

    public static boolean validEdit(String key, int value, Map<String, ?> current) {
        var limits = from(current);
        return switch (key) {
            case OPEN_START -> value < limits.openEnd;
            case OPEN_END -> value > limits.openStart;
            case CLOSE_START -> value > limits.closeEnd;
            case CLOSE_END -> value < limits.closeStart;
            default -> true;
        };
    }

    private static int percent(Object value, int fallback) {
        return value instanceof Integer percent && percent >= 0 && percent <= 100 ? percent : fallback;
    }

    static float visibleWidth(float localCrop, float parentScale) {
        return PlatformMath.clamp(localCrop * parentScale, 0f, 1f);
    }

    static float localHandleScale(float localCrop, float parentScale) {
        return parentScale > 0f ? visibleWidth(localCrop, parentScale) / parentScale : 0f;
    }

    static boolean isCardWidth(float width) {
        return width > 0f && width < 1f;
    }

    Curve curve(Kind kind, float overviewWidth) {
        return switch (kind) {
            case OPEN_HOME -> new Curve(openStart / 100f, openEnd / 100f, openFade, false);
            case CLOSE_HOME -> new Curve(closeEnd / 100f, closeStart / 100f, closeFade, true);
            case OPEN_RECENTS -> isCardWidth(overviewWidth)
                    ? new Curve(over(overviewWidth, .10f), over(overviewWidth, .65f), openFade, false)
                    : curve(Kind.OPEN_HOME, 0f);
            case ENTER_RECENTS -> isCardWidth(overviewWidth)
                    ? new Curve(overviewWidth, over(overviewWidth, .45f), DEFAULT_FADE, false)
                    : new Curve(closeEnd / 100f, closeStart / 100f, DEFAULT_FADE, false);
            case QUICK_SWITCH -> new Curve(0f, 0f, DEFAULT_FADE, false);
        };
    }

    private static float over(float cardWidth, float progress) {
        return cardWidth + (1f - cardWidth) * progress;
    }

    record Curve(float low, float high, Fade fade, boolean closing) {
        float alpha(float width) {
            return alphaBetween(width, low, high);
        }

        private float alphaBetween(float width, float start, float end) {
            return start == end ? 1f : fade.alpha(PlatformMath.clamp((width - start) / (end - start), 0f, 1f), closing);
        }
    }

    record Frame(float width, float alpha) {
        float continueIntoOverview(Curve curve, float nextWidth) {
            // Some launchers settle the overview card by growing back from an undershoot.
            float settledWidth = curve.low();
            if (width < settledWidth && nextWidth >= width) {
                return nextWidth <= settledWidth
                        ? alpha * (1f - NavigationHandleVisibility.ease(nextWidth, width, settledWidth))
                        : 0f;
            }
            return continueWith(curve, nextWidth);
        }

        float continueWith(Curve curve, float nextWidth) {
            if (nextWidth == width) return alpha;
            float atSwitch = curve.alpha(width);
            float next = curve.alpha(nextWidth);
            if (nextWidth < width) {
                return atSwitch > 0f ? alpha * next / atSwitch
                        : alpha * curve.alphaBetween(nextWidth, 0f, width);
            }
            return atSwitch < 1f ? alpha + (1f - alpha) * (next - atSwitch) / (1f - atSwitch)
                    : alpha + (1f - alpha) * curve.alphaBetween(nextWidth, width, 1f);
        }
    }
}
