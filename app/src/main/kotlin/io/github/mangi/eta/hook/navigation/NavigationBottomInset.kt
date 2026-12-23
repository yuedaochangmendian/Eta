package io.github.mangi.eta.hook.navigation

/**
 * 手势导航时自定义导航栏底部留白。
 *
 * 移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）的
 * `NavigationBottomInset`。
 */
internal object NavigationBottomInset {
    const val ENABLED = "bottom_inset_enabled"
    const val GLOBAL_MODE = "bottom_inset_global_mode"
    const val SIZE = "bottom_inset_dp"
    const val MAX_DP = 48
    const val CUSTOM = 0
    const val STOCK = 1
    const val SYSTEM = -1

    fun usesStockDefault(values: Map<String, *>): Boolean = values[GLOBAL_MODE] == STOCK

    fun globalDp(values: Map<String, *>): Int {
        if (usesStockDefault(values)) return SYSTEM
        val size = values[SIZE] as? Int ?: return 0
        return size.coerceIn(0, MAX_DP)
    }

    fun isGlobalPreference(key: String): Boolean =
        key == ENABLED || key == GLOBAL_MODE || key == SIZE
}
