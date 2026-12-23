package io.github.mangi.eta.hook.navigation

import java.lang.reflect.Field
import java.lang.reflect.Method

/** 只查找目标类自身声明的方法，避免误 Hook View 等基类的公共回调。 */
internal fun declaredMethod(owner: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? =
    try {
        owner.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
    } catch (_: NoSuchMethodException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: LinkageError) {
        null
    }

internal fun declaredField(owner: Class<*>, name: String, type: Class<*>? = null): Field? =
    try {
        owner.getDeclaredField(name).apply { isAccessible = true }
            .takeIf { type == null || it.type == type }
    } catch (_: NoSuchFieldException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: LinkageError) {
        null
    }
