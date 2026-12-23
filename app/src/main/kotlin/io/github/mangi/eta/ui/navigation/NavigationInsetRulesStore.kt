package io.github.mangi.eta.ui.navigation

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.hook.navigation.NavigationInsetRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 读写 Eta RemotePreferences 中的导航栏留白规则。 */
internal object NavigationInsetRulesStore {
    fun preferences(): SharedPreferences? = Prefs.remotePreferencesForUi(EtaApp.serviceInstance)

    fun readRules(preferences: SharedPreferences? = preferences()): NavigationInsetRules {
        val encoded = runCatching {
            preferences?.getString(Prefs.Keys.NAV_BOTTOM_INSET_RULES, null)
        }.getOrNull()
        return NavigationInsetRules.from(encoded)
    }

    fun edit(
        pkg: String,
        update: (NavigationInsetRules.Profile) -> NavigationInsetRules.Profile?,
    ): Boolean {
        if (!NavigationInsetRules.validPackage(pkg)) return false
        val preferences = preferences() ?: return false
        val rules = readRules(preferences)
        val current = rules.apps()[pkg] ?: NavigationInsetRules.Profile(
            NavigationInsetRules.INHERIT,
            emptyList(),
        )
        val next = rules.replace(pkg, update(current))
        val encoded = runCatching { next.encode() }.getOrNull() ?: return false
        if (NavigationInsetRules.parse(encoded) == null) return false
        return runCatching {
            preferences.edit().putString(Prefs.Keys.NAV_BOTTOM_INSET_RULES, encoded).commit()
        }.getOrDefault(false)
    }

    fun writeRules(rules: NavigationInsetRules): Boolean {
        val preferences = preferences() ?: return false
        val encoded = runCatching { rules.encode() }.getOrNull() ?: return false
        if (NavigationInsetRules.parse(encoded) == null) return false
        return runCatching {
            preferences.edit().putString(Prefs.Keys.NAV_BOTTOM_INSET_RULES, encoded).commit()
        }.getOrDefault(false)
    }

    suspend fun installedApps(context: Context): List<AppEntry> = withContext(Dispatchers.IO) {
        val manager = context.packageManager
        val self = context.packageName
        val apps = runCatching {
            manager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
        }.getOrNull().orEmpty()
        apps.asSequence()
            .filter { info ->
                info.packageName != self &&
                    info.packageName != "com.android.systemui" &&
                    NavigationInsetRules.validPackage(info.packageName)
            }
            .map { info ->
                AppEntry(
                    pkg = info.packageName,
                    label = runCatching { info.loadLabel(manager).toString() }
                        .getOrDefault(info.packageName)
                        .ifBlank { info.packageName },
                    enabled = info.enabled,
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    suspend fun declaredActivities(context: Context, pkg: String): List<ActivityEntry> =
        withContext(Dispatchers.IO) {
            val manager = context.packageManager
            runCatching {
                manager.getPackageInfo(
                    pkg,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()),
                ).activities.orEmpty().mapNotNull { info ->
                    val name = info.targetActivity ?: info.name
                    if (!NavigationInsetRules.validActivity(name)) return@mapNotNull null
                    val label = if (info.labelRes != 0 || info.nonLocalizedLabel != null) {
                        runCatching { info.loadLabel(manager).toString() }.getOrNull()
                    } else {
                        null
                    }
                    ActivityEntry(name, label?.takeIf { it.isNotBlank() })
                }.distinctBy(ActivityEntry::name).sortedBy(ActivityEntry::name)
            }.getOrDefault(emptyList())
        }

    fun launchTarget(context: Context, pkg: String): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching {
            launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            true
        }.getOrDefault(false)
    }

    data class AppEntry(val pkg: String, val label: String, val enabled: Boolean)

    data class ActivityEntry(val name: String, val label: String?)
}
