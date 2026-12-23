package io.github.mangi.eta.hook.navigation;

import android.annotation.SuppressLint;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.PowerManager;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.function.Consumer;

/** A small, non-focusable SystemUI window used only during explicit Activity selection. */
final class NavigationInsetActivityPicker {
    private static final int PANEL_INSETS = WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars()
            | WindowInsets.Type.displayCutout();
    private View panel;
    private TextView label;
    private WindowManager window;
    private ComponentName candidate;
    private int left = -1, top = -1;

    static boolean interactive(Context context) {
        var power = context.getSystemService(PowerManager.class);
        var keyguard = context.getSystemService(KeyguardManager.class);
        return power != null && power.isInteractive() && keyguard != null && !keyguard.isKeyguardLocked();
    }

    void show(View source, ComponentName activity, Consumer<ComponentName> select, Runnable cancel) {
        if (!source.isAttachedToWindow() || source.getDisplay() == null || !interactive(source.getContext())) {
            hide();
            return;
        }
        if (panel == null) {
            try {
                int type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
                Context context = source.getContext().createWindowContext(source.getDisplay(), type, null);
                window = context.getSystemService(WindowManager.class);
                if (window == null) return;
                var root = new LinearLayout(context);
                root.setOrientation(LinearLayout.VERTICAL);
                int padding = dp(context, 12);
                root.setPadding(padding, padding, padding, dp(context, 4));
                var background = new GradientDrawable();
                background.setColor(Color.rgb(29, 39, 53));
                background.setCornerRadius(dp(context, 16));
                root.setBackground(background);
                var title = text(context, "当前 Activity · 可拖动", 12, 1);
                root.addView(title);
                label = text(context, "", 14, 2);
                label.setPadding(0, dp(context, 4), 0, 0);
                root.addView(label);
                var actions = new LinearLayout(context);
                actions.setGravity(Gravity.END);
                actions.addView(button(context, "取消", cancel));
                actions.addView(button(context, "选取", () -> {
                    if (candidate != null && interactive(context)) select.accept(candidate);
                }));
                root.addView(actions);
                var layout = new WindowManager.LayoutParams(
                        dp(context, Math.min(272, Math.max(168, context.getResources().getConfiguration().screenWidthDp - 32))),
                        WindowManager.LayoutParams.WRAP_CONTENT, type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                        PixelFormat.TRANSLUCENT);
                // Use coordinates measured from the same physical edge as raw touch events.
                layout.gravity = Gravity.TOP | Gravity.LEFT;
                layout.setFitInsetsTypes(PANEL_INSETS);
                var space = availableSpace();
                layout.x = left < 0 ? Math.max(0, space.width() - layout.width - padding) : left;
                layout.y = top < 0 ? padding : top;
                layout.setTitle("Eta" + " Activity picker");
                enableDragging(root, title, layout);
                window.addView(root, layout);
                panel = root;
            } catch (RuntimeException unavailable) {
                hide();
                return;
            }
        }
        candidate = activity;
        label.setText(activity.getClassName());
    }

    void resetPosition() {
        hide();
        left = top = -1;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void enableDragging(View root, View title, WindowManager.LayoutParams layout) {
        int slop = ViewConfiguration.get(root.getContext()).getScaledTouchSlop();
        title.setOnTouchListener(new View.OnTouchListener() {
            private float startX, startY;
            private int originX, originY, pointer = -1;
            private boolean dragging;

            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        pointer = event.getPointerId(0);
                        startX = event.getRawX(0);
                        startY = event.getRawY(0);
                        originX = layout.x;
                        originY = layout.y;
                        dragging = false;
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        int index = event.findPointerIndex(pointer);
                        if (index < 0) return true;
                        float dx = event.getRawX(index) - startX, dy = event.getRawY(index) - startY;
                        dragging |= Math.abs(dx) > slop || Math.abs(dy) > slop;
                        if (dragging) move(root, layout, originX + Math.round(dx), originY + Math.round(dy));
                    }
                    case MotionEvent.ACTION_POINTER_UP -> {
                        if (event.getPointerId(event.getActionIndex()) == pointer) pointer = -1;
                    }
                    case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pointer = -1;
                    default -> { }
                }
                return true;
            }
        });
        root.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (r - l != oldR - oldL || b - t != oldB - oldT) move(root, layout, layout.x, layout.y);
        });
    }

    private android.graphics.Rect availableSpace() {
        var metrics = window.getCurrentWindowMetrics();
        var bounds = new android.graphics.Rect(metrics.getBounds());
        var insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(PANEL_INSETS);
        bounds.inset(insets.left, insets.top, insets.right, insets.bottom);
        return bounds;
    }

    private void move(View root, WindowManager.LayoutParams layout, int x, int y) {
        if (panel != root || window == null) return;
        try {
            var space = availableSpace();
            left = PlatformMath.clamp(x, 0, Math.max(0, space.width() - root.getWidth()));
            top = PlatformMath.clamp(y, 0, Math.max(0, space.height() - root.getHeight()));
            if (left == layout.x && top == layout.y) return;
            layout.x = left;
            layout.y = top;
            window.updateViewLayout(root, layout);
        } catch (IllegalArgumentException detached) {
            // The system may dismiss the overlay while the gesture is ending.
        }
    }

    void hide() {
        View old = panel;
        panel = null;
        label = null;
        candidate = null;
        if (old != null) {
            try { window.removeViewImmediate(old); }
            catch (IllegalArgumentException alreadyRemoved) { /* The window was detached by the system. */ }
        }
        window = null;
    }

    private static TextView text(Context context, String text, int size, int lines) {
        var view = new TextView(context);
        view.setText(text);
        view.setTextColor(Color.WHITE);
        view.setTextSize(size);
        view.setMaxLines(lines);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    private static Button button(Context context, String title, Runnable action) {
        var button = new Button(context);
        button.setText(title);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
