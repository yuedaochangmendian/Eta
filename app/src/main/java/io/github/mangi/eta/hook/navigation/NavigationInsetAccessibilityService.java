package io.github.mangi.eta.hook.navigation;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Matches visible view IDs or accessibility structure. Never reads node text or descriptions. */
public final class NavigationInsetAccessibilityService extends AccessibilityService {
    public record Selection(String pkg, String id) {}
    private record VisibleControl(String id, String label, Rect bounds) {}
    private record Node(AccessibilityNodeInfo info, String parent, int index) {}
    private interface Visitor { boolean visit(AccessibilityNodeInfo info, String path, boolean root); }
    private static final int NODE_LIMIT = 1800;
    private static final int CAPTURE_IDLE_MS = 120_000;
    private static WeakReference<NavigationInsetAccessibilityService> active = new WeakReference<>(null);
    private static Selection selection;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Binder lifetime = new Binder();
    private final Runnable refresh = this::refresh;
    private final Runnable configurationChanged = this::reloadRules;
    private final Runnable expire = this::stopCapture;
    private WindowManager windows;
    private View overlay;
    private String capturePackage;
    private boolean choosing;
    private NavigationInsetRules rules = NavigationInsetRules.from(null);
    private boolean hasMarkers;

    public static boolean enabled(Context context) {
        var manager = context.getSystemService(AccessibilityManager.class);
        if (manager == null) return false;
        var component = new ComponentName(context, NavigationInsetAccessibilityService.class);
        for (var service : manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            var info = service.getResolveInfo().serviceInfo;
            if (component.equals(new ComponentName(info.packageName, info.name))) return true;
        }
        return false;
    }

    public static boolean beginCapture(String pkg) {
        var service = active.get();
        if (service == null || !NavigationInsetRules.validPackage(pkg)) return false;
        service.stopCapture();
        selection = null;
        service.capturePackage = pkg;
        service.main.postDelayed(service.expire, CAPTURE_IDLE_MS);
        service.scheduleRefresh();
        return true;
    }

    public static Selection takeSelection() {
        Selection result = selection;
        selection = null;
        return result;
    }

