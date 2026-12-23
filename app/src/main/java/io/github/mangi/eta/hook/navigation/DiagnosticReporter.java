package io.github.mangi.eta.hook.navigation;

/** 兼容 ColorOS++ 导航模块的诊断调用，不执行额外 I/O。 */
final class DiagnosticReporter {
    private DiagnosticReporter() {}

    static void report(DiagnosticPoint point, DiagnosticPoint.State state) {}

    static void detail(DiagnosticPoint point, DiagnosticPoint.State state, String detail) {}

    static void failure(DiagnosticPoint point, Throwable error) {}
}
