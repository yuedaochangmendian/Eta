package io.github.mangi.eta.hook.navigation;

import android.content.res.Configuration;
import android.graphics.Rect;
import android.view.Surface;

/** The app's logical bottom, expressed in the task leash's local coordinates. */
enum NavigationTransitionEdge {
    BOTTOM(0), LEFT(90), RIGHT(-90);

    final int degrees;

    NavigationTransitionEdge(int degrees) { this.degrees = degrees; }

    static boolean knownRotation(int rotation) {
        return rotation >= Surface.ROTATION_0 && rotation <= Surface.ROTATION_270;
    }

    static boolean quarterTurn(int from, int to) {
        return knownRotation(from) && knownRotation(to) && ((from ^ to) & 1) != 0;
    }

    static int orientation(int width, int height) {
        if (width <= 0 || height <= 0 || width == height) return Configuration.ORIENTATION_UNDEFINED;
        return width > height ? Configuration.ORIENTATION_LANDSCAPE : Configuration.ORIENTATION_PORTRAIT;
    }

    static boolean differentOrientations(int from, int to) {
        return from == Configuration.ORIENTATION_PORTRAIT && to == Configuration.ORIENTATION_LANDSCAPE
                || from == Configuration.ORIENTATION_LANDSCAPE && to == Configuration.ORIENTATION_PORTRAIT;
    }

    static NavigationTransitionEdge forTask(Rect frame, boolean landscapeContent,
                                           int coordinateRotation, int contentRotation) {
        // A landscape-sized leash already has a horizontal bottom. Any visible flip
        // comes from the animation matrix inherited from the parent surface.
        if (frame.width() >= frame.height() || !landscapeContent || !quarterTurn(coordinateRotation, contentRotation))
            return BOTTOM;
        return Math.floorMod(contentRotation - coordinateRotation, 4) == 1 ? LEFT : RIGHT;
    }

    static NavigationTransitionEdge previewEdge(int viewWidth, int viewHeight, int displayWidth, int displayHeight,
                                               int displayRotation) {
        // ColorOS can rotate a portrait Launcher thumbnail as one surface in a
        // landscape gesture. Its local bottom then maps to a display side.
        if (orientation(viewWidth, viewHeight) != Configuration.ORIENTATION_PORTRAIT
                || orientation(displayWidth, displayHeight) != Configuration.ORIENTATION_LANDSCAPE) return BOTTOM;
        return switch (displayRotation) {
            case Surface.ROTATION_90 -> LEFT;
            case Surface.ROTATION_270 -> RIGHT;
            default -> BOTTOM;
        };
    }

    boolean vertical() { return this != BOTTOM; }

    Rect centeredHandle(Rect task, int length, int depth, int windowInset) {
        int along = vertical() ? task.height() : task.width();
        int across = vertical() ? task.width() : task.height();
        if (length <= 0 || length > along || depth <= 0 || depth > 256 || depth > across) return null;
        // The display pose can still be the launcher's. Only the local window's edge
        // inset carries over to the task, whose center comes from its own dimensions.
        int preservedInset = windowInset >= 0 && windowInset < depth ? windowInset : 0;
        return place(task, length, depth, -preservedInset);
    }

    Rect place(Rect task, int length, int depth, int outerOffset) {
        if (this == BOTTOM) {
            int left = task.left + (task.width() - length) / 2;
            int bottom = task.bottom + outerOffset;
            return new Rect(left, bottom - depth, left + length, bottom);
        }
        int top = task.top + (task.height() - length) / 2;
        int left = this == LEFT ? task.left - outerOffset : task.right + outerOffset - depth;
        return new Rect(left, top, left + depth, top + length);
    }
}
