package io.github.mangi.eta.hook.navigation

import android.content.SharedPreferences
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.config.Prefs
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 把 Eta 的 RemotePreferences 暴露给无障碍留白服务。
 *
 * ColorOS++ 原实现通过自家 Application 的配置服务读取配置；Eta 由 XposedService
 * 提供同一份 remote preferences，这里补充监听以在服务存活期间刷新规则。
 */
internal object NavigationInsetPrefsBridge {
    private val observers = CopyOnWriteArrayList<Runnable>()
    private var watched: SharedPreferences? = null
    private var serviceListenerRegistered = false

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        notifyObservers()
    }

    private val serviceListener = object : EtaApp.ServiceStateListener {
        override fun onServiceStateChanged(service: io.github.libxposed.service.XposedService?) {
            ensureListener()
            notifyObservers()
        }
    }

    @JvmStatic
    fun snapshot(): Map<String, Any?> {
        val preferences = Prefs.remotePreferencesForUi(EtaApp.serviceInstance) ?: return emptyMap()
        return runCatching { preferences.all }.getOrNull() ?: emptyMap()
    }

    @JvmStatic
    fun observe(observer: Runnable) {
        observers.addIfAbsent(observer)
        if (!serviceListenerRegistered) {
            EtaApp.addServiceStateListener(serviceListener, notifyImmediately = true)
            serviceListenerRegistered = true
        }
        ensureListener()
    }

    @JvmStatic
    fun removeObserver(observer: Runnable) {
        observers.remove(observer)
    }

    private fun ensureListener() {
        val preferences = Prefs.remotePreferencesForUi(EtaApp.serviceInstance) ?: return
        if (preferences === watched) return
        watched?.let { previous ->
            runCatching { previous.unregisterOnSharedPreferenceChangeListener(preferenceListener) }
        }
        runCatching { preferences.registerOnSharedPreferenceChangeListener(preferenceListener) }
        watched = preferences
    }

    private fun notifyObservers() {
        observers.forEach { observer -> runCatching { observer.run() } }
    }
}
