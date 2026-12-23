package io.github.mangi.eta.ui.screens.settings

import android.content.Intent
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.hook.navigation.NavigationAppearance
import io.github.mangi.eta.hook.navigation.NavigationLongPress
import io.github.mangi.eta.hook.navigation.NavigationTransitionMotion
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.navigation.NavigationInsetRulesActivity
import io.github.mangi.eta.ui.state.EnhancementSettingsHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt

/**
 * 导航小横条控制设置页。
 *
 * 功能与参数定义移植自 ColorOS-Enhance / ColorOS++（MIT License, Copyright (c) 2026 Howard）。
 */
@Composable
internal fun NavigationBarSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val history = remember(context.applicationContext) { EnhancementSettingsHistory(context) }
    var prefs by remember { mutableStateOf(Prefs.cachedRemotePreferencesForUi(EtaApp.serviceInstance)) }
    var values by remember { mutableStateOf(initialNavigationValues(prefs, history)) }

    DisposableEffect(prefs) {
        val target = prefs
        if (target == null) {
            values = initialNavigationValues(null, history)
            return@DisposableEffect onDispose {}
        }
        values = target.all
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, _ ->
            values = changed.all
        }
        target.registerOnSharedPreferenceChangeListener(listener)
        onDispose { target.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    DisposableEffect(Unit) {
        var lastService = EtaApp.serviceInstance
        val cached = Prefs.cachedRemotePreferencesForUi(lastService)
        if (cached != null) prefs = cached
        val listener = object : EtaApp.ServiceStateListener {
            override fun onServiceStateChanged(service: io.github.libxposed.service.XposedService?) {
                if (service === lastService && prefs != null) return
                lastService = service
                coroutineScope.launch {
                    val resolved = withContext(Dispatchers.IO) {
                        Prefs.remotePreferencesForUi(service).also { connected ->
                            if (connected != null) history.captureConnected(connected)
                        }
                    }
                    prefs = resolved
                }
            }
        }
        EtaApp.addServiceStateListener(listener, notifyImmediately = cached == null)
        onDispose { EtaApp.removeServiceStateListener(listener) }
    }

    val appearance = remember(values) { NavigationAppearance.from(values) }
    val editable = prefs != null
    val writeFailedText = stringResource(R.string.settings_write_failed)
    val invalidColorText = stringResource(R.string.navigation_bar_color_invalid)
    val invalidTransitionText = stringResource(R.string.navigation_bar_transition_invalid)

    fun commitBoolean(key: String, value: Boolean) {
        val target = prefs ?: return
        if (commitPrefBoolean(target, key, value)) {
            history.recordCommittedBoolean(key, value)
            values = target.all
        } else {
            Toast.makeText(context.applicationContext, writeFailedText, Toast.LENGTH_SHORT).show()
        }
    }

    fun commitInt(key: String, value: Int) {
        val target = prefs ?: return
        if (commitPrefInt(target, key, value)) {
            history.recordCommittedInt(key, value)
            values = target.all
        } else {
            Toast.makeText(context.applicationContext, writeFailedText, Toast.LENGTH_SHORT).show()
        }
    }

    fun commitTransitionInt(key: String, value: Int) {
        if (!NavigationTransitionMotion.validEdit(key, value, values)) {
            Toast.makeText(context.applicationContext, invalidTransitionText, Toast.LENGTH_SHORT).show()
            return
        }
        commitInt(key, value)
    }

    fun commitLongPressAction(index: Int) {
        commitInt(Prefs.Keys.NAV_OCR_ACTION, index)
        commitBoolean(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH, index == 1)
    }

    fun commitString(key: String, value: String) {
        val target = prefs ?: return
        if (commitPrefString(target, key, value)) {
            history.recordCommittedString(key, value)
            values = target.all
        } else {
            Toast.makeText(context.applicationContext, writeFailedText, Toast.LENGTH_SHORT).show()
        }
    }

    var colorDialogKey by remember { mutableStateOf<String?>(null) }
    val colorTextState = rememberTextFieldState()
    fun openColorDialog(key: String) {
        colorTextState.setTextAndPlaceCursorAtEnd(NavigationAppearance.storedColor(values, key))
        colorDialogKey = key
    }

    val colorLabelFollowSystem = stringResource(R.string.navigation_bar_color_follow_system)
    val unitSeconds = stringResource(R.string.navigation_bar_unit_seconds)
    val unitMs = stringResource(R.string.navigation_bar_unit_ms)
    val unitDp = stringResource(R.string.navigation_bar_unit_dp)
    fun colorLabel(key: String): String {
        val stored = NavigationAppearance.storedColor(values, key)
        return stored.ifEmpty { colorLabelFollowSystem }
    }

    ScaffoldPage(
        title = stringResource(R.string.navigation_bar_settings_title),
        onBack = onBack,
        overlay = {
            GlassDialog(
                show = colorDialogKey != null,
                backdrop = currentGlassOverlayBackdrop(),
                title = stringResource(R.string.navigation_bar_color_dialog_title),
                summary = stringResource(R.string.navigation_bar_color_dialog_summary),
                onDismissRequest = { colorDialogKey = null },
            ) {
                GlassTextField(
                    state = colorTextState,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                DialogActions(
                    confirmText = stringResource(R.string.action_confirm),
                    onCancel = { colorDialogKey = null },
                    onConfirm = {
                        val key = colorDialogKey ?: return@DialogActions
                        val normalized = NavigationAppearance.normalizeColor(colorTextState.text.toString())
                        if (normalized == null) {
                            Toast.makeText(context.applicationContext, invalidColorText, Toast.LENGTH_SHORT).show()
                        } else {
                            commitString(key, normalized)
                            colorDialogKey = null
                        }
                    },
                )
            }
        },
    ) {
        item(key = "navigation_master") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(top = 8.dp, bottom = 12.dp),
            ) {
                val masterEnabled = Prefs.isEnabledValue(values, Prefs.Keys.NAV_ENABLED)
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_master_title),
                    summary = stringResource(R.string.navigation_bar_master_summary),
                    checked = masterEnabled,
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_ENABLED, it) },
                    enabled = editable,
                )
            }
        }

        item(key = "navigation_transition") {
            SmallTitle(stringResource(R.string.navigation_bar_section_transition))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                val masterEnabled = Prefs.isEnabledValue(values, Prefs.Keys.NAV_ENABLED)
                val transitionEnabled = Prefs.isEnabledValue(values, Prefs.Keys.NAV_TRANSITION_OPTIMIZATIONS)
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_transition_optimizations),
                    summary = stringResource(R.string.navigation_bar_transition_optimizations_summary),
                    checked = transitionEnabled,
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_TRANSITION_OPTIMIZATIONS, it) },
                    enabled = editable && masterEnabled,
                )
                AnimatedVisibility(visible = transitionEnabled) {
                    androidx.compose.foundation.layout.Column {
                        val curves = listOf(
                            stringResource(R.string.navigation_bar_curve_linear),
                            stringResource(R.string.navigation_bar_curve_slow_ends),
                            stringResource(R.string.navigation_bar_curve_fast_start),
                            stringResource(R.string.navigation_bar_curve_fast_end),
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_open_start),
                            summary = stringResource(R.string.navigation_bar_open_start_summary),
                            value = navigationIntValue(values, Prefs.Keys.NAV_HANDLE_OPEN_START, 45),
                            min = 0,
                            max = 100,
                            step = 1,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitTransitionInt(Prefs.Keys.NAV_HANDLE_OPEN_START, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_open_end),
                            summary = stringResource(R.string.navigation_bar_open_end_summary),
                            value = navigationIntValue(values, Prefs.Keys.NAV_HANDLE_OPEN_END, 90),
                            min = 0,
                            max = 100,
                            step = 1,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitTransitionInt(Prefs.Keys.NAV_HANDLE_OPEN_END, it) },
                        )
                        GlassDropdownPreference(
                            title = stringResource(R.string.navigation_bar_open_curve),
                            items = curves,
                            selectedIndex = navigationIntValue(values, Prefs.Keys.NAV_HANDLE_OPEN_CURVE, 1).coerceIn(0, 3),
                            backdrop = currentGlassOverlayBackdrop(),
                            enabled = editable,
                            onSelectedIndexChange = { commitInt(Prefs.Keys.NAV_HANDLE_OPEN_CURVE, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_open_strength),
                            summary = stringResource(R.string.navigation_bar_open_strength_summary),
                            value = navigationIntValue(values, Prefs.Keys.NAV_HANDLE_OPEN_STRENGTH, 100),
                            min = 0,
                            max = 100,
                            step = 1,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitInt(Prefs.Keys.NAV_HANDLE_OPEN_STRENGTH, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_close_start),
                            summary = stringResource(R.string.navigation_bar_close_start_summary),
                            value = navigationIntValue(values, Prefs.Keys.NAV_HANDLE_CLOSE_START, 90),
                            min = 0,
                            max = 100,
                            step = 1,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitTransitionInt(Prefs.Keys.NAV_HANDLE_CLOSE_START, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_close_end),
                            summary = stringResource(R.string.navigation_bar_close_end_summary),
                            value = navigationIntValue(values, Prefs.Keys.NAV_HANDLE_CLOSE_END, 35),
                            min = 0,
                            max = 100,
                            step = 1,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitTransitionInt(Prefs.Keys.NAV_HANDLE_CLOSE_END, it) },
                        )
                        GlassDropdownPreference(
                            title = stringResource(R.string.navigation_bar_close_curve),
                            items = curves,
                            selectedIndex = navigationIntValue(values, Prefs.Keys.NAV_HANDLE_CLOSE_CURVE, 1).coerceIn(0, 3),
                            backdrop = currentGlassOverlayBackdrop(),
                            enabled = editable,
                            onSelectedIndexChange = { commitInt(Prefs.Keys.NAV_HANDLE_CLOSE_CURVE, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_close_strength),
                            summary = stringResource(R.string.navigation_bar_close_strength_summary),
                            value = navigationIntValue(values, Prefs.Keys.NAV_HANDLE_CLOSE_STRENGTH, 100),
                            min = 0,
                            max = 100,
                            step = 1,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitInt(Prefs.Keys.NAV_HANDLE_CLOSE_STRENGTH, it) },
                        )
                    }
                }
            }
        }

        item(key = "navigation_appearance") {
            SmallTitle(stringResource(R.string.navigation_bar_section_appearance))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_custom_appearance),
                    summary = stringResource(R.string.navigation_bar_custom_appearance_summary),
                    checked = appearance.enabled,
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_APPEARANCE_ENABLED, it) },
                    enabled = editable,
                )
                AnimatedVisibility(visible = appearance.enabled) {
                    androidx.compose.foundation.layout.Column {
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_length),
                            summary = stringResource(R.string.navigation_bar_length_summary),
                            value = appearance.lengthPercent,
                            min = NavigationAppearance.MIN_PERCENT,
                            max = NavigationAppearance.LENGTH_MAX,
                            step = NavigationAppearance.PERCENT_STEP,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitInt(Prefs.Keys.NAV_LENGTH, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_thickness),
                            summary = stringResource(R.string.navigation_bar_thickness_summary),
                            value = appearance.thicknessPercent,
                            min = NavigationAppearance.MIN_PERCENT,
                            max = NavigationAppearance.THICKNESS_MAX,
                            step = NavigationAppearance.PERCENT_STEP,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitInt(Prefs.Keys.NAV_THICKNESS, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_bottom_offset),
                            summary = stringResource(R.string.navigation_bar_bottom_offset_summary),
                            value = appearance.bottomOffsetTenths,
                            min = NavigationAppearance.MIN_BOTTOM,
                            max = NavigationAppearance.MAX_BOTTOM,
                            step = NavigationAppearance.BOTTOM_STEP,
                            enabled = editable,
                            format = { formatTenthsDp(it, unitDp) },
                            onCommit = { commitInt(Prefs.Keys.NAV_BOTTOM_OFFSET, it) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.navigation_bar_color_on_dark),
                            summary = colorLabel(Prefs.Keys.NAV_COLOR_ON_DARK),
                            enabled = editable,
                            onClick = { openColorDialog(Prefs.Keys.NAV_COLOR_ON_DARK) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.navigation_bar_color_on_light),
                            summary = colorLabel(Prefs.Keys.NAV_COLOR_ON_LIGHT),
                            enabled = editable,
                            onClick = { openColorDialog(Prefs.Keys.NAV_COLOR_ON_LIGHT) },
                        )
                    }
                }
            }
        }

        item(key = "navigation_opacity") {
            SmallTitle(stringResource(R.string.navigation_bar_section_opacity))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_opacity_enabled),
                    summary = stringResource(R.string.navigation_bar_opacity_enabled_summary),
                    checked = appearance.opacityEnabled,
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_OPACITY_ENABLED, it) },
                    enabled = editable,
                )
                AnimatedVisibility(visible = appearance.opacityEnabled) {
                    androidx.compose.foundation.layout.Column {
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_idle_opacity),
                            summary = stringResource(R.string.navigation_bar_idle_opacity_summary),
                            value = appearance.idleOpacity,
                            min = 0,
                            max = 100,
                            step = 1,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitInt(Prefs.Keys.NAV_IDLE_OPACITY, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_active_opacity),
                            summary = stringResource(R.string.navigation_bar_active_opacity_summary),
                            value = appearance.activeOpacity,
                            min = 0,
                            max = 100,
                            step = 1,
                            enabled = editable,
                            format = { "$it%" },
                            onCommit = { commitInt(Prefs.Keys.NAV_ACTIVE_OPACITY, it) },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_idle_delay),
                            summary = stringResource(R.string.navigation_bar_idle_delay_summary),
                            value = appearance.idleDelayTenths,
                            min = NavigationAppearance.MIN_IDLE_DELAY,
                            max = NavigationAppearance.MAX_IDLE_DELAY,
                            step = NavigationAppearance.IDLE_DELAY_STEP,
                            enabled = editable,
                            format = { formatSeconds(it, unitSeconds) },
                            onCommit = { commitInt(Prefs.Keys.NAV_IDLE_DELAY, it) },
                        )
                        SwitchPreference(
                            title = stringResource(R.string.navigation_bar_opacity_animation),
                            summary = stringResource(R.string.navigation_bar_opacity_animation_summary),
                            checked = appearance.animateOpacity,
                            onCheckedChange = { commitBoolean(Prefs.Keys.NAV_OPACITY_ANIMATION, it) },
                            enabled = editable,
                        )
                    }
                }
            }
        }

        item(key = "navigation_back") {
            SmallTitle(stringResource(R.string.navigation_bar_section_back))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                val mode = navigationIntValue(values, Prefs.Keys.NAV_SIDE_BACK_MATERIAL, 0).coerceIn(0, 3)
                GlassDropdownPreference(
                    title = stringResource(R.string.navigation_bar_back_material),
                    items = listOf(
                        stringResource(R.string.navigation_bar_back_mode_stock),
                        stringResource(R.string.navigation_bar_back_mode_blur),
                        stringResource(R.string.navigation_bar_back_mode_system),
                        stringResource(R.string.navigation_bar_back_mode_hidden),
                    ),
                    selectedIndex = mode,
                    backdrop = currentGlassOverlayBackdrop(),
                    enabled = editable,
                    onSelectedIndexChange = { commitInt(Prefs.Keys.NAV_SIDE_BACK_MATERIAL, it) },
                )
                AnimatedVisibility(visible = mode == 1 || mode == 2) {
                    androidx.compose.foundation.layout.Column {
                        SwitchPreference(
                            title = stringResource(R.string.navigation_bar_back_live_background),
                            summary = stringResource(R.string.navigation_bar_back_live_background_summary),
                            checked = Prefs.isEnabledValue(values, Prefs.Keys.NAV_SIDE_BACK_LIVE_BACKGROUND),
                            onCheckedChange = { commitBoolean(Prefs.Keys.NAV_SIDE_BACK_LIVE_BACKGROUND, it) },
                            enabled = editable,
                        )
                        if (mode == 1) {
                            NavigationSliderRow(
                                title = stringResource(R.string.navigation_bar_back_blur_radius),
                                summary = stringResource(R.string.navigation_bar_back_blur_radius_summary),
                                value = navigationIntValue(values, Prefs.Keys.NAV_SIDE_BACK_BLUR_RADIUS, 22),
                                min = 4,
                                max = 40,
                                step = 1,
                                enabled = editable,
                                format = { "$it $unitDp" },
                                onCommit = { commitInt(Prefs.Keys.NAV_SIDE_BACK_BLUR_RADIUS, it) },
                            )
                            NavigationSliderRow(
                                title = stringResource(R.string.navigation_bar_back_blur_tint),
                                summary = stringResource(R.string.navigation_bar_back_blur_tint_summary),
                                value = navigationIntValue(values, Prefs.Keys.NAV_SIDE_BACK_BLUR_TINT, 24),
                                min = 0,
                                max = 100,
                                step = 1,
                                enabled = editable,
                                format = { "$it%" },
                                onCommit = { commitInt(Prefs.Keys.NAV_SIDE_BACK_BLUR_TINT, it) },
                            )
                        } else {
                            NavigationSliderRow(
                                title = stringResource(R.string.navigation_bar_back_material_radius),
                                summary = stringResource(R.string.navigation_bar_back_material_radius_summary),
                                value = navigationIntValue(values, Prefs.Keys.NAV_SIDE_BACK_MATERIAL_RADIUS, 100),
                                min = 0,
                                max = 100,
                                step = 1,
                                enabled = editable,
                                format = { "$it%" },
                                onCommit = { commitInt(Prefs.Keys.NAV_SIDE_BACK_MATERIAL_RADIUS, it) },
                            )
                            NavigationSliderRow(
                                title = stringResource(R.string.navigation_bar_back_material_opacity),
                                summary = stringResource(R.string.navigation_bar_back_material_opacity_summary),
                                value = navigationIntValue(values, Prefs.Keys.NAV_SIDE_BACK_MATERIAL_OPACITY, 100),
                                min = 0,
                                max = 100,
                                step = 1,
                                enabled = editable,
                                format = { "$it%" },
                                onCommit = { commitInt(Prefs.Keys.NAV_SIDE_BACK_MATERIAL_OPACITY, it) },
                            )
                        }
                    }
                }
            }
        }

        item(key = "navigation_visibility") {
            SmallTitle(stringResource(R.string.navigation_bar_section_visibility))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_hide_home),
                    summary = stringResource(R.string.navigation_bar_hide_home_summary),
                    checked = Prefs.isEnabledValue(values, Prefs.Keys.NAV_HIDE_HOME),
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_HIDE_HOME, it) },
                    enabled = editable && Prefs.isEnabledValue(values, Prefs.Keys.NAV_ENABLED),
                )
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_hide_panel),
                    summary = stringResource(R.string.navigation_bar_hide_panel_summary),
                    checked = Prefs.isEnabledValue(values, Prefs.Keys.NAV_HIDE_PANEL),
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_HIDE_PANEL, it) },
                    enabled = editable && Prefs.isEnabledValue(values, Prefs.Keys.NAV_ENABLED),
                )
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_hide_recents),
                    summary = stringResource(R.string.navigation_bar_hide_recents_summary),
                    checked = Prefs.isEnabledValue(values, Prefs.Keys.NAV_OVERVIEW_IOS_STYLE),
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_OVERVIEW_IOS_STYLE, it) },
                    enabled = editable && Prefs.isEnabledValue(values, Prefs.Keys.NAV_ENABLED),
                )
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_show_lockscreen),
                    summary = stringResource(R.string.navigation_bar_show_lockscreen_summary),
                    checked = Prefs.isEnabledValue(values, Prefs.Keys.NAV_SHOW_LOCKSCREEN),
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_SHOW_LOCKSCREEN, it) },
                    enabled = editable && Prefs.isEnabledValue(values, Prefs.Keys.NAV_ENABLED),
                )
            }
        }

        item(key = "navigation_background") {
            SmallTitle(stringResource(R.string.navigation_bar_section_background))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_transparent_background),
                    summary = stringResource(R.string.navigation_bar_transparent_background_summary),
                    checked = Prefs.isEnabledValue(values, Prefs.Keys.NAV_TRANSPARENT_BACKGROUND),
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_TRANSPARENT_BACKGROUND, it) },
                    enabled = editable,
                )
                val bottomInsetEnabled = Prefs.isEnabledValue(values, Prefs.Keys.NAV_BOTTOM_INSET_ENABLED)
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_bottom_inset),
                    summary = stringResource(R.string.navigation_bar_bottom_inset_summary),
                    checked = bottomInsetEnabled,
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_BOTTOM_INSET_ENABLED, it) },
                    enabled = editable,
                )
                AnimatedVisibility(visible = bottomInsetEnabled) {
                    androidx.compose.foundation.layout.Column {
                        val mode = navigationIntValue(values, Prefs.Keys.NAV_BOTTOM_INSET_MODE, 0)
                        val modeItems = listOf(
                            stringResource(R.string.navigation_bar_bottom_inset_custom),
                            stringResource(R.string.navigation_bar_bottom_inset_stock),
                        )
                        GlassDropdownPreference(
                            title = stringResource(R.string.navigation_bar_bottom_inset_mode),
                            items = modeItems,
                            selectedIndex = if (mode == 1) 1 else 0,
                            backdrop = currentGlassOverlayBackdrop(),
                            enabled = editable,
                            onSelectedIndexChange = { index ->
                                commitInt(
                                    Prefs.Keys.NAV_BOTTOM_INSET_MODE,
                                    if (index == 1) 1 else 0,
                                )
                            },
                        )
                        NavigationSliderRow(
                            title = stringResource(R.string.navigation_bar_bottom_inset_size),
                            summary = stringResource(R.string.navigation_bar_bottom_inset_size_summary),
                            value = navigationIntValue(values, Prefs.Keys.NAV_BOTTOM_INSET_DP, 0),
                            min = 0,
                            max = 48,
                            step = 1,
                            enabled = editable && mode != 1,
                            format = { "$it $unitDp" },
                            onCommit = { commitInt(Prefs.Keys.NAV_BOTTOM_INSET_DP, it) },
                        )
                    }
                }
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_landscape_sampling),
                    summary = stringResource(R.string.navigation_bar_landscape_sampling_summary),
                    checked = Prefs.isEnabledValue(values, Prefs.Keys.NAV_LANDSCAPE_SAMPLING),
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_LANDSCAPE_SAMPLING, it) },
                    enabled = editable,
                )
                ArrowPreference(
                    title = stringResource(R.string.navigation_bar_inset_rules_entry),
                    summary = stringResource(R.string.navigation_bar_inset_rules_entry_summary),
                    enabled = editable,
                    onClick = {
                        context.startActivity(Intent(context, NavigationInsetRulesActivity::class.java))
                    },
                )
            }
        }

        item(key = "navigation_long_press") {
            SmallTitle(stringResource(R.string.navigation_bar_section_long_press))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                val action = NavigationLongPress.action(values)
                GlassDropdownPreference(
                    title = stringResource(R.string.navigation_bar_long_press_action),
                    items = listOf(
                        stringResource(R.string.navigation_bar_action_stock),
                        stringResource(R.string.navigation_bar_action_search),
                        stringResource(R.string.navigation_bar_action_assist),
                        stringResource(R.string.navigation_bar_action_google),
                    ),
                    selectedIndex = action.coerceIn(0, 3),
                    backdrop = currentGlassOverlayBackdrop(),
                    enabled = editable,
                    onSelectedIndexChange = { commitLongPressAction(it) },
                )
                if (action == 3) {
                    SwitchPreference(
                        title = stringResource(R.string.navigation_bar_google_screen),
                        summary = stringResource(R.string.navigation_bar_google_screen_summary),
                        checked = Prefs.isEnabledValue(values, Prefs.Keys.NAV_OCR_GOOGLE_SCREEN),
                        onCheckedChange = { commitBoolean(Prefs.Keys.NAV_OCR_GOOGLE_SCREEN, it) },
                        enabled = editable,
                    )
                }
                val holdEnabled = Prefs.isEnabledValue(values, Prefs.Keys.NAV_OCR_HOLD_ENABLED)
                SwitchPreference(
                    title = stringResource(R.string.navigation_bar_hold_enabled),
                    summary = stringResource(R.string.navigation_bar_hold_enabled_summary),
                    checked = holdEnabled,
                    onCheckedChange = { commitBoolean(Prefs.Keys.NAV_OCR_HOLD_ENABLED, it) },
                    enabled = editable,
                )
                AnimatedVisibility(visible = holdEnabled) {
                    NavigationSliderRow(
                        title = stringResource(R.string.navigation_bar_hold_duration),
                        summary = stringResource(R.string.navigation_bar_hold_duration_summary),
                        value = navigationIntValue(values, Prefs.Keys.NAV_OCR_HOLD_MS, 800),
                        min = 400,
                        max = 2000,
                        step = 50,
                        enabled = editable,
                        format = { "$it $unitMs" },
                        onCommit = { commitInt(Prefs.Keys.NAV_OCR_HOLD_MS, it) },
                    )
                }
            }
            FooterHint(
                text = stringResource(
                    if (editable) R.string.navigation_bar_scope_hint
                    else R.string.navigation_bar_framework_disconnected,
                ),
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
    }
}

