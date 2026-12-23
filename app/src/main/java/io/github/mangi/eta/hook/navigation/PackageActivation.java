package io.github.mangi.eta.hook.navigation;

import android.content.SharedPreferences;
import java.util.function.Supplier;

/** 兼容 ColorOS++ 的包激活检查；Eta 的模块作用域由 LSPosed 控制。 */
final class PackageActivation {
    private PackageActivation() {}

    static boolean allowed(Supplier<SharedPreferences> preferences) { return true; }
}
