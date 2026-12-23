package io.github.mangi.eta.ui.navigation

import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.hook.navigation.NavigationBottomInset
import io.github.mangi.eta.hook.navigation.NavigationInsetAccessibilityService
import io.github.mangi.eta.hook.navigation.NavigationInsetMarkerProvider
import io.github.mangi.eta.hook.navigation.NavigationInsetRules
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.preference.SwitchPreference

/** 按应用与页面设置导航栏底部留白。 */
class NavigationInsetRulesActivity : NavigationInsetActivity() {
    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        val activity = NavigationInsetMarkerProvider.takeActivitySelection()
        val control = NavigationInsetAccessibilityService.takeSelection()
        when {
            activity != null -> openApp(activity.pkg(), PICKED_ACTIVITY, activity.activity())
            control != null -> openApp(control.pkg(), PICKED_CONTROL, control.id())
        }
    }

    internal fun openApp(pkg: String, selectionKey: String? = null, selection: String? = null) {
        if (!NavigationInsetRules.validPackage(pkg)) return
        val intent = Intent(this, NavigationInsetAppActivity::class.java).putExtra(PACKAGE, pkg)
        if (selectionKey != null && selection != null) intent.putExtra(selectionKey, selection)
        startActivity(intent)
    }

    @Composable
    override fun content() {
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        var rules by remember { mutableStateOf(NavigationInsetRulesStore.readRules()) }
        var writable by remember { mutableStateOf(NavigationInsetRulesStore.preferences() != null) }
        var onlyConfigured by remember { mutableStateOf(false) }
        val searchState = rememberTextFieldState()
        val query = searchState.text.toString()
        val scope = rememberCoroutineScope()
        var presetPreview by remember { mutableStateOf<NavigationInsetPreset.Merge?>(null) }
        var presetIncoming by remember { mutableStateOf<NavigationInsetRules?>(null) }
        var presetWorking by remember { mutableStateOf(false) }
        var presetMessage by remember { mutableStateOf<String?>(null) }
        val presetReadFailedText = stringResource(R.string.navigation_inset_preset_read_failed)
        val presetNoChangeText = stringResource(R.string.navigation_inset_preset_no_change)
        val presetImportedText = stringResource(R.string.navigation_inset_preset_imported)
        fun loadPreset() {
            if (!writable || presetWorking) return
            presetWorking = true
            presetMessage = null
            scope.launch {
                val incoming = withContext(Dispatchers.IO) {
                    runCatching { NavigationInsetPreset.read(context.assets) }.getOrNull()
                }
                if (incoming == null) {
                    presetMessage = presetReadFailedText
                    presetWorking = false
                    return@launch
                }
                val current = NavigationInsetRulesStore.readRules()
                presetIncoming = incoming
                presetPreview = NavigationInsetPreset.merge(current, incoming, false)
                presetWorking = false
            }
        }
        fun applyPreset(overwrite: Boolean) {
            val incoming = presetIncoming ?: return
            if (presetWorking) return
            presetWorking = true
            scope.launch {
                val written = withContext(Dispatchers.IO) {
                    val current = NavigationInsetRulesStore.readRules()
                    val merged = NavigationInsetPreset.merge(current, incoming, overwrite)
                    if (merged.rules == current) {
                        false
                    } else {
                        NavigationInsetRulesStore.writeRules(merged.rules)
                    }
                }
                presetWorking = false
                if (written) {
                    rules = NavigationInsetRulesStore.readRules()
                    presetPreview = null
                    presetIncoming = null
                    presetMessage = null
                    android.widget.Toast.makeText(
                        context,
                        presetImportedText,
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    presetMessage = presetNoChangeText
                    presetPreview = NavigationInsetPreset.merge(
                        NavigationInsetRulesStore.readRules(),
                        incoming,
                        overwrite,
                    )
                }
            }
        }
        val installed by produceState<List<NavigationInsetRulesStore.AppEntry>?>(null) {
            value = NavigationInsetRulesStore.installedApps(context)
        }
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    rules = NavigationInsetRulesStore.readRules()
                    writable = NavigationInsetRulesStore.preferences() != null
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        DisposableEffect(Unit) {
            val listener = object : EtaApp.ServiceStateListener {
                override fun onServiceStateChanged(service: io.github.libxposed.service.XposedService?) {
                    rules = NavigationInsetRulesStore.readRules()
                    writable = NavigationInsetRulesStore.preferences() != null
                }
            }
            EtaApp.addServiceStateListener(listener, notifyImmediately = true)
            onDispose { EtaApp.removeServiceStateListener(listener) }
        }
        val entries = remember(installed, rules, query, onlyConfigured) {
            val configured = rules.apps().keys
            val apps = installed.orEmpty().filter { entry ->
                entry.pkg in configured || (entry.enabled && entry.pkg != "com.android.systemui")
            }
            val known = apps.mapTo(hashSetOf()) { it.pkg }
            val restored = (configured - known).sorted().map {
                NavigationInsetRulesStore.AppEntry(it, it, true)
            }
            (apps + restored)
                .filter {
                    (!onlyConfigured || it.pkg in configured) &&
                        (query.isBlank() || it.label.contains(query.trim(), ignoreCase = true) ||
                            it.pkg.contains(query.trim(), ignoreCase = true))
                }
                .sortedWith(compareBy({ it.pkg !in configured }, { it.label.lowercase() }))
        }
        ScaffoldPage(
            title = stringResource(R.string.navigation_inset_rules_title),
            onBack = { finish() },
            overlay = {
                val preview = presetPreview
                if (preview != null) {
                    val conflicts = preview.conflicts
                    GlassDialog(
                        show = true,
                        backdrop = currentGlassOverlayBackdrop(),
                        title = if (conflicts.isEmpty()) {
                            stringResource(R.string.navigation_inset_preset_title)
                        } else {
                            stringResource(R.string.navigation_inset_preset_conflict_title)
                        },
                        summary = if (conflicts.isEmpty()) {
                            stringResource(
                                R.string.navigation_inset_preset_merge_summary,
                                preview.rules.apps().size,
                            )
                        } else {
                            stringResource(R.string.navigation_inset_preset_conflict_summary, conflicts.size)
                        },
                        onDismissRequest = {
                            if (!presetWorking) {
                                presetPreview = null
                                presetIncoming = null
                            }
                        },
                    ) {
                        if (conflicts.isNotEmpty()) {
                            Column(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                                conflicts.take(12).forEach { conflict ->
                                    Text(
                                        text = "${conflict.pkg} · ${conflict.rule}\n当前 ${conflict.local} / 导入 ${conflict.incoming}",
                                        modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                text = stringResource(R.string.action_cancel),
                                onClick = {
                                    presetPreview = null
                                    presetIncoming = null
                                },
                                enabled = !presetWorking,
                                modifier = Modifier.weight(1f),
                            )
                            if (conflicts.isNotEmpty()) {
                                TextButton(
                                    text = stringResource(R.string.navigation_inset_preset_skip),
                                    onClick = { applyPreset(false) },
                                    enabled = !presetWorking,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            TextButton(
                                text = stringResource(
                                    if (conflicts.isEmpty()) R.string.navigation_inset_preset_import
                                    else R.string.navigation_inset_preset_overwrite,
                                ),
                                onClick = { applyPreset(true) },
                                enabled = !presetWorking,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            },
        ) {
            item(key = "navigation_inset_rules_status") {
                val enabled = Prefs.isEnabledValue(
                    NavigationInsetRulesStore.preferences()?.all.orEmpty(),
                    Prefs.Keys.NAV_BOTTOM_INSET_ENABLED,
                )
                if (!enabled) {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(top = 8.dp, bottom = 12.dp),
                    ) {
                        BasicComponent(
                            title = stringResource(R.string.navigation_inset_rules_not_enabled_title),
                            summary = stringResource(R.string.navigation_inset_rules_not_enabled_summary),
                        )
                    }
                }
            }
            item(key = "navigation_inset_rules_preset") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    BasicComponent(
                        title = stringResource(R.string.navigation_inset_preset_import),
                        summary = stringResource(R.string.navigation_inset_preset_import_summary),
                        enabled = writable && !presetWorking,
                        onClick = ::loadPreset,
                    )
                    presetMessage?.let { message ->
                        BasicComponent(title = message)
                    }
                }
            }
            item(key = "navigation_inset_rules_search") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    GlassTextField(
                        state = searchState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        label = stringResource(R.string.navigation_inset_rules_search_label),
                    )
                    SwitchPreference(
                        title = stringResource(R.string.navigation_inset_rules_only_configured),
                        checked = onlyConfigured,
                        onCheckedChange = { onlyConfigured = it },
                    )
                }
            }
            if (installed == null) {
                item(key = "navigation_inset_rules_loading") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        BasicComponent(
                            title = stringResource(R.string.navigation_inset_rules_loading),
                        )
                    }
                }
            } else if (entries.isEmpty()) {
                item(key = "navigation_inset_rules_empty") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        BasicComponent(
                            title = stringResource(R.string.navigation_inset_rules_empty),
                        )
                    }
                }
            } else {
                items(entries, key = { it.pkg }) { entry ->
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        BasicComponent(
                            title = entry.label,
                            summary = entry.pkg + "\n" + insetAppRuleSummary(rules.apps()[entry.pkg]),
                            enabled = writable,
                            onClick = { openApp(entry.pkg) },
                        )
                    }
                }
            }
        }
    }

    companion object {
        const val PACKAGE = "package"
        const val PICKED_ACTIVITY = "picked_activity"
        const val PICKED_CONTROL = "picked_control"
    }
}

internal fun insetAppRuleSummary(profile: NavigationInsetRules.Profile?): String {
    if (profile == null) return "未配置"
    return buildList {
        add(
            when (profile.dp()) {
                NavigationInsetRules.INHERIT -> "跟随全局"
                NavigationInsetRules.SYSTEM -> "保持原厂"
                else -> "自定义留白 ${profile.dp()} dp"
            },
        )
        val count = profile.rules().size + profile.activityNames().size
        if (count > 0) add("$count 条规则")
        if (profile.defaultFooterFill()) add("强制取色补底")
    }.joinToString(" · ")
}

internal fun insetLabel(dp: Int, inheritFromApp: Boolean = false): String = when (dp) {
    NavigationInsetRules.INHERIT -> if (inheritFromApp) "跟随应用规则" else "跟随全局"
    NavigationInsetRules.SYSTEM -> "系统原厂"
    else -> "$dp dp"
}
