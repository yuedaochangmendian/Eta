package io.github.mangi.eta.ui.navigation

import android.content.res.AssetManager
import io.github.mangi.eta.hook.navigation.NavigationInsetRules
import org.json.JSONObject
import org.json.JSONTokener

/** 内置作者留白配置的解析与合并，移植自 ColorOS-Enhance / ColorOS++（MIT）。 */
internal object NavigationInsetPreset {
    const val ASSET = "navigation-inset-presets.json"

    data class Conflict(val pkg: String, val rule: String, val local: String, val incoming: String)
    data class Merge(val rules: NavigationInsetRules, val conflicts: List<Conflict>)

    fun read(assets: AssetManager): NavigationInsetRules =
        assets.open(ASSET).use { decode(it.readBytes().toString(Charsets.UTF_8)) }

    fun decode(text: String): NavigationInsetRules {
        val reader = JSONTokener(text.removePrefix("\uFEFF"))
        val root = reader.nextValue()
        require(root is JSONObject && reader.nextClean() == '\u0000') { "作者配置格式无效。" }
        val rules = NavigationInsetRules.parse(root.toString())
            ?: throw IllegalArgumentException("作者配置中的留白规则无效。")
        require(rules.apps().isNotEmpty()) { "作者配置中没有可导入的应用规则。" }
        return rules
    }

    fun merge(
        current: NavigationInsetRules,
        incoming: NavigationInsetRules,
        overwrite: Boolean,
        compareAppDefaults: Boolean = false,
    ): Merge {
        val conflicts = mutableListOf<Conflict>()
        val profiles = LinkedHashMap(current.apps())
        for ((pkg, provided) in incoming.apps()) {
            val saved = profiles[pkg]
            if (saved == null) {
                profiles[pkg] = provided
                continue
            }
            fun <T : Any> choose(rule: String, local: T?, added: T?, display: (T) -> String): T? {
                if (added == null || added == local) return local
                if (local == null) return added
                conflicts += Conflict(pkg, rule, display(local), display(added))
                return if (overwrite) added else local
            }
            val inherit = NavigationInsetRules.INHERIT
            val dp = choose(
                "应用默认留白",
                saved.dp().takeIf { compareAppDefaults || it != inherit },
                provided.dp().takeIf { compareAppDefaults || it != inherit },
            ) { if (it == inherit) "跟随全局" else presetInsetLabel(it) } ?: inherit
            val defaultFill = if (compareAppDefaults) {
                choose(
                    "应用默认强制取色补底",
                    saved.defaultFooterFill(),
                    provided.defaultFooterFill(),
                ) { if (it) "开启" else "关闭" } == true
            } else {
                saved.defaultFooterFill() || provided.defaultFooterFill()
            }
            val activities = LinkedHashMap(saved.activities())
            val fills = LinkedHashMap(saved.footerOverrides())
            for (name in provided.activityNames()) {
                choose("$name · 留白", activities[name], provided.activities()[name], ::presetInsetLabel)?.let {
                    activities[name] = it
                }
                choose(
                    "$name · 补底取色",
                    fills[name],
                    provided.footerOverrides()[name],
                ) { if (it) "开启" else "关闭" }?.let { fills[name] = it }
            }
            val markers = mergeMarkers(pkg, saved.rules(), provided.rules(), overwrite, conflicts)
            profiles[pkg] = NavigationInsetRules.Profile(dp, markers, activities, defaultFill, fills)
        }
        return Merge(NavigationInsetRules(profiles), conflicts)
    }

    private fun mergeMarkers(
        pkg: String,
        saved: List<NavigationInsetRules.Rule>,
        provided: List<NavigationInsetRules.Rule>,
        overwrite: Boolean,
        conflicts: MutableList<Conflict>,
    ): List<NavigationInsetRules.Rule> {
        val local = saved.associateBy { it.id() }
        val incoming = provided.associateBy { it.id() }
        val localOrder = local.keys.filter { it in incoming }
        val incomingOrder = incoming.keys.filter { it in local }
        val reorder = localOrder != incomingOrder
        if (reorder) {
            fun describe(order: List<String>) =
                order.joinToString(" → ", transform = NavigationInsetRules::markerLabel)
            conflicts += Conflict(pkg, "控件优先级", describe(localOrder), describe(incomingOrder))
        }
        val replacementOrder = incomingOrder.iterator()
        val merged = saved.map { savedRule ->
            val id = savedRule.id()
            val placed = if (overwrite && reorder && id in incoming) {
                local.getValue(replacementOrder.next())
            } else {
                savedRule
            }
            val supplied = incoming[placed.id()] ?: return@map placed
            if (placed.dp() == supplied.dp()) return@map placed
            conflicts += Conflict(
                pkg,
                "控件 · ${NavigationInsetRules.markerLabel(placed.id())}",
                presetInsetLabel(placed.dp()),
                presetInsetLabel(supplied.dp()),
            )
            if (overwrite) supplied else placed
        }
        return merged + provided.filter { it.id() !in local }
    }

    private fun presetInsetLabel(dp: Int) =
        if (dp == NavigationInsetRules.SYSTEM) "保持原厂" else "$dp dp"
}
