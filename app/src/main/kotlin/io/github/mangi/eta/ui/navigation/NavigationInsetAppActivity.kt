package io.github.mangi.eta.ui.navigation

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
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
import io.github.mangi.eta.hook.navigation.NavigationBottomInset
import io.github.mangi.eta.hook.navigation.NavigationInsetAccessibilityService
import io.github.mangi.eta.hook.navigation.NavigationInsetMarkerProvider
import io.github.mangi.eta.hook.navigation.NavigationInsetRules
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal sealed interface InsetRuleRequest {
    data class Activity(val name: String) : InsetRuleRequest
    data class Control(val id: String) : InsetRuleRequest
    data class Recorded(val names: List<String>) : InsetRuleRequest
}

class NavigationInsetAppActivity : NavigationInsetActivity() {
    private val pkg by lazy { intent.getStringExtra(NavigationInsetRulesActivity.PACKAGE).orEmpty() }
    internal var request by mutableStateOf<InsetRuleRequest?>(null)
    private var recording = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!NavigationInsetRules.validPackage(pkg)) {
            finish()
            return
        }
        recording = savedInstanceState?.getBoolean("recording") ?: false
        if (savedInstanceState == null) {
            request = intent.getStringExtra(NavigationInsetRulesActivity.PICKED_ACTIVITY)
                ?.let { InsetRuleRequest.Activity(it) }
                ?: intent.getStringExtra(NavigationInsetRulesActivity.PICKED_CONTROL)
                    ?.let { InsetRuleRequest.Control(it) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        val activity = NavigationInsetMarkerProvider.takeActivitySelection()?.takeIf { it.pkg() == pkg }
        val control = NavigationInsetAccessibilityService.takeSelection()?.takeIf { it.pkg() == pkg }
        when {
            activity != null -> request = InsetRuleRequest.Activity(activity.activity())
            control != null -> request = InsetRuleRequest.Control(control.id())
            recording -> request = InsetRuleRequest.Recorded(
                NavigationInsetMarkerProvider.finishActivityCapture(this, pkg),
            )
        }
        recording = false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("recording", recording)
        super.onSaveInstanceState(outState)
    }

    internal fun clearRequest() { request = null }

    internal fun edit(
        update: (NavigationInsetRules.Profile) -> NavigationInsetRules.Profile?,
    ): Boolean {
        val ok = NavigationInsetRulesStore.edit(pkg, update)
        if (!ok) toast(getString(R.string.navigation_inset_rules_save_failed))
        return ok
    }

    internal fun openAccessibility() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { toast(getString(R.string.navigation_inset_rules_open_accessibility_failed)) }
    }

    internal fun selectControl() {
        if (!NavigationInsetAccessibilityService.beginCapture(pkg)) {
            toast(getString(R.string.navigation_inset_rules_accessibility_not_ready))
            return
        }
        openTarget(getString(R.string.navigation_inset_rules_control_instruction))
    }

    internal fun recordActivities() {
        if (!NavigationInsetMarkerProvider.beginActivityCapture(this, pkg)) return
        recording = true
        openTarget(getString(R.string.navigation_inset_rules_activity_instruction))
    }

    private fun openTarget(instructions: String) {
        toast(instructions)
        if (!NavigationInsetRulesStore.launchTarget(this, pkg)) moveTaskToBack(true)
    }

    internal fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    @Composable
    override fun content() {
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val activity = this
        var rules by remember { mutableStateOf(NavigationInsetRulesStore.readRules()) }
        var writable by remember { mutableStateOf(NavigationInsetRulesStore.preferences() != null) }
        var accessibilityReady by remember { mutableStateOf(NavigationInsetAccessibilityService.enabled(context)) }
        var chooseActivity by remember { mutableStateOf(false) }
        var recordedActivities by remember { mutableStateOf<List<String>?>(null) }
        var activityEdit by remember { mutableStateOf<String?>(null) }
        var controlEdit by remember { mutableStateOf<String?>(null) }
        val profile = remember(rules, pkg) {
            rules.apps()[pkg] ?: NavigationInsetRules.Profile(NavigationInsetRules.INHERIT, emptyList())
        }
        val title by produceState(pkg, pkg) {
            value = withContext(Dispatchers.IO) {
                val manager = context.packageManager
                runCatching {
                    manager.getApplicationInfo(pkg, 0).loadLabel(manager).toString()
                }.getOrDefault(pkg).ifBlank { pkg }
            }
        }
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    rules = NavigationInsetRulesStore.readRules()
                    writable = NavigationInsetRulesStore.preferences() != null
                    accessibilityReady = NavigationInsetAccessibilityService.enabled(context)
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
        LaunchedEffect(activity.request) {
            when (val request = activity.request) {
                is InsetRuleRequest.Activity -> {
                    chooseActivity = false
                    activityEdit = request.name
                }
                is InsetRuleRequest.Control -> {
                    chooseActivity = false
                    controlEdit = request.id
                }
                is InsetRuleRequest.Recorded -> {
                    recordedActivities = request.names
                    chooseActivity = true
                }
                null -> return@LaunchedEffect
            }
            activity.clearRequest()
        }
        ScaffoldPage(
            title = title,
            onBack = { finish() },
            overlay = {
                ActivityPickerDialog(
                    show = chooseActivity,
                    pkg = pkg,
                    recorded = recordedActivities,
                    onDismiss = {
                        chooseActivity = false
                        recordedActivities = null
                    },
                    onPick = { name ->
                        activityEdit = name
                        chooseActivity = false
                        recordedActivities = null
                    },
                )
                activityEdit?.let { name ->
                    ActivityRuleDialog(
                        name = name,
                        initialValue = profile.activities()[name] ?: NavigationInsetRules.INHERIT,
                        initialFill = profile.footerOverrides()[name],
                        onDismiss = { activityEdit = null },
                        onSave = { value, fill ->
                            if (edit { it.withActivity(name, value, fill) }) activityEdit = null
                            rules = NavigationInsetRulesStore.readRules()
                        },
                        onDelete = {
                            if (edit { it.withActivity(name, null) }) activityEdit = null
                            rules = NavigationInsetRulesStore.readRules()
                        },
                    )
                }
                controlEdit?.let { id ->
                    val existing = profile.rules().firstOrNull { it.id() == id }
                    ControlRuleDialog(
                        id = id,
                        initialValue = existing?.dp() ?: 0,
                        onDismiss = { controlEdit = null },
                        onSave = { value ->
                            if (edit { latest ->
                                    val list = latest.rules().toMutableList()
                                    val index = list.indexOfFirst { it.id() == id }
                                    val rule = NavigationInsetRules.Rule(id, value)
                                    if (index < 0) list.add(rule) else list[index] = rule
                                    latest.withRules(list)
                                }
                            ) controlEdit = null
                            rules = NavigationInsetRulesStore.readRules()
                        },
                        onDelete = {
                            if (edit { latest ->
                                    latest.withRules(latest.rules().filter { it.id() != id })
                                }
                            ) controlEdit = null
                            rules = NavigationInsetRulesStore.readRules()
                        },
                    )
                }
            },
        ) {
            item(key = "app_default") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(top = 8.dp, bottom = 12.dp),
                ) {
                    val mode = when (profile.dp()) {
                        NavigationInsetRules.INHERIT -> 0
                        NavigationInsetRules.SYSTEM -> 1
                        else -> 2
                    }
                    GlassDropdownPreference(
                        title = stringResource(R.string.navigation_inset_app_default),
                        items = listOf(
                            stringResource(R.string.navigation_inset_mode_inherit),
                            stringResource(R.string.navigation_inset_mode_system),
                            stringResource(R.string.navigation_inset_mode_custom),
                        ),
                        selectedIndex = mode,
                        backdrop = currentGlassOverlayBackdrop(),
                        enabled = writable,
                        onSelectedIndexChange = { index ->
                            if (index != mode) {
                                edit {
                                    it.withDefault(
                                        when (index) {
                                            0 -> NavigationInsetRules.INHERIT
                                            1 -> NavigationInsetRules.SYSTEM
                                            else -> profile.dp().coerceAtLeast(0)
                                        },
                                    )
                                }
                                rules = NavigationInsetRulesStore.readRules()
                            }
                        },
                    )
                    if (mode == 2) {
                        InsetSliderRow(
                            title = stringResource(R.string.navigation_inset_height),
                            value = profile.dp().coerceAtLeast(0),
                            enabled = writable,
                            onCommit = { dp ->
                                edit { it.withDefault(dp) }
                                rules = NavigationInsetRulesStore.readRules()
                            },
                        )
                    }
                    SwitchPreference(
                        title = stringResource(R.string.navigation_inset_app_footer_fill),
                        summary = stringResource(R.string.navigation_inset_app_footer_fill_summary),
                        checked = profile.defaultFooterFill(),
                        enabled = writable,
                        onCheckedChange = { enabled ->
                            edit { it.withDefaultFooterFill(enabled) }
                            rules = NavigationInsetRulesStore.readRules()
                        },
                    )
                }
            }
            item(key = "activity_actions") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    BasicComponent(
                        title = stringResource(R.string.navigation_inset_choose_activity),
                        summary = stringResource(R.string.navigation_inset_choose_activity_summary),
                        enabled = writable,
                        onClick = {
                            recordedActivities = null
                            chooseActivity = true
                        },
                    )
                    BasicComponent(
                        title = stringResource(R.string.navigation_inset_record_activity),
                        summary = stringResource(R.string.navigation_inset_record_activity_summary),
                        enabled = writable,
                        onClick = activity::recordActivities,
                    )
                }
            }
            items(profile.activityNames().toList(), key = { "activity:$it" }) { name ->
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    val value = profile.activities()[name] ?: NavigationInsetRules.INHERIT
                    val fill = when (profile.footerOverrides()[name]) {
                        true -> " · 强制取色补底"
                        false -> " · 补底关闭"
                        null -> ""
                    }
                    BasicComponent(
                        title = name.substringAfterLast('.'),
                        summary = "Activity · ${insetLabel(value, inheritFromApp = true)}$fill",
                        enabled = writable,
                        onClick = { activityEdit = name },
                    )
                }
            }
            item(key = "control_action") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(top = 8.dp, bottom = 12.dp),
                ) {
                    if (accessibilityReady) {
                        BasicComponent(
                            title = stringResource(R.string.navigation_inset_select_control),
                            summary = stringResource(R.string.navigation_inset_select_control_summary),
                            enabled = writable,
                            onClick = activity::selectControl,
                        )
                    } else {
                        BasicComponent(
                            title = stringResource(R.string.navigation_inset_enable_accessibility),
                            summary = stringResource(R.string.navigation_inset_enable_accessibility_summary),
                            onClick = activity::openAccessibility,
                        )
                    }
                }
            }
            items(profile.rules(), key = { "rule:${it.id()}" }) { rule ->
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 8.dp),
                ) {
                    BasicComponent(
                        title = NavigationInsetRules.markerLabel(rule.id()),
                        summary = insetLabel(rule.dp()),
                        enabled = writable,
                        onClick = { controlEdit = rule.id() },
                    )
                    if (profile.rules().firstOrNull()?.id() != rule.id()) {
                        TextButton(
                            text = stringResource(R.string.navigation_inset_raise_priority),
                            onClick = {
                                edit { latest ->
                                    val list = latest.rules().toMutableList()
                                    val index = list.indexOfFirst { it.id() == rule.id() }
                                    if (index > 0) list.add(index - 1, list.removeAt(index))
                                    latest.withRules(list)
                                }
                                rules = NavigationInsetRulesStore.readRules()
                            },
                            enabled = writable,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InsetSliderRow(
    title: String,
    value: Int,
    enabled: Boolean,
    onCommit: (Int) -> Unit,
) {
    var draft by remember(value) { mutableFloatStateOf(value.toFloat()) }
    val snapped = draft.roundToInt().coerceIn(0, NavigationBottomInset.MAX_DP)
    BasicComponent(
        title = title,
        summary = "$snapped dp",
        enabled = enabled,
        bottomAction = {
            Slider(
                value = draft.coerceIn(0f, NavigationBottomInset.MAX_DP.toFloat()),
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
                valueRange = 0f..NavigationBottomInset.MAX_DP.toFloat(),
                steps = NavigationBottomInset.MAX_DP - 1,
                onValueChangeFinished = {
                    val next = draft.roundToInt().coerceIn(0, NavigationBottomInset.MAX_DP)
                    draft = next.toFloat()
                    onCommit(next)
                },
                showKeyPoints = false,
                magnetThreshold = 0.01f,
                hapticEffect = SliderDefaults.SliderHapticEffect.Step,
            )
        },
    )
}

@Composable
private fun ActivityRuleDialog(
    name: String,
    initialValue: Int,
    initialFill: Boolean?,
    onDismiss: () -> Unit,
    onSave: (Int, Boolean?) -> Unit,
    onDelete: () -> Unit,
) {
    val modes = listOf(NavigationInsetRules.INHERIT, NavigationInsetRules.SYSTEM, 0)
    val customLabel = stringResource(R.string.navigation_inset_mode_custom)
    var mode by remember(name, initialValue) {
        mutableIntStateOf(if (initialValue < 0) initialValue else 0)
    }
    var dp by remember(name, initialValue) { mutableIntStateOf(initialValue.coerceAtLeast(0)) }
    var fill by remember(name, initialFill) { mutableStateOf(initialFill) }
    val fillOptions = listOf(null, true, false)
    GlassDialog(
        show = true,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(R.string.navigation_inset_activity_rule_title),
        summary = name,
        onDismissRequest = onDismiss,
    ) {
        ChoiceRow(
            title = stringResource(R.string.navigation_inset_mode_title),
            options = modes.map { if (it == 0) customLabel else insetLabel(it, inheritFromApp = true) },
            selectedIndex = modes.indexOf(mode).coerceAtLeast(0),
            onSelect = { index -> mode = modes.getOrElse(index) { NavigationInsetRules.INHERIT } },
        )
        if (mode == 0) {
            InsetSliderRow(
                title = stringResource(R.string.navigation_inset_height),
                value = dp,
                enabled = true,
                onCommit = { dp = it },
            )
        }
        ChoiceRow(
            title = stringResource(R.string.navigation_inset_footer_fill_title),
            options = listOf(
                stringResource(R.string.navigation_inset_fill_follow_app),
                stringResource(R.string.navigation_inset_fill_on),
                stringResource(R.string.navigation_inset_fill_off),
            ),
            selectedIndex = fillOptions.indexOf(fill).coerceAtLeast(0),
            onSelect = { index -> fill = fillOptions.getOrElse(index) { null } },
        )
        Spacer(Modifier.height(8.dp))
        DialogButtonRow(
            onCancel = onDismiss,
            onSave = { onSave(if (mode == 0) dp else mode, fill) },
            onDelete = onDelete,
        )
    }
}

@Composable
private fun ControlRuleDialog(
    id: String,
    initialValue: Int,
    onDismiss: () -> Unit,
    onSave: (Int) -> Unit,
    onDelete: () -> Unit,
) {
    val modes = listOf(NavigationInsetRules.SYSTEM, 0)
    val customLabel = stringResource(R.string.navigation_inset_mode_custom)
    var mode by remember(id, initialValue) {
        mutableIntStateOf(if (initialValue < 0) NavigationInsetRules.SYSTEM else 0)
    }
    var dp by remember(id, initialValue) { mutableIntStateOf(initialValue.coerceAtLeast(0)) }
    GlassDialog(
        show = true,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(R.string.navigation_inset_control_rule_title),
        summary = NavigationInsetRules.markerLabel(id),
        onDismissRequest = onDismiss,
    ) {
        ChoiceRow(
            title = stringResource(R.string.navigation_inset_mode_title),
            options = modes.map { if (it == 0) customLabel else insetLabel(it) },
            selectedIndex = modes.indexOf(mode).coerceAtLeast(0),
            onSelect = { index -> mode = modes.getOrElse(index) { NavigationInsetRules.SYSTEM } },
        )
        if (mode == 0) {
            InsetSliderRow(
                title = stringResource(R.string.navigation_inset_height),
                value = dp,
                enabled = true,
                onCommit = { dp = it },
            )
        }
        Spacer(Modifier.height(8.dp))
        DialogButtonRow(
            onCancel = onDismiss,
            onSave = { onSave(if (mode == 0) dp else mode) },
            onDelete = onDelete,
        )
    }
}

@Composable
private fun ChoiceRow(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = title,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            options.forEachIndexed { index, label ->
                TextButton(
                    text = label,
                    onClick = { onSelect(index) },
                    enabled = index != selectedIndex,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun DialogButtonRow(
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(
            text = stringResource(R.string.navigation_inset_delete),
            onClick = onDelete,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            text = stringResource(R.string.action_cancel),
            onClick = onCancel,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            text = stringResource(R.string.action_save),
            onClick = onSave,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ActivityPickerDialog(
    show: Boolean,
    pkg: String,
    recorded: List<String>?,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val context = LocalContext.current
    val searchState = rememberTextFieldState()
    val query = searchState.text.toString()
    val declared by produceState<List<NavigationInsetRulesStore.ActivityEntry>?>(null, pkg, show) {
        if (show) value = NavigationInsetRulesStore.declaredActivities(context, pkg)
    }
    val list = remember(declared, recorded, query) {
        val byName = declared.orEmpty().associateBy { it.name }
        val merged = (recorded.orEmpty().map { byName[it] ?: NavigationInsetRulesStore.ActivityEntry(it, null) } +
            declared.orEmpty()).distinctBy { it.name }
        merged.filter {
            query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) ||
                it.label?.contains(query.trim(), ignoreCase = true) == true
        }
    }
    GlassDialog(
        show = show,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(R.string.navigation_inset_choose_activity_title),
        onDismissRequest = onDismiss,
    ) {
        GlassTextField(
            state = searchState,
            modifier = Modifier.fillMaxWidth(),
            label = stringResource(R.string.navigation_inset_search_activity),
        )
        Spacer(Modifier.height(8.dp))
        if (declared == null && list.isEmpty()) {
            BasicComponent(title = stringResource(R.string.navigation_inset_loading))
        } else if (list.isEmpty()) {
            BasicComponent(title = stringResource(R.string.navigation_inset_no_activity))
        } else {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
                items(list, key = { it.name }) { entry ->
                    val recordedMark = if (recorded?.contains(entry.name) == true) "刚记录 · " else ""
                    BasicComponent(
                        title = entry.label ?: entry.name.substringAfterLast('.'),
                        summary = recordedMark + entry.name,
                        onClick = { onPick(entry.name) },
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss,
            )
        }
    }
}