@Composable
private fun NavigationSliderRow(
    title: String,
    summary: String?,
    value: Int,
    min: Int,
    max: Int,
    step: Int,
    enabled: Boolean,
    format: (Int) -> String,
    onCommit: (Int) -> Unit,
) {
    var draft by remember(value) { mutableFloatStateOf(value.toFloat()) }
    val snappedDraft = snapSliderValue(draft, min, max, step)
    BasicComponent(
        title = title,
        summary = summary,
        enabled = enabled,
        endActions = {
            Text(
                text = format(snappedDraft),
                fontSize = MiuixTheme.textStyles.body2.fontSize,
                color = MiuixTheme.colorScheme.onSurfaceVariantActions,
            )
        },
        bottomAction = {
            Slider(
                value = draft.coerceIn(min.toFloat(), max.toFloat()),
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
                valueRange = min.toFloat()..max.toFloat(),
                steps = ((max - min) / step - 1).coerceAtLeast(0),
                onValueChangeFinished = {
                    val snapped = snapSliderValue(draft, min, max, step)
                    draft = snapped.toFloat()
                    onCommit(snapped)
                },
                showKeyPoints = false,
                magnetThreshold = 0.01f,
                hapticEffect = SliderDefaults.SliderHapticEffect.Step,
            )
        },
    )
}

