package io.github.mangi.eta.hook.navigation;

import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Parcel;
import android.os.Parcelable;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowManager;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/** The app-facing inset is independent of the navigation window and handle geometry. */
public final class NavigationBottomInset {
    public static final String ENABLED = "bottom_inset_enabled";
    public static final String GLOBAL_MODE = "bottom_inset_global_mode";
    public static final String SIZE = "bottom_inset_dp";
    public static final String LANDSCAPE_SAMPLING = "landscape_handle_local_sampling";
    public static final int MAX_DP = 48;
    public static final int CUSTOM = 0, STOCK = 1;

    private NavigationBottomInset() { }

    public static boolean usesStockDefault(Map<String, ?> values) {
        return Integer.valueOf(STOCK).equals(values.get(GLOBAL_MODE));
    }

    static int globalDp(Map<String, ?> values) {
        if (usesStockDefault(values)) return NavigationInsetRules.SYSTEM;
        return values.get(SIZE) instanceof Integer size ? PlatformMath.clamp(size, 0, MAX_DP) : 0;
    }

    static boolean isGlobalPreference(String key) {
        return ENABLED.equals(key) || GLOBAL_MODE.equals(key) || SIZE.equals(key);
    }

    static Insets smallerInset(WindowManager.LayoutParams layout, Insets stock, int dp, float density) {
        if (dp < 0 || stock == null || stock.bottom <= 0 || (stock.left | stock.top | stock.right) != 0
                || (layout.gravity & Gravity.VERTICAL_GRAVITY_MASK) != Gravity.BOTTOM
                || layout.width != WindowManager.LayoutParams.MATCH_PARENT || layout.height <= 0) return null;
        int size = Math.round(PlatformMath.clamp(dp, 0, MAX_DP) * density);
        return size < stock.bottom ? Insets.of(0, 0, 0, size) : null;
    }

    static Rect windowInsetFrame(Rect stock, Rect display, int dp, int densityDpi) {
        if (dp < 0 || densityDpi <= 0 || !isBottomInset(stock, display)) return null;
        int height = Math.round(PlatformMath.clamp(dp, 0, MAX_DP) * (densityDpi / 160f));
        return height < stock.height() ? new Rect(stock.left, stock.bottom - height, stock.right, stock.bottom) : null;
    }

    static boolean isBottomInset(Rect frame, Rect display) {
        return !frame.isEmpty() && frame.left == display.left && frame.right == display.right
                && frame.bottom == display.bottom && frame.top > display.top;
    }

    static boolean handleBounds(Rect result, int x, int y, int width, float top, float bottom, Rect window) {
        result.set(x, y + (int) Math.floor(top), x + width, y + (int) Math.ceil(bottom));
        return !result.isEmpty() && result.intersect(window);
    }

    static final class Providers {
        final Field field = WindowManager.LayoutParams.class.getField("providedInsets");
        private final Class<?> provider = field.getType().getComponentType();
        private final Method type = provider.getMethod("getType");
        private final Method size = provider.getMethod("getInsetsSize");
        private final Method setSize = provider.getMethod("setInsetsSize", Insets.class);
        private final Parcelable.Creator<?> creator = (Parcelable.Creator<?>) provider.getField("CREATOR").get(null);

        Providers() throws ReflectiveOperationException {
            if (type.getReturnType() != int.class || size.getReturnType() != Insets.class
                    || setSize.getReturnType() != provider) throw new NoSuchMethodException("InsetsFrameProvider");
        }

        Object[] replacement(WindowManager.LayoutParams layout, int dp, float density) throws ReflectiveOperationException {
            Object[] nativeProviders = (Object[]) field.get(layout);
            if (nativeProviders == null) return null;
            for (int i = 0; i < nativeProviders.length; i++) {
                Object source = nativeProviders[i];
                if (source == null || (int) type.invoke(source) != WindowInsets.Type.navigationBars()) continue;
                Insets stock = (Insets) size.invoke(source);
                Insets smaller = smallerInset(layout, stock, dp, density);
                if (smaller == null) return null;
                Object copy = copy((Parcelable) source);
                setSize.invoke(copy, smaller);
                Object[] updated = nativeProviders.clone();
                updated[i] = copy;
                return updated;
            }
            return null;
        }

        private Object copy(Parcelable source) {
            Parcel parcel = Parcel.obtain();
            try {
                source.writeToParcel(parcel, 0);
                parcel.setDataPosition(0);
                return creator.createFromParcel(parcel);
            } finally { parcel.recycle(); }
        }
    }
}
