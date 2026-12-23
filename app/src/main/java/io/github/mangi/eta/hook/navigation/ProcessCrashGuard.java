package io.github.mangi.eta.hook.navigation;

/** 兼容 ColorOS++ 的安全模式检查；Eta 由 HookRegistrar 的异常保护负责。 */
final class ProcessCrashGuard {
    private ProcessCrashGuard() {}

    static boolean allowHooks(Object module, Object param) { return true; }
}
