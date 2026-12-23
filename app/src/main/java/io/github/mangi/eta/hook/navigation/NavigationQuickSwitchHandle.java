package io.github.mangi.eta.hook.navigation;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;

/** A non-interactive navigation panel independent of the moving app and native navbar surfaces. */
final class NavigationQuickSwitchHandle {
    static final String ACTION = "io.github.mangi.eta.hook.navigation.QUICK_SWITCH_BOTTOM";
    private static final int NAVIGATION_BAR_PANEL = 2024;
    private static final long MAX_GESTURE_MS = 12_000, MAX_SETTLE_MS = 750, MAX_ROTATION_SETTLE_MS = 1500,
            HANDOFF_MS = 110;
    private final NativeNavigationOverview overview;
    private final Handler ui;
    private long gesture = -1, lastGesture = -1;
    private long releasedAt;
    private View landingView;
    private int landingGeneration;
    private boolean landingFrameCommitted;
    private boolean released, recentsFinished, restored, rotating, ready, incomingReady;
    private int originRotation = -1;
    private float nativeGain;
    private ValueAnimator handoff;
    private volatile boolean holding;
    private BottomView panel;
    private WindowManager window;
    private final Runnable finish = this::finishWhenAligned;
    private final Runnable expire = this::clear;

    NavigationQuickSwitchHandle(NativeNavigationOverview overview, Handler ui) {
        this.overview = overview;
        this.ui = ui;
    }

    static boolean keepBottom(int initial, int current) {
        return NavigationTransitionEdge.knownRotation(initial) && initial == current;
    }

    boolean holding() { return holding; }

    float nativeGain(View source) {
        if (!holding || !ready) return 1f;
        if (rotating && !recentsFinished && panel == null && handoff == null && source != null && source.getDisplay() != null
                && keepBottom(originRotation, source.getDisplay().getRotation())) return 1f;
        return nativeGain;
    }

    void update(long id, boolean begin, int rotation) {
        if (id <= 0 || id > SystemClock.uptimeMillis()) return;
        if (!begin) {
            if (id == gesture && holding) {
                if (released) return;
                released = true;
                releasedAt = SystemClock.uptimeMillis();
                scheduleFinish();
            }
            return;
        }
        if (id <= lastGesture || !overview.canKeepLaunch()) return;
        View source = overview.renderedHandle();
        if (source == null || source.getDisplay() == null || source.getWidth() <= 0 || source.getHeight() <= 0
                || !keepBottom(rotation, source.getDisplay().getRotation())) return;
        if (holding && panel != null && keepBottom(panel.rotation, rotation) && !rotating) {
            startGesture(id, rotation);
            if (!ready) panel.invalidate();
            return;
        }
        clear();
        var params = new WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, source.getHeight(),
                NAVIGATION_BAR_PANEL, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM;
        params.setFitInsetsTypes(0);
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        params.setTitle("Eta" + " quick switch handle");
        try {
            Context panelContext = panelContext(source);
            window = panelContext.getSystemService(WindowManager.class);
            if (window == null) return;
            panel = new BottomView(panelContext, rotation);
            window.addView(panel, params);
            startGesture(id, rotation);
        } catch (RuntimeException unavailable) {
            Log.w("COSNavigation", "Could not open the quick switch navigation panel", unavailable);
            clear();
        }
    }

    @SuppressLint("WrongConstant") // SystemUI uses the framework-only TYPE_NAVIGATION_BAR_PANEL.
    private static Context panelContext(View source) {
        return source.getContext().createWindowContext(source.getDisplay(), NAVIGATION_BAR_PANEL, null);
    }

    private void startGesture(long id, int rotation) {
        cancelHandoff();
        holding = true;
        lastGesture = gesture = id;
        originRotation = rotation;
        nativeGain = 0f;
        if (panel != null) {
            panel.animate().cancel();
            if (!ready) panel.setAlpha(0f);
            panel.animate().alpha(1f).setDuration(HANDOFF_MS).start();
        }
        released = recentsFinished = restored = incomingReady = false;
        resetLandingFrame();
        ui.removeCallbacks(finish);
        ui.removeCallbacks(expire);
        ui.postDelayed(expire, MAX_GESTURE_MS);
    }

    void rotating() {
        if (!holding || rotating) return;
        rotating = true;
        fadePanel();
        overview.refreshQuickSwitchPaint();
        scheduleFinish();
    }

    void rotateFrom(int rotation) {
        if (holding) {
            rotating();
            return;
        }
        if (!NavigationTransitionEdge.knownRotation(rotation)) return;
        holding = ready = rotating = released = true;
        recentsFinished = restored = false;
        resetLandingFrame();
        originRotation = rotation;
        gesture = -1;
        nativeGain = 0f;
        releasedAt = SystemClock.uptimeMillis();
        overview.refreshQuickSwitchPaint();
        scheduleFinish();
    }

    void incomingDrawn(long id) {
        if (!holding || id != gesture) return;
        incomingReady = true;
        fadePanel();
        scheduleFinish();
    }

    private void fadePanel() {
        if (panel != null) panel.animate().alpha(0f).setDuration(HANDOFF_MS).start();
    }

    void settled() {
        if (!holding) return;
        recentsFinished = true;
        if (rotating) overview.refreshQuickSwitchPaint();
        scheduleFinish();
    }

    void nativeRestored() {
        if (!holding) return;
        restored = true;
        scheduleFinish();
    }

    private void scheduleFinish() {
        if (!released) return;
        ui.removeCallbacks(finish);
        ui.post(finish);
    }