    @Override protected void onServiceConnected() {
        active = new WeakReference<>(this);
        windows = getSystemService(WindowManager.class);
        NavigationInsetPrefsBridge.observe(configurationChanged);
        reloadRules();
        scheduleRefresh();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        CharSequence reported = event.getPackageName();
        String pkg = reported == null ? null : reported.toString();
        if (!hasMarkers && capturePackage == null) return;
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || pkg != null && (pkg.equals(capturePackage) || rules.apps().containsKey(pkg))) scheduleRefresh();
    }

    @Override public void onInterrupt() { stopCapture(); }

    @Override public boolean onUnbind(android.content.Intent intent) {
        disconnected();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        disconnected();
        super.onDestroy();
    }

    private void disconnected() {
        if (active.get() != this) return;
        active.clear();
        NavigationInsetPrefsBridge.removeObserver(configurationChanged);
        stopCapture();
        main.removeCallbacks(refresh);
        NavigationInsetMarkerProvider.publish(this, null, null, -1, null);
    }

    private void scheduleRefresh() {
        if (!main.hasCallbacks(refresh)) main.postDelayed(refresh, 100);
    }

    private void reloadRules() {
        if (Looper.myLooper() != main.getLooper()) {
            main.post(this::reloadRules);
            return;
        }
        var values = NavigationInsetPrefsBridge.snapshot();
        var next = Boolean.TRUE.equals(values.get(NavigationBottomInset.ENABLED))
                ? NavigationInsetRules.from(values.get(NavigationInsetRules.KEY))
                : NavigationInsetRules.from(null);
        if (rules.equals(next)) return;
        rules = next;
        hasMarkers = rules.apps().values().stream().anyMatch(profile -> !profile.rules().isEmpty());
        scheduleRefresh();
    }

    private AccessibilityNodeInfo focusedApplication() {
        for (var window : getWindows()) {
            if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && window.isFocused()
                    && window.getDisplayId() == Display.DEFAULT_DISPLAY) {
                return window.getRoot(0);
            }
        }
        return null;
    }

    private void refresh() {
        if (active.get() != this) return;
        if (!hasMarkers && capturePackage == null) {
            publish(null, -1, null);
            return;
        }
        AccessibilityNodeInfo root = focusedApplication();
        String pkg = root == null || root.getPackageName() == null ? null : root.getPackageName().toString();
        boolean capture = capturePackage != null && capturePackage.equals(pkg);
        if (capture && overlay == null) showCaptureButton();
        if (!capture && overlay != null) removeOverlay();
        var profile = pkg == null ? null : rules.apps().get(pkg);
        if (profile == null || profile.rules().isEmpty()) {
            publish(null, -1, null);
            return;
        }
        Set<String> visible = new LinkedHashSet<>();
        Set<String> expected = new LinkedHashSet<>();
        for (var rule : profile.rules()) expected.add(rule.id());
        String first = profile.rules().get(0).id();
        boolean includeStructure = expected.stream().anyMatch(NavigationInsetRules::isStructureMarker);
        var identity = includeStructure ? new NavigationInsetControlMarker() : null;
        var rootBounds = new Rect();
        root.getBoundsInScreen(rootBounds);
        var bounds = new Rect();
        visitVisible(root, includeStructure, (node, path, rootNode) -> {
            String id = node.getViewIdResourceName();
            boolean directMatch = expected.contains(id);
            if (!directMatch && (!includeStructure || rootNode)) return false;
            node.getBoundsInScreen(bounds);
            if (bounds.isEmpty() || !rootBounds.isEmpty() && !bounds.intersect(rootBounds)) return false;
            if (directMatch) {
                visible.add(id);
                if (id.equals(first)) return true;
            }
            if (identity == null || rootNode || bounds.equals(rootBounds) || !canMatchStructure(node)) return false;
            String structure = identity.marker(path, role(node));
            if (!expected.contains(structure)) return false;
            visible.add(structure);
            return structure.equals(first);
        });
        publish(pkg, root.getWindowId(), profile.match(visible));
    }

    private void publish(String pkg, int windowId, String id) {
        NavigationInsetMarkerProvider.publish(this, lifetime, pkg, windowId, id);
    }

    private static void visitVisible(AccessibilityNodeInfo root, boolean includeStructure, Visitor visitor) {
        if (root == null) return;
        var pending = new ArrayDeque<Node>();
        pending.add(new Node(root, null, -1));
        int count = 0;
        while (!pending.isEmpty() && count++ < NODE_LIMIT) {
            var entry = pending.removeFirst();
            var node = entry.info();
            String path = includeStructure ? NavigationInsetControlMarker.path(
                    entry.parent(), entry.index(), node.getClassName()) : null;
            if (includeStructure && path == null)
                path = NavigationInsetControlMarker.path(entry.parent(), entry.index(), "?");
            if (node.isVisibleToUser() && visitor.visit(node, path, entry.index() < 0)) return;
            int childCount = Math.min(node.getChildCount(), NODE_LIMIT - count - pending.size());
            for (int i = 0; i < childCount; i++) {
                var child = node.getChild(i);
                if (child != null) pending.addLast(new Node(child, path, i));
            }
        }
    }

    private static boolean canMatchStructure(AccessibilityNodeInfo node) {
        return !node.isEditable() && !node.isPassword() && !node.isAccessibilityDataSensitive();
    }

    private static int role(AccessibilityNodeInfo node) {
        return (node.isClickable() ? 1 : 0) | (node.isCheckable() ? 2 : 0) | (node.isScrollable() ? 4 : 0);
    }

    private void showCaptureButton() {
        var bar = new LinearLayout(this);
        bar.addView(button("选择控件", this::showPicker));
        bar.addView(button("取消", this::stopCapture));
        attach(bar, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END, dp(64));
    }

    private void showPicker() {
        var root = focusedApplication();
        if (root == null || capturePackage == null || root.getPackageName() == null
                || !capturePackage.contentEquals(root.getPackageName())) return;
        var controls = new ArrayList<VisibleControl>();
        var identity = new NavigationInsetControlMarker();
        var rootBounds = new Rect();
        root.getBoundsInScreen(rootBounds);
        visitVisible(root, true, (node, path, rootNode) -> {
            String id = node.getViewIdResourceName();
            var bounds = new Rect();
            node.getBoundsInScreen(bounds);
            if (bounds.isEmpty() || !rootBounds.isEmpty() && !bounds.intersect(rootBounds)) return false;
            if (NavigationInsetRules.validResourceId(id)) {
                controls.add(new VisibleControl(id, NavigationInsetRules.markerLabel(id), bounds));
            } else if (!rootNode && !bounds.equals(rootBounds) && canMatchStructure(node)) {
                String label = NavigationInsetControlMarker.classLabel(node.getClassName()) + " · 控件结构";
                controls.add(new VisibleControl(identity.marker(path, role(node)), label, bounds));
            }
            return false;
        });
        if (controls.isEmpty()) {
            Toast.makeText(this, "当前页面没有向无障碍服务提供可选控件。", Toast.LENGTH_SHORT).show();
            return;
        }
        removeOverlay();
        choosing = true;
        var container = new FrameLayout(this);
        container.addView(new PickerView(this, controls, picks -> showChoices(container, picks)),
                new FrameLayout.LayoutParams(-1, -1));
        var cancel = button("取消选取", this::stopCapture);
        container.addView(cancel, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));
        attach(container, -1, -1, Gravity.TOP, 0);
    }

    private void showChoices(FrameLayout container, List<VisibleControl> picks) {
        if (!choosing || picks.isEmpty() || container.getChildCount() > 2) return;
        var choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.VERTICAL);
        choices.setBackgroundColor(Color.rgb(27, 35, 49));
        var title = new TextView(this);
        title.setText("将哪个控件用作留白条件？");
        title.setTextColor(Color.WHITE);
        title.setPadding(dp(14), dp(12), dp(14), dp(12));
        choices.addView(title);
        for (var control : picks) {
            choices.addView(button(control.label(), () -> {
                selection = new Selection(capturePackage, control.id());
                stopCapture();
                Toast.makeText(this, "已选取，返回留白规则设置数值。", Toast.LENGTH_SHORT).show();
            }));
        }
        var scroll = new ScrollView(this);
        choices.addView(button("重新选取", () -> container.removeView(scroll)));
        scroll.addView(choices);
        container.addView(scroll, new FrameLayout.LayoutParams(-1, dp(240), Gravity.BOTTOM));
    }

    private Button button(String label, Runnable action) {
        var button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void attach(View view, int width, int height, int gravity, int y) {
        var params = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = gravity;
        params.y = y;
        try {
            windows.addView(view, params);
            overlay = view;
        } catch (RuntimeException unavailable) { stopCapture(); }
    }

    private void removeOverlay() {
        View old = overlay;
        overlay = null;
        if (old != null) {
            try { windows.removeViewImmediate(old); }
            catch (IllegalArgumentException alreadyRemoved) { /* WindowManager detached it. */ }
        }
        choosing = false;
    }

    private void stopCapture() {
        capturePackage = null;
        main.removeCallbacks(expire);
        removeOverlay();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private static final class PickerView extends View {
        private final List<VisibleControl> controls;
        private final java.util.function.Consumer<List<VisibleControl>> choose;
        private final int[] origin = new int[2];
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        PickerView(Context context, List<VisibleControl> controls,
                   java.util.function.Consumer<List<VisibleControl>> choose) {
            super(context);
            this.controls = controls;
            this.choose = choose;
            paint.setColor(0xff00dcca);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f * getResources().getDisplayMetrics().density);
            setContentDescription("点选边框内的控件");
            setClickable(true);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            getLocationOnScreen(origin);
            canvas.save();
            canvas.translate(-origin[0], -origin[1]);
            for (var control : controls) canvas.drawRect(control.bounds(), paint);
            canvas.restore();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                int x = (int) event.getRawX(), y = (int) event.getRawY();
                var picks = new java.util.LinkedHashMap<String, VisibleControl>();
                controls.stream().filter(control -> control.bounds().contains(x, y))
                        .sorted(Comparator.comparingLong(control -> (long) control.bounds().width()
                                * control.bounds().height()))
                        .forEach(control -> picks.putIfAbsent(control.id(), control));
                choose.accept(picks.values().stream().limit(12).toList());
                performClick();
            }
            return true;
        }

        @Override public boolean performClick() { return super.performClick(); }
    }
}
