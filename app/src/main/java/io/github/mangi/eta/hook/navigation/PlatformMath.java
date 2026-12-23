package io.github.mangi.eta.hook.navigation;

/** API 35 Math.clamp 的兼容实现，保证 Android 14（API 34）可运行。 */
final class PlatformMath {
    private PlatformMath() {}

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