    private void finishWhenAligned() {
        if (!holding || !released || handoff != null) return;
        long now = SystemClock.uptimeMillis();
        boolean timedOut = now - releasedAt >= (rotating ? MAX_ROTATION_SETTLE_MS : MAX_SETTLE_MS);
        View view = overview.renderedHandle();
        var display = view == null ? null : view.getDisplay();
        boolean landed = recentsFinished || incomingReady && overview.isRestingHandleVisible();
        boolean restoredOnTarget = landed && (restored || overview.isNativeNavigationRestored())
                && display != null && (!rotating || !keepBottom(originRotation, display.getRotation()))
                && aligned(view);
        if (!restoredOnTarget && landingView != null) resetLandingFrame();
        boolean settledOnTarget = restoredOnTarget && (!rotating || hasCommittedLandingFrame(view));
        if (settledOnTarget) {
            fadeToNative();
            return;
        }
        if (timedOut) {
            // A missing callback releases the temporary layer. It cannot
            // confirm a landing or begin a handoff with an unaligned View.
            clear();
            return;
        }
        if (rotating) overview.refreshQuickSwitchPaint();
        ui.postDelayed(finish, 16);
    }

    private void resetLandingFrame() {
        landingGeneration++;
        landingView = null;
        landingFrameCommitted = false;
    }

    private boolean hasCommittedLandingFrame(View view) {
        if (landingView == view) return landingFrameCommitted;
        var observer = view.getViewTreeObserver();
        if (!view.isHardwareAccelerated() || !observer.isAlive()) return false;
        resetLandingFrame();
        landingView = view;
        int generation = landingGeneration;
        observer.registerFrameCommitCallback(() -> ui.post(() -> {
            if (generation != landingGeneration || overview.renderedHandle() != view) return;
            landingFrameCommitted = true;
            scheduleFinish();
        }));
        view.getRootView().invalidate();
        return false;
    }

    private static boolean aligned(View view) {
        if (!view.isAttachedToWindow() || view.getWindowVisibility() != View.VISIBLE
                || view.getWidth() <= 0 || view.getHeight() <= 0) return false;
        var size = new Point();
        view.getDisplay().getRealSize(size);
        int[] xy = new int[2];
        view.getLocationOnScreen(xy);
        return onLogicalBottom(size.x, size.y, xy[0], xy[1], view.getWidth(), view.getHeight(),
                view.getResources().getDisplayMetrics().density);
    }

    static boolean onLogicalBottom(int screenWidth, int screenHeight, int x, int y, int width, int height, float density) {
        return screenWidth > 0 && screenHeight > 0 && width > 0 && height > 0
                && Math.abs(x + width / 2f - screenWidth / 2f) <= 12f * density
                && y + height >= screenHeight - Math.max(3 * height, 64f * density)
                && y < screenHeight;
    }

    private void fadeToNative() {
        if (panel != null) panel.animate().cancel();
        float from = panel == null ? 0f : panel.getAlpha();
        if (!ValueAnimator.areAnimatorsEnabled()) {
            clear();
            return;
        }
        var animator = ValueAnimator.ofFloat(0f, 1f);
        handoff = animator;
        animator.setDuration(HANDOFF_MS);
        animator.setInterpolator(new PathInterpolator(.2f, 0f, 0f, 1f));
        animator.addUpdateListener(animation -> {
            nativeGain = (float) animation.getAnimatedValue();
            if (panel != null) panel.setAlpha(from * (1f - nativeGain));
            overview.refreshQuickSwitchPaint();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (handoff == animation) clear();
            }
        });
        animator.start();
    }

    private void cancelHandoff() {
        var old = handoff;
        handoff = null;
        if (old != null) old.cancel();
    }

    void cancel(long id) { if (id == gesture) clear(); }

    void clear() {
        ui.removeCallbacks(finish);
        ui.removeCallbacks(expire);
        cancelHandoff();
        resetLandingFrame();
        holding = ready = released = recentsFinished = restored = rotating = incomingReady = false;
        var old = panel;
        var manager = window;
        panel = null;
        window = null;
        if (old != null && manager != null) {
            old.animate().cancel();
            try { manager.removeViewImmediate(old); }
            catch (IllegalArgumentException ignored) { }
        }
        overview.refreshQuickSwitchPaint();
    }

    private final class BottomView extends View {
        final int rotation;
        private boolean waitingForFrame;

        BottomView(Context context, int rotation) {
            super(context);
            this.rotation = rotation;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onConfigurationChanged(Configuration configuration) {
            super.onConfigurationChanged(configuration);
            if (getDisplay() != null && !keepBottom(rotation, getDisplay().getRotation())) {
                rotating();
                animate().cancel();
                setAlpha(0f);
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            if (!holding || getDisplay() == null || !keepBottom(rotation, getDisplay().getRotation())) return;
            View source = overview.renderedHandle();
            if (source == null || source.getWidth() <= 0 || source.getHeight() <= 0) return;
            int save = canvas.save();
            try {
                canvas.translate((getWidth() - source.getWidth()) / 2f, getHeight() - source.getHeight());
                NativeNavigationAppearance.drawTransitionSnapshot(source, canvas, Float.NaN, true);
            } finally { canvas.restoreToCount(save); }
            if (ready || waitingForFrame) return;
            waitingForFrame = true;
            Runnable committed = () -> ui.post(() -> {
                if (panel != this || !holding) return;
                ready = true;
                overview.refreshQuickSwitchPaint();
            });
            if (isHardwareAccelerated()) getViewTreeObserver().registerFrameCommitCallback(committed);
            else postOnAnimation(committed);
        }
    }
}