private fun snapSliderValue(value: Float, min: Int, max: Int, step: Int): Int {
    val snapped = min + ((value - min) / step).roundToInt() * step
    return snapped.coerceIn(min, max)
}

private fun formatTenthsDp(tenths: Int, unit: String): String {
    val value = tenths / 10f
    val number = if (value > 0) "+%.1f".format(value) else "%.1f".format(value)
    return "$number $unit"
}

private fun formatSeconds(tenths: Int, unit: String): String =
    "%.1f %s".format(tenths / 10f, unit)

private fun navigationIntValue(values: Map<String, *>, key: String, default: Int): Int =
    values[key] as? Int ?: default

private fun initialNavigationValues(
    prefs: SharedPreferences?,
    history: EnhancementSettingsHistory,
): Map<String, Any?> {
    prefs?.all?.let { return it }
    val values = mutableMapOf<String, Any?>()
    NAV_UI_BOOLEAN_KEYS.forEach { key ->
        values[key] = history.checked(key, Prefs.Keys.BOOLEAN_DEFAULTS[key] ?: false)
    }
    values[Prefs.Keys.NAV_LENGTH] = history.intValue(Prefs.Keys.NAV_LENGTH, 100)
    values[Prefs.Keys.NAV_THICKNESS] = history.intValue(Prefs.Keys.NAV_THICKNESS, 100)
    values[Prefs.Keys.NAV_BOTTOM_OFFSET] = history.intValue(Prefs.Keys.NAV_BOTTOM_OFFSET, 0)
    values[Prefs.Keys.NAV_IDLE_OPACITY] = history.intValue(Prefs.Keys.NAV_IDLE_OPACITY, 65)
    values[Prefs.Keys.NAV_ACTIVE_OPACITY] = history.intValue(Prefs.Keys.NAV_ACTIVE_OPACITY, 100)
    values[Prefs.Keys.NAV_IDLE_DELAY] = history.intValue(Prefs.Keys.NAV_IDLE_DELAY, 20)
    values[Prefs.Keys.NAV_BOTTOM_INSET_MODE] = history.intValue(Prefs.Keys.NAV_BOTTOM_INSET_MODE, 0)
    values[Prefs.Keys.NAV_BOTTOM_INSET_DP] = history.intValue(Prefs.Keys.NAV_BOTTOM_INSET_DP, 0)
    values[Prefs.Keys.NAV_OCR_HOLD_MS] = history.intValue(Prefs.Keys.NAV_OCR_HOLD_MS, 800)
    values[Prefs.Keys.NAV_OCR_ACTION] = history.intValue(Prefs.Keys.NAV_OCR_ACTION, 1)
    values[Prefs.Keys.NAV_HANDLE_OPEN_START] = history.intValue(Prefs.Keys.NAV_HANDLE_OPEN_START, 45)
    values[Prefs.Keys.NAV_HANDLE_OPEN_END] = history.intValue(Prefs.Keys.NAV_HANDLE_OPEN_END, 90)
    values[Prefs.Keys.NAV_HANDLE_CLOSE_START] = history.intValue(Prefs.Keys.NAV_HANDLE_CLOSE_START, 90)
    values[Prefs.Keys.NAV_HANDLE_CLOSE_END] = history.intValue(Prefs.Keys.NAV_HANDLE_CLOSE_END, 35)
    values[Prefs.Keys.NAV_HANDLE_OPEN_CURVE] = history.intValue(Prefs.Keys.NAV_HANDLE_OPEN_CURVE, 1)
    values[Prefs.Keys.NAV_HANDLE_CLOSE_CURVE] = history.intValue(Prefs.Keys.NAV_HANDLE_CLOSE_CURVE, 1)
    values[Prefs.Keys.NAV_HANDLE_OPEN_STRENGTH] = history.intValue(Prefs.Keys.NAV_HANDLE_OPEN_STRENGTH, 100)
    values[Prefs.Keys.NAV_HANDLE_CLOSE_STRENGTH] = history.intValue(Prefs.Keys.NAV_HANDLE_CLOSE_STRENGTH, 100)
    values[Prefs.Keys.NAV_SIDE_BACK_MATERIAL] = history.intValue(Prefs.Keys.NAV_SIDE_BACK_MATERIAL, 0)
    values[Prefs.Keys.NAV_SIDE_BACK_BLUR_RADIUS] = history.intValue(Prefs.Keys.NAV_SIDE_BACK_BLUR_RADIUS, 22)
    values[Prefs.Keys.NAV_SIDE_BACK_BLUR_TINT] = history.intValue(Prefs.Keys.NAV_SIDE_BACK_BLUR_TINT, 24)
    values[Prefs.Keys.NAV_SIDE_BACK_MATERIAL_RADIUS] = history.intValue(Prefs.Keys.NAV_SIDE_BACK_MATERIAL_RADIUS, 100)
    values[Prefs.Keys.NAV_SIDE_BACK_MATERIAL_OPACITY] = history.intValue(Prefs.Keys.NAV_SIDE_BACK_MATERIAL_OPACITY, 100)
    values[Prefs.Keys.NAV_COLOR_ON_DARK] = history.stringValue(Prefs.Keys.NAV_COLOR_ON_DARK, "")
    values[Prefs.Keys.NAV_COLOR_ON_LIGHT] = history.stringValue(Prefs.Keys.NAV_COLOR_ON_LIGHT, "")
    return values
}

