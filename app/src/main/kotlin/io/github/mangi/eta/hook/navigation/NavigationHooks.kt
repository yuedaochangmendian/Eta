package io.github.mangi.eta.hook.navigation

import io.github.mangi.eta.hook.support.HookRegistrar

/**
 * 导航小横条控制功能入口（SystemUI 进程）。
 *
 * 源功能来自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）。
 */
internal object NavigationHooks {
    fun install(hooks: HookRegistrar, classLoader: ClassLoader) {
        NavigationHandleHooks(hooks, classLoader).install()
        NavigationVisibilityHooks(hooks, classLoader).install()
        NavigationBackgroundHooks(hooks, classLoader).install()
        NavigationBottomInsetHooks(hooks, classLoader).install()
        NavigationOcrHoldHooks(hooks, classLoader).install()
    }
}
