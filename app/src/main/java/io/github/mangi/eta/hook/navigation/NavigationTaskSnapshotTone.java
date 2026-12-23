package io.github.mangi.eta.hook.navigation;

import android.content.ComponentName;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;
import java.lang.reflect.Method;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Reads the footer of an existing, recent system task snapshot. */
final class NavigationTaskSnapshotTone {
    private static final long MAX_SNAPSHOT_AGE_MS = 5 * 60_000;
    private final Object manager, retrieveFlag;
    private final Method get, getId, getActivity, getUiMode, getRotation, real, hasIme, getBuffer, getColorSpace, close;

    NavigationTaskSnapshotTone(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> snapshot = Class.forName("android.window.TaskSnapshot", false, loader);
        Object service;
        Object flag;
        Method request;
        try {
            Class<?> type = Class.forName("android.window.TaskSnapshotManager", false, loader);
            service = method(type, "getInstance", type).invoke(null);
            request = method(type, "getTaskSnapshot", snapshot, int.class, int.class);
            flag = method(type, "convertRetrieveFlag", int.class, boolean.class).invoke(null, true);
        } catch (ClassNotFoundException | NoSuchMethodException olderFirmware) {
            Class<?> type = Class.forName("android.app.IActivityTaskManager", false, loader);
            Class<?> accessor = Class.forName("android.app.ActivityTaskManager", false, loader);
            service = method(accessor, "getService", type).invoke(null);
            request = method(type, "getTaskSnapshot", snapshot, int.class, boolean.class);
            flag = true;
        }
        manager = service;
        retrieveFlag = flag;
        get = request;
        getId = method(snapshot, "getId", long.class);
        getActivity = method(snapshot, "getTopActivityComponent", ComponentName.class);
        getUiMode = method(snapshot, "getUiMode", int.class);
        getRotation = method(snapshot, "getRotation", int.class);
        real = method(snapshot, "isRealSnapshot", boolean.class);
        hasIme = method(snapshot, "hasImeSurface", boolean.class);
        getBuffer = method(snapshot, "getHardwareBuffer", HardwareBuffer.class);
        getColorSpace = method(snapshot, "getColorSpace", ColorSpace.class);
        Method release;
        try { release = method(snapshot, "closeBuffer", void.class); }
        catch (NoSuchMethodException unavailable) { release = null; }
        close = release;
    }

    Boolean read(int taskId, ComponentName activity, int nightMode, int rotation) {
        if (activity == null || taskId < 0) return null;
        try {
            Object snapshot = get.invoke(manager, taskId, retrieveFlag);
            if (snapshot == null) return null;
            HardwareBuffer buffer = (HardwareBuffer) getBuffer.invoke(snapshot);
            if (buffer == null) return null;
            try {
                long age = System.currentTimeMillis() - (long) getId.invoke(snapshot);
                int mode = (int) getUiMode.invoke(snapshot) & Configuration.UI_MODE_NIGHT_MASK;
                if (age < 0 || age > MAX_SNAPSHOT_AGE_MS || !activity.equals(getActivity.invoke(snapshot))
                        || nightMode != mode || rotation != (int) getRotation.invoke(snapshot)
                        || !(boolean) real.invoke(snapshot) || (boolean) hasIme.invoke(snapshot)) return null;
                Bitmap bitmap = Bitmap.wrapHardwareBuffer(buffer, (ColorSpace) getColorSpace.invoke(snapshot));
                if (bitmap == null) return null;
                try { return NavigationAppearance.sampleTaskFooter(bitmap); }
                finally { bitmap.recycle(); }
            } finally {
                if (close != null) close.invoke(snapshot);
                else buffer.close();
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }
}