private val NAV_UI_BOOLEAN_KEYS = setOf(
    Prefs.Keys.NAV_ENABLED,
    Prefs.Keys.NAV_APPEARANCE_ENABLED,
    Prefs.Keys.NAV_OPACITY_ENABLED,
    Prefs.Keys.NAV_OPACITY_ANIMATION,
    Prefs.Keys.NAV_HIDE_HOME,
    Prefs.Keys.NAV_HIDE_PANEL,
    Prefs.Keys.NAV_OVERVIEW_IOS_STYLE,
    Prefs.Keys.NAV_SHOW_LOCKSCREEN,
    Prefs.Keys.NAV_TRANSPARENT_BACKGROUND,
    Prefs.Keys.NAV_BOTTOM_INSET_ENABLED,
    Prefs.Keys.NAV_LANDSCAPE_SAMPLING,
    Prefs.Keys.NAV_OCR_HOLD_ENABLED,
    Prefs.Keys.NAV_OCR_GOOGLE_SCREEN,
    Prefs.Keys.NAV_TRANSITION_OPTIMIZATIONS,
    Prefs.Keys.NAV_SIDE_BACK_LIVE_BACKGROUND,
)

private fun commitPrefBoolean(prefs: SharedPreferences, key: String, value: Boolean): Boolean =
    runCatching { prefs.edit().putBoolean(key, value).commit() }.getOrDefault(false)

private fun commitPrefInt(prefs: SharedPreferences, key: String, value: Int): Boolean =
    runCatching { prefs.edit().putInt(key, value).commit() }.getOrDefault(false)

private fun commitPrefString(prefs: SharedPreferences, key: String, value: String): Boolean =
    runCatching { prefs.edit().putString(key, value).commit() }.getOrDefault(false)

