package io.github.mangi.eta.hook.navigation;

/** Resting handle visibility across the desktop and Overview. */
final class NavigationHandleVisibility {
    private NavigationHandleVisibility() { }

    static boolean hideAtRest(boolean home, boolean returningHome, boolean overview, boolean iosOverview,
                              boolean carriedByApp, boolean alreadyHidden) {
        if (returningHome) return true;
        // Launcher can take focus and set the Overview flags while the app is still under the finger.
        if (carriedByApp) return home && iosOverview && alreadyHidden;
        if (overview) return iosOverview;
        return home;
    }

    static float panelAlpha(float notification, float controls, boolean notificationOpen, boolean controlsOpen) {
        float shade = Float.isFinite(notification) ? notification : notificationOpen ? 1f : 0f;
        float qs = Float.isFinite(controls) ? controls : controlsOpen ? 1f : 0f;
        return ease(Math.max(shade, qs), .06f, .72f);
    }

    static long panelFadeDuration(float current, float target) {
        // A large jump can come from a panel with only an open/closed callback.
        return Math.round(48 + 80 * Math.abs(target - current));
    }

    static float restingAlpha(boolean locked, boolean lockscreenSuppressed,
                              boolean unlocking, boolean imeVisible,
                              boolean hiddenDesktop, float panel) {
        // Insets decide whether a visible lockscreen shows a handle. Keep it transparent
        // during sleep and during a direct unlock that bypasses the lockscreen.
        if (locked) return lockscreenSuppressed ? 0f : 1f;
        if (unlocking) return 0f;
        return imeVisible || !hiddenDesktop ? 1f : panel;
    }

    static float ease(float fraction, float start, float end) {
        float t = Math.max(0f, Math.min(1f, (fraction - start) / (end - start)));
        return t * t * (3f - 2f * t);
    }
}
