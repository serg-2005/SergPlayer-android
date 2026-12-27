package com.sergplayer.lite.ui

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Debug
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.PosterLoader
import com.sergplayer.lite.R
import com.sergplayer.lite.SergApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * WebOS-parity Settings screen:
 *  - Linear vertical list of categories (like Home list mode); opening a category reveals its items.
 *  - Diagnostics is located strictly inside `О программе` (no duplicate top-level Diagnostics item).
 *  - Parameter name left-aligned at start of row, current value right-aligned at end of row.
 *  - Default focus ALWAYS lands on the first row (never on top menu buttons).
 *  - Feedback dialog sends user text + full diagnostic report directly to Telegram via Edge Gateways.
 */
object SettingsScreens {

    private const val APP_VERSION = "1.0.0"

    private data class CatDef(val id: String, val labelRes: Int, val descRes: Int, val iconRes: Int)

    fun build(
        activity: Activity,
        scope: CoroutineScope,
        initialTab: String = "root",
        onRequestTopMenu: () -> Unit = {},
        onTabChanged: (String) -> Unit = {},
        onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
        onUiScaleChanged: (Int) -> Unit = {},
        onSettingsChanged: () -> Unit,
    ): View {
        val t = ThemeEngine.tokens
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(activity, 20), dp(activity, 8), dp(activity, 20), dp(activity, 14))
        }

        val subHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            clipChildren = false
            clipToPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 1), 0, dp(activity, 6))
            visibility = View.GONE
        }
        val btnBack = UiIcons.makeOutlinedBackButton(
            activity,
            label = activity.getString(R.string.common_back),
            textSizeSp = 12.5f,
        ).apply {
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    onRequestTopMenu()
                    return@setOnKeyListener true
                }
                false
            }
        }
        val crumbTv = TextView(activity).apply {
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            includeFontPadding = false
            setPadding(dp(activity, 10), 0, dp(activity, 8), 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subHeader.addView(btnBack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        subHeader.addView(crumbTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        })

        val contentBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(contentBox) }

        val categories = listOf(
            CatDef("player", R.string.settings_tab_player, R.string.settings_cat_player_desc, R.drawable.ic_ui_settings),
            CatDef("edge", R.string.settings_tab_edge, R.string.settings_cat_edge_desc, R.drawable.ic_ui_layers),
            CatDef("ui", R.string.settings_tab_ui_skins, R.string.settings_cat_ui_desc, R.drawable.ic_ui_grid),
            CatDef("about", R.string.settings_tab_about, R.string.settings_cat_about_desc, R.drawable.ic_ui_info),
        )
        val validViews = setOf("root", "player", "edge", "ui", "about", "diag")
        var currentView = if (initialTab in validViews) initialTab else "root"

        fun focusFirstContentRow() {
            for (i in 0 until contentBox.childCount) {
                val ch = contentBox.getChildAt(i) ?: continue
                if (ch.isFocusable) {
                    UiIcons.focusViewWhenReady(ch)
                    return
                }
                if (ch is ViewGroup) {
                    val inner = FocusTrapDialog.collectFocusables(ch).firstOrNull()
                    if (inner != null) {
                        UiIcons.focusViewWhenReady(inner)
                        return
                    }
                }
            }
        }

        lateinit var openView: (viewId: String, focusContent: Boolean) -> Unit

        fun handleBack(): Boolean = when (currentView) {
            "diag" -> {
                openView("about", true)
                true
            }
            "player", "edge", "ui", "about" -> {
                openView("root", true)
                true
            }
            else -> false
        }

        btnBack.setOnClickListener { handleBack() }
        onRegisterBackHandler { handleBack() }

        openView = { viewId, focusContent ->
            val resolved = if (viewId in validViews) viewId else "root"
            currentView = resolved
            onTabChanged(resolved)
            contentBox.removeAllViews()
            scroll.scrollTo(0, 0)

            val settingsLabel = activity.getString(R.string.settings_title)
            if (resolved == "root") {
                subHeader.visibility = View.GONE
            } else {
                subHeader.visibility = View.VISIBLE
                crumbTv.text = when (resolved) {
                    "player" -> "$settingsLabel › ${activity.getString(R.string.settings_tab_player)}"
                    "edge" -> "$settingsLabel › ${activity.getString(R.string.settings_tab_edge)}"
                    "ui" -> "$settingsLabel › ${activity.getString(R.string.settings_tab_ui_skins)}"
                    "about" -> "$settingsLabel › ${activity.getString(R.string.settings_tab_about)}"
                    "diag" -> "$settingsLabel › ${activity.getString(R.string.settings_tab_about)} › ${activity.getString(R.string.settings_tab_diag)}"
                    else -> settingsLabel
                }
            }

            val onUpFromFirstRow: () -> Unit = if (resolved == "root") {
                { onRequestTopMenu() }
            } else {
                {
                    btnBack.requestFocus()
                    Unit
                }
            }

            when (resolved) {
                "root" -> {
                    categories.forEachIndexed { idx, cat ->
                        addCategoryRow(
                            activity = activity,
                            box = contentBox,
                            title = activity.getString(cat.labelRes),
                            subtitle = activity.getString(cat.descRes),
                            iconRes = cat.iconRes,
                            isFirst = idx == 0,
                            isLast = idx == categories.lastIndex,
                            onUpFromFirst = onRequestTopMenu,
                            onClick = { openView(cat.id, true) },
                        )
                    }
                    if (focusContent) focusFirstContentRow()
                }
                "player" -> renderPlayerTab(activity, scope, contentBox, focusContent, onUpFromFirstRow, ::focusFirstContentRow, onSettingsChanged)
                "edge" -> renderEdgeTab(activity, scope, contentBox, focusContent, onUpFromFirstRow, ::focusFirstContentRow)
                "ui" -> renderUiTab(activity, scope, contentBox, focusContent, onUpFromFirstRow, ::focusFirstContentRow, onUiScaleChanged, onSettingsChanged)
                "about" -> renderAboutTab(activity, scope, contentBox, focusContent, onUpFromFirstRow, ::focusFirstContentRow, onOpenDiag = { openView("diag", true) }, onUiScaleChanged = onUiScaleChanged, onSettingsChanged = onSettingsChanged)
                "diag" -> renderDiagTab(activity, scope, contentBox, focusContent, onUpFromFirstRow, ::focusFirstContentRow, onSettingsChanged)
            }
        }

        root.addView(subHeader)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        openView(currentView, true)
        return root
    }

    private fun addCategoryRow(
        activity: Activity,
        box: LinearLayout,
        title: String,
        subtitle: String,
        iconRes: Int,
        isFirst: Boolean,
        isLast: Boolean,
        onUpFromFirst: () -> Unit,
        onClick: () -> Unit,
    ): View {
        val t = ThemeEngine.tokens
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ThemeEngine.cardSelector(activity)
            isFocusable = true
            isFocusableInTouchMode = false
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            setOnClickListener { onClick() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return@setOnKeyListener true
                        KeyEvent.KEYCODE_DPAD_UP -> if (isFirst) {
                            onUpFromFirst()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> if (isLast) {
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
        }
        val icon = UiIcons.makeIconView(activity, iconRes, 22, t.accent)
        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 14), 0, dp(activity, 12), 0)
        }
        textCol.addView(TextView(activity).apply {
            text = title
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (subtitle.isNotEmpty()) {
            textCol.addView(TextView(activity).apply {
                text = subtitle
                setTextColor(t.text3)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(activity, 2), 0, 0)
            })
        }
        val chev = UiIcons.makeIconView(activity, R.drawable.ic_ui_chevron_right, 18, t.text3)
        row.addView(icon)
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(chev)
        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(activity, 7)
        })
        return row
    }

    private fun renderPlayerTab(
        activity: Activity,
        scope: CoroutineScope,
        box: LinearLayout,
        focusContent: Boolean,
        onUpFromFirst: () -> Unit,
        focusFirst: () -> Unit,
        onSettingsChanged: () -> Unit,
    ) {
        scope.launch {
            val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            fun savePatch(focusIdx: Int, block: JSONObject.() -> Unit) {
                s.block()
                scope.launch {
                    CoreBridge.call("settings.save", s)
                    onSettingsChanged()
                    box.removeAllViews()
                    renderPlayerTab(activity, scope, box, false, onUpFromFirst, focusFirst, onSettingsChanged)
                    focusRowAt(box, focusIdx)
                }
            }

            val playerMode = s.optString("playerMode", "internal")
            val modeLabels = linkedMapOf(
                "internal" to activity.getString(R.string.player_internal),
                "vimu" to activity.getString(R.string.player_vimu),
                "justplayer" to activity.getString(R.string.player_justplayer),
                "system" to activity.getString(R.string.player_system),
            )
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_player_mode),
                value = modeLabels[playerMode] ?: playerMode,
                isFirst = true,
                onUpFromFirst = onUpFromFirst,
            ) {
                FocusTrapDialog.showSelect(
                    activity,
                    activity.getString(R.string.settings_player_mode),
                    modeLabels.map { FocusTrapDialog.Option(it.key, it.value) },
                    playerMode,
                ) { opt -> savePatch(0) { put("playerMode", opt.value) } }
            }

            val cacheMb = s.optLong("seedpipeCacheMb", 0L)
            val cacheLabel = if (cacheMb == 0L) activity.getString(R.string.settings_seedpipe_auto) else activity.getString(R.string.common_mb, cacheMb)
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_seedpipe_cache),
                value = cacheLabel,
            ) {
                val opts = listOf(0L, 24L, 32L, 48L, 64L, 128L).map {
                    FocusTrapDialog.Option(
                        it.toString(),
                        if (it == 0L) activity.getString(R.string.settings_seedpipe_auto) else activity.getString(R.string.common_mb, it),
                    )
                }
                FocusTrapDialog.showSelect(activity, activity.getString(R.string.settings_seedpipe_cache), opts, cacheMb.toString()) { opt ->
                    savePatch(1) { put("seedpipeCacheMb", opt.value.toLong()) }
                }
            }

            val peers = s.optLong("seedpipeMaxPeers", 0L)
            val peersLabel = if (peers == 0L) activity.getString(R.string.settings_seedpipe_auto) else peers.toString()
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_seedpipe_peers),
                value = peersLabel,
            ) {
                val opts = listOf(0, 25, 35, 50, 80, 120).map {
                    FocusTrapDialog.Option(it.toString(), if (it == 0) activity.getString(R.string.settings_seedpipe_auto) else it.toString())
                }
                FocusTrapDialog.showSelect(activity, activity.getString(R.string.settings_seedpipe_peers), opts, peers.toString()) { opt ->
                    savePatch(2) { put("seedpipeMaxPeers", opt.value.toLong()) }
                }
            }

            val jacredResp = CoreBridge.call("parsers.getAllSettings", JSONObject().put("moduleId", "sp.searcher.jacred"))
            val jacredMirrors = CoreBridge.optDataObject(jacredResp).optString("mirrors", "").trim()
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_jacred_servers),
                subtitle = activity.getString(R.string.settings_jacred_servers_desc),
                value = jacredMirrors.ifBlank { activity.getString(R.string.common_off) },
            ) {
                FocusTrapDialog.showInput(
                    activity,
                    activity.getString(R.string.settings_jacred_servers),
                    jacredMirrors,
                    activity.getString(R.string.settings_jacred_servers_hint),
                ) { v ->
                    val cleaned = v.trim()
                    scope.launch {
                        CoreBridge.call(
                            "parsers.setSetting",
                            JSONObject()
                                .put("moduleId", "sp.searcher.jacred")
                                .put("key", "mirrors")
                                .put("value", cleaned),
                        )
                        onSettingsChanged()
                        box.removeAllViews()
                        renderPlayerTab(activity, scope, box, false, onUpFromFirst, focusFirst, onSettingsChanged)
                        focusRowAt(box, 3)
                    }
                }
            }

            val torrUrl = s.optString("torrserveUrl", "")
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_torrserve_url),
                value = torrUrl.ifBlank { activity.getString(R.string.common_off) },
            ) {
                FocusTrapDialog.showInput(activity, activity.getString(R.string.settings_torrserve_url), torrUrl, "http://192.168.1.10:8090") { v ->
                    savePatch(4) { put("torrserveUrl", v.trim()) }
                }
            }

            val udpxy = s.optString("udpxyUrl", "")
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_udpxy_url),
                value = udpxy.ifBlank { activity.getString(R.string.common_off) },
            ) {
                FocusTrapDialog.showInput(activity, activity.getString(R.string.settings_udpxy_url), udpxy, "http://192.168.1.1:4022") { v ->
                    savePatch(5) { put("udpxyUrl", v.trim().trimEnd('/')) }
                }
            }

            val timeout = s.optLong("timeoutSec", 20L)
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_timeout),
                value = "$timeout ${activity.getString(R.string.sub_sec)}",
            ) {
                val opts = listOf(10, 15, 20, 30, 45, 60).map { FocusTrapDialog.Option(it.toString(), "$it ${activity.getString(R.string.sub_sec)}") }
                FocusTrapDialog.showSelect(activity, activity.getString(R.string.settings_timeout), opts, timeout.toString()) { opt ->
                    savePatch(6) { put("timeoutSec", opt.value.toLong()) }
                }
            }

            if (focusContent) focusFirst()
        }
    }

    /**
     * Exact webOS `sp.net.edge` Edge Proxy & Network tab:
     *  1. Enable Edge Gateway cascade (On / Off)
     *  2. Last used gateway (readonly status)
     *  3. Check gateways (live latency probe by gateway name, without exposing internal URLs/keys)
     */
    private fun renderEdgeTab(
        activity: Activity,
        scope: CoroutineScope,
        box: LinearLayout,
        focusContent: Boolean,
        onUpFromFirst: () -> Unit,
        focusFirst: () -> Unit,
    ) {
        scope.launch {
            val cfg = CoreBridge.optDataObject(CoreBridge.call("edge.getConfig"))
            val mode = cfg.optString("mode", "auto_cascade")
            val enabled = mode != "disabled"

            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.edge_cascade_toggle),
                subtitle = activity.getString(R.string.edge_cascade_desc),
                value = activity.getString(if (enabled) R.string.common_on else R.string.common_off),
                isFirst = true,
                onUpFromFirst = onUpFromFirst,
            ) {
                FocusTrapDialog.showSelect(
                    activity,
                    activity.getString(R.string.edge_cascade_toggle),
                    listOf(
                        FocusTrapDialog.Option("on", activity.getString(R.string.common_on)),
                        FocusTrapDialog.Option("off", activity.getString(R.string.common_off)),
                    ),
                    if (enabled) "on" else "off",
                ) { opt ->
                    cfg.put("mode", if (opt.value == "on") "auto_cascade" else "disabled")
                    scope.launch {
                        CoreBridge.call("edge.saveConfig", cfg)
                        box.removeAllViews()
                        renderEdgeTab(activity, scope, box, false, onUpFromFirst, focusFirst)
                        focusRowAt(box, 0)
                    }
                }
            }

            val lastUsed = cfg.optString("lastUsedGateway", "").ifBlank { "—" }
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.edge_last_gateway_label),
                value = lastUsed,
                showChevron = false,
            ) {
                // Readonly informational row (matching webOS `readonly: true`)
            }

            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.edge_probe),
                value = activity.getString(R.string.sources_test),
            ) {
                val live = FocusTrapDialog.showLiveList(
                    activity,
                    activity.getString(R.string.edge_probe_title),
                    activity.getString(R.string.common_loading),
                )
                scope.launch {
                    val res = CoreBridge.optDataArray(CoreBridge.call("edge.probeGateways"))
                    val lines = (0 until res.length()).map { idx ->
                        val r = res.optJSONObject(idx) ?: JSONObject()
                        val mark = if (r.optBoolean("ok")) "✓" else "✗"
                        val err = r.optString("error", "")
                        val tail = if (err.isNotEmpty()) "$err (${r.optLong("latencyMs")} ms)" else "${r.optLong("latencyMs")} ms"
                        "$mark  ${r.optString("name")} — $tail"
                    }
                    val okCount = (0 until res.length()).count { res.optJSONObject(it)?.optBoolean("ok") == true }
                    live.update(activity.getString(R.string.edge_probe_summary, okCount, res.length()), lines)
                }
            }

            if (focusContent) focusFirst()
        }
    }

    private fun renderUiTab(
        activity: Activity,
        scope: CoroutineScope,
        box: LinearLayout,
        focusContent: Boolean,
        onUpFromFirst: () -> Unit,
        focusFirst: () -> Unit,
        onUiScaleChanged: (Int) -> Unit,
        onSettingsChanged: () -> Unit,
    ) {
        scope.launch {
            val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            fun savePatch(focusIdx: Int, block: JSONObject.() -> Unit) {
                s.block()
                scope.launch {
                    CoreBridge.call("settings.save", s)
                    onSettingsChanged()
                    box.removeAllViews()
                    renderUiTab(activity, scope, box, false, onUpFromFirst, focusFirst, onUiScaleChanged, onSettingsChanged)
                    focusRowAt(box, focusIdx)
                }
            }

            val curUiScale = UiScaleHelper.getUiScale(activity)
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_ui_scale),
                subtitle = activity.getString(R.string.settings_ui_scale_desc),
                value = "$curUiScale%",
                isFirst = true,
                onUpFromFirst = onUpFromFirst,
            ) {
                val opts = listOf(85, 100, 115, 130).map { FocusTrapDialog.Option(it.toString(), "$it%") }
                FocusTrapDialog.showSelect(activity, activity.getString(R.string.settings_ui_scale), opts, curUiScale.toString()) { opt ->
                    val nextScale = opt.value.toIntOrNull() ?: 100
                    if (nextScale != curUiScale) {
                        UiScaleHelper.setUiScale(activity, nextScale)
                        onUiScaleChanged(nextScale)
                    }
                }
            }

            val defaultStart = UiScaleHelper.getDefaultStartScreen(activity)
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_default_start),
                subtitle = activity.getString(R.string.settings_default_start_desc),
                value = activity.getString(if (defaultStart == "sources") R.string.rail_sources else R.string.nav_home),
            ) {
                FocusTrapDialog.showSelect(
                    activity,
                    activity.getString(R.string.settings_default_start),
                    listOf(
                        FocusTrapDialog.Option("home", activity.getString(R.string.nav_home)),
                        FocusTrapDialog.Option("sources", activity.getString(R.string.rail_sources)),
                    ),
                    defaultStart,
                ) { opt ->
                    UiScaleHelper.setDefaultStartScreen(activity, opt.value)
                    box.removeAllViews()
                    renderUiTab(activity, scope, box, false, onUpFromFirst, focusFirst, onUiScaleChanged, onSettingsChanged)
                    focusRowAt(box, 1)
                }
            }

            val openLast = UiScaleHelper.isOpenLastCatalogEnabled(activity)
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_open_last_catalog),
                subtitle = activity.getString(R.string.settings_open_last_catalog_desc),
                value = activity.getString(if (openLast) R.string.common_on else R.string.common_off),
            ) {
                FocusTrapDialog.showSelect(
                    activity,
                    activity.getString(R.string.settings_open_last_catalog),
                    listOf(
                        FocusTrapDialog.Option("on", activity.getString(R.string.common_on)),
                        FocusTrapDialog.Option("off", activity.getString(R.string.common_off)),
                    ),
                    if (openLast) "on" else "off",
                ) { opt ->
                    UiScaleHelper.setOpenLastCatalogEnabled(activity, opt.value == "on")
                    box.removeAllViews()
                    renderUiTab(activity, scope, box, false, onUpFromFirst, focusFirst, onUiScaleChanged, onSettingsChanged)
                    focusRowAt(box, 2)
                }
            }

            val catMode = s.optString("catalogMode", "grid")
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_catalog_mode),
                value = if (catMode == "list") activity.getString(R.string.common_mode_list) else activity.getString(R.string.common_mode_grid),
            ) {
                FocusTrapDialog.showSelect(
                    activity,
                    activity.getString(R.string.settings_catalog_mode),
                    listOf(
                        FocusTrapDialog.Option("grid", activity.getString(R.string.common_mode_grid)),
                        FocusTrapDialog.Option("list", activity.getString(R.string.common_mode_list)),
                    ),
                    catMode,
                ) { opt ->
                    UiScaleHelper.setGlobalCatalogModeFromSettings(activity, opt.value)
                    savePatch(3) { put("catalogMode", opt.value) }
                }
            }

            val tzOffset = s.optInt("timezoneOffset", 0)
            val tzStr = activity.getString(R.string.settings_hours_fmt, if (tzOffset >= 0) "+$tzOffset" else tzOffset.toString())
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_timezone),
                value = tzStr,
            ) {
                val opts = (-12..14).map { v ->
                    val lbl = activity.getString(R.string.settings_hours_fmt, if (v >= 0) "+$v" else v.toString())
                    FocusTrapDialog.Option(v.toString(), lbl)
                }
                FocusTrapDialog.showSelect(activity, activity.getString(R.string.settings_timezone), opts, tzOffset.toString()) { opt ->
                    savePatch(4) { put("timezoneOffset", opt.value.toIntOrNull() ?: 0) }
                }
            }

            val epgUrl = s.optString("epgUrl", "")
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_epg_url),
                value = summarizeEpgUrls(epgUrl),
            ) {
                FocusTrapDialog.showInput(activity, activity.getString(R.string.settings_epg_url), epgUrl, multiline = true) { v ->
                    savePatch(5) { put("epgUrl", v.trim()) }
                }
            }

            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_epg_refresh),
                value = activity.getString(R.string.common_refresh),
            ) {
                Toast.makeText(activity, activity.getString(R.string.common_loading), Toast.LENGTH_SHORT).show()
                scope.launch {
                    val r = CoreBridge.call("epg.refresh", JSONObject())
                    val d = CoreBridge.optDataObject(r)
                    Toast.makeText(
                        activity,
                        if (r.optBoolean("ok")) "EPG: ${d.optInt("channels")} / ${d.optInt("programs")}" else r.optString("error"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }

            // ── Skins section ───────────────────────────────────────
            val activeSkinId = s.optString("skin", "default")
            val customJson = s.optString("customSkinsJson", "[]")
            ThemeEngine.applyFromSettings(activeSkinId, customJson)
            if (com.sergplayer.lite.tv.TvChannelManager.isSupported(activity)) {
                val enabledCount = com.sergplayer.lite.tv.TvChannelManager.getEnabledRowIds(activity).size
                addSettingRow(
                    activity = activity,
                    box = box,
                    title = activity.getString(R.string.tv_channels_title),
                    subtitle = activity.getString(R.string.tv_channels_desc),
                    value = activity.getString(R.string.tv_channels_count, enabledCount),
                ) {
                    showTvChannelsDialog(activity, scope) {
                        renderUiTab(activity, scope, box, true, onUpFromFirst, focusFirst, onUiScaleChanged, onSettingsChanged)
                    }
                }
            }

            val allSkins = ThemeEngine.allSkins()
            val activeSkinName = allSkins.firstOrNull { it.id == activeSkinId }?.name ?: activeSkinId

            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_skin),
                value = activeSkinName,
            ) {
                val opts = allSkins.map { FocusTrapDialog.Option(it.id, it.name) }
                FocusTrapDialog.showSelect(activity, activity.getString(R.string.settings_skin), opts, activeSkinId) { opt ->
                    savePatch(7) { put("skin", opt.value) }
                }
            }

            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_skin_import),
                value = "JSON",
            ) {
                FocusTrapDialog.showInput(
                    activity,
                    activity.getString(R.string.settings_skin_import),
                    "",
                    activity.getString(R.string.settings_skin_import_hint),
                ) { url ->
                    val clean = url.trim()
                    if (clean.startsWith("http")) {
                        scope.launch {
                            val r = CoreBridge.call("skins.importUrl", JSONObject().put("url", clean))
                            if (!r.optBoolean("ok")) {
                                FocusTrapDialog.showMessage(activity, activity.getString(R.string.common_error), r.optString("error"))
                                return@launch
                            }
                            val newSkin = CoreBridge.optDataObject(r)
                            val arr = try { JSONArray(customJson) } catch (_: Throwable) { JSONArray() }
                            val filtered = JSONArray()
                            for (i in 0 until arr.length()) {
                                val ex = arr.optJSONObject(i) ?: continue
                                if (ex.optString("id") != newSkin.optString("id")) filtered.put(ex)
                            }
                            filtered.put(newSkin)
                            Toast.makeText(
                                activity,
                                activity.getString(R.string.settings_skin_imported, newSkin.optString("name")),
                                Toast.LENGTH_SHORT,
                            ).show()
                            savePatch(5) {
                                put("customSkinsJson", filtered.toString())
                                put("skin", newSkin.optString("id"))
                            }
                        }
                    }
                }
            }

            val customList = ThemeEngine.customSkinsRaw()
            if (customList.isNotEmpty()) {
                addSettingRow(
                    activity = activity,
                    box = box,
                    title = activity.getString(R.string.settings_skin_delete),
                    value = customList.size.toString(),
                    dangerValue = true,
                ) {
                    val opts = customList.map { FocusTrapDialog.Option(it.id, it.name) }
                    FocusTrapDialog.showSelect(activity, activity.getString(R.string.settings_skin_delete), opts) { picked ->
                        val arr = try { JSONArray(customJson) } catch (_: Throwable) { JSONArray() }
                        val filtered = JSONArray()
                        for (i in 0 until arr.length()) {
                            val ex = arr.optJSONObject(i) ?: continue
                            if (ex.optString("id") != picked.value) filtered.put(ex)
                        }
                        savePatch(5) {
                            put("customSkinsJson", filtered.toString())
                            if (activeSkinId == picked.value) put("skin", "default")
                        }
                    }
                }
            }

            // Visual 2-column skin preview grid
            val skinGrid = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(activity, 6), 0, 0)
            }
            var curRow: LinearLayout? = null
            allSkins.forEachIndexed { idx, sk ->
                if (idx % 2 == 0) {
                    curRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    skinGrid.addView(curRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(activity, 8)
                    })
                }
                val isAct = sk.id == activeSkinId
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = ThemeEngine.cardSelector(activity)
                    isSelected = isAct
                    isFocusable = true
                    isFocusableInTouchMode = false
                    setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                    setOnClickListener {
                        savePatch(5) { put("skin", sk.id) }
                    }
                }
                val swatch = View(activity).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(sk.tokens.bg1, sk.tokens.accent),
                    ).apply {
                        cornerRadius = dp(activity, 8).toFloat()
                        setStroke(dp(activity, 1).coerceAtLeast(1), sk.tokens.strokeStrong)
                    }
                }
                val infoCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(activity, 10), 0, dp(activity, 8), 0)
                }
                infoCol.addView(TextView(activity).apply {
                    text = sk.name
                    setTextColor(ThemeEngine.tokens.text)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    maxLines = 1
                })
                infoCol.addView(TextView(activity).apply {
                    text = if (ThemeEngine.isRussian) sk.descRu else sk.descEn
                    setTextColor(ThemeEngine.tokens.text2)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 2
                })
                card.addView(swatch, LinearLayout.LayoutParams(dp(activity, 38), dp(activity, 38)))
                card.addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (isAct) {
                    card.addView(TextView(activity).apply {
                        text = "✓ ${activity.getString(R.string.skin_active_badge)}"
                        setTextColor(ThemeEngine.tokens.accent)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    })
                }
                curRow?.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx % 2 == 0) marginEnd = dp(activity, 8)
                })
            }
            if (allSkins.size % 2 == 1) {
                curRow?.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            }
            box.addView(skinGrid)

            if (focusContent) focusFirst()
        }
    }

    /**
     * Exact webOS `Settings.tsx` `about` category (`О программе` + `Лицензии` + `Диагностика` + `Обратная связь` + `Сброс`).
     */
    private fun renderAboutTab(
        activity: Activity,
        scope: CoroutineScope,
        box: LinearLayout,
        focusContent: Boolean,
        onUpFromFirst: () -> Unit,
        focusFirst: () -> Unit,
        onOpenDiag: () -> Unit,
        onUiScaleChanged: (Int) -> Unit,
        onSettingsChanged: () -> Unit,
    ) {
        val curVer = AppUpdater.currentVersionName(activity)
        addSettingRow(
            activity = activity,
            box = box,
            title = activity.getString(R.string.settings_about_version),
            subtitle = activity.getString(R.string.settings_about_version_desc),
            value = curVer,
            isFirst = true,
            onUpFromFirst = onUpFromFirst,
        ) {
            val abis = Build.SUPPORTED_ABIS.joinToString(", ")
            FocusTrapDialog.showMessage(
                activity,
                activity.getString(R.string.settings_about_version),
                "sergPlayer $curVer\nAndroid ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\nABI: $abis",
            )
        }

        addSettingRow(
            activity = activity,
            box = box,
            title = activity.getString(R.string.update_check_title),
            subtitle = activity.getString(R.string.update_check_desc),
            value = activity.getString(R.string.update_check_btn),
        ) {
            AppUpdater.checkManually(activity, scope)
        }

        addSettingRow(
            activity = activity,
            box = box,
            title = activity.getString(R.string.settings_tab_diag),
            subtitle = activity.getString(R.string.settings_about_diag_desc),
            value = activity.getString(R.string.settings_open_action),
        ) {
            onOpenDiag()
        }

        addSettingRow(
            activity = activity,
            box = box,
            title = activity.getString(R.string.settings_about_feedback),
            subtitle = activity.getString(R.string.settings_about_feedback_desc),
            value = "@sergplayer_bot",
        ) {
            FocusTrapDialog.showConfirm(
                activity,
                activity.getString(R.string.settings_about_feedback),
                activity.getString(R.string.settings_about_feedback_body),
                activity.getString(R.string.feedback_send_btn),
                activity.getString(R.string.common_close),
                onPositive = {
                    FocusTrapDialog.showInput(
                        activity,
                        activity.getString(R.string.settings_about_feedback),
                        "",
                        activity.getString(R.string.feedback_hint),
                        multiline = true,
                    ) { text ->
                        val msg = text.trim()
                        if (msg.isEmpty()) {
                            Toast.makeText(activity, activity.getString(R.string.feedback_empty), Toast.LENGTH_SHORT).show()
                        } else {
                            sendFeedbackToTelegram(activity, scope, msg)
                        }
                    }
                },
            )
        }

        addSettingRow(
            activity = activity,
            box = box,
            title = activity.getString(R.string.settings_about_licenses),
            subtitle = activity.getString(R.string.settings_about_licenses_desc),
            value = activity.getString(R.string.settings_open_action),
        ) {
            showLicensesDialog(activity, scope)
        }

        addSettingRow(
            activity = activity,
            box = box,
            title = activity.getString(R.string.settings_reset_all),
            subtitle = activity.getString(R.string.settings_reset_all_desc),
            value = activity.getString(R.string.common_reset),
            dangerValue = true,
        ) {
            FocusTrapDialog.showConfirm(
                activity,
                activity.getString(R.string.settings_reset_all),
                activity.getString(R.string.settings_reset_confirm),
                activity.getString(R.string.common_reset),
                activity.getString(R.string.common_cancel),
                onPositive = {
                    val prevScale = UiScaleHelper.getUiScale(activity)
                    UiScaleHelper.resetAll(activity)
                    scope.launch {
                        CoreBridge.call("settings.save", JSONObject())
                        onSettingsChanged()
                        if (prevScale != 100) {
                            onUiScaleChanged(100)
                        } else {
                            Toast.makeText(activity, activity.getString(R.string.common_ok), Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            )
        }

        if (focusContent) focusFirst()
    }

    private fun renderDiagTab(
        activity: Activity,
        scope: CoroutineScope,
        box: LinearLayout,
        focusContent: Boolean,
        onUpFromFirst: () -> Unit,
        focusFirst: () -> Unit,
        onSettingsChanged: () -> Unit,
    ) {
        scope.launch {
            // Cache & History cleanup rows moved here per user specification!
            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_clear_cache),
                value = activity.getString(R.string.common_delete),
                isFirst = true,
                onUpFromFirst = onUpFromFirst,
            ) {
                PosterLoader.evictAll()
                scope.launch {
                    CoreBridge.call("cache.clear")
                    Toast.makeText(activity, activity.getString(R.string.diag_clear_cache_done), Toast.LENGTH_SHORT).show()
                }
            }

            addSettingRow(
                activity = activity,
                box = box,
                title = activity.getString(R.string.settings_clear_history),
                value = activity.getString(R.string.common_delete),
            ) {
                FocusTrapDialog.showConfirm(
                    activity,
                    activity.getString(R.string.settings_clear_history),
                    activity.getString(R.string.diag_clear_history_confirm),
                    activity.getString(R.string.common_delete),
                    activity.getString(R.string.common_cancel),
                    onPositive = {
                        scope.launch {
                            CoreBridge.call("history.clear")
                            CoreBridge.call("searchHistory.clear")
                            onSettingsChanged()
                            Toast.makeText(activity, activity.getString(R.string.diag_clear_history_done), Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }

            val lastCrash = SergApp.readLastCrash(activity)
            if (lastCrash.isNotEmpty()) {
                addSettingRow(
                    activity = activity,
                    box = box,
                    title = activity.getString(R.string.diag_clear_crash),
                    value = activity.getString(R.string.common_delete),
                ) {
                    SergApp.clearLastCrash(activity)
                    box.removeAllViews()
                    renderDiagTab(activity, scope, box, true, onUpFromFirst, focusFirst, onSettingsChanged)
                }
            }

            val d = CoreBridge.optDataObject(CoreBridge.call("diag.info"))
            val srcArr = CoreBridge.optDataArray(CoreBridge.call("sources.list"))
            val report = buildDiagReport(activity, d, srcArr.length())

            val tv = TextView(activity).apply {
                text = report
                setTextColor(ThemeEngine.tokens.text)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                background = ThemeEngine.panelDrawable(activity, elevated = true)
                setPadding(dp(activity, 18), dp(activity, 14), dp(activity, 18), dp(activity, 14))
            }
            box.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 6)
            })

            if (lastCrash.isNotEmpty()) {
                val crashTv = TextView(activity).apply {
                    text = "${activity.getString(R.string.diag_last_crash)}:\n$lastCrash"
                    setTextColor(ThemeEngine.tokens.danger)
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    background = ThemeEngine.panelDrawable(activity, elevated = true)
                    setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
                }
                box.addView(crashTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(activity, 10)
                })
            }

            if (focusContent) focusFirst()
        }
    }

    /**
     * Two-column setting row: parameter title (+ optional subtitle) strictly at START of row,
     * current value (+ optional chevron) strictly at END of row.
     */
    private fun addSettingRow(
        activity: Activity,
        box: LinearLayout,
        title: String,
        value: String,
        subtitle: String = "",
        dangerValue: Boolean = false,
        showChevron: Boolean = true,
        isFirst: Boolean = false,
        onUpFromFirst: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): View {
        val t = ThemeEngine.tokens
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ThemeEngine.cardSelector(activity)
            isFocusable = true
            isFocusableInTouchMode = false
            setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            setOnClickListener { onClick() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        return@setOnKeyListener true
                    }
                    if (isFirst && keyCode == KeyEvent.KEYCODE_DPAD_UP && onUpFromFirst != null) {
                        onUpFromFirst()
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        val leftCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(activity).apply {
            text = title
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.START
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        leftCol.addView(titleTv)
        if (subtitle.isNotEmpty()) {
            leftCol.addView(TextView(activity).apply {
                text = subtitle
                setTextColor(t.text3)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.START
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(activity, 2), 0, 0)
            })
        }

        val rightRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 14), 0, 0, 0)
        }
        val valueTv = TextView(activity).apply {
            text = value
            setTextColor(if (dangerValue) t.danger else t.accent)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(activity, 340)
        }
        rightRow.addView(valueTv)
        if (showChevron) {
            rightRow.addView(
                UiIcons.makeIconView(activity, R.drawable.ic_ui_chevron_right, 17, t.text3),
                LinearLayout.LayoutParams(dp(activity, 17), dp(activity, 17)).apply {
                    marginStart = dp(activity, 6)
                },
            )
        }

        row.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(rightRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(activity, 8)
        })
        return row
    }

    private fun focusRowAt(box: LinearLayout, index: Int) {
        if (box.childCount <= 0) return
        val target = box.getChildAt(index.coerceIn(0, box.childCount - 1)) ?: return
        UiIcons.focusViewWhenReady(target)
    }

    private fun summarizeEpgUrls(raw: String): String {
        val parts = raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "—"
        val firstHost = try {
            URI(parts[0]).host ?: parts[0]
        } catch (_: Throwable) {
            parts[0]
        }
        return if (parts.size == 1) firstHost else "$firstHost +${parts.size - 1}"
    }

    private fun buildDiagReport(activity: Activity, d: JSONObject, sourcesCount: Int): String {
        val rt = Runtime.getRuntime()
        val jvmUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        val totalPssMb = memInfo.totalPss / 1024
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val availMb = mi.availMem / (1024 * 1024)
        val dm = activity.resources.displayMetrics
        return buildString {
            appendLine("sergPlayer v${AppUpdater.currentVersionName(activity)}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MODEL}")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()} · UI: ${dm.widthPixels}×${dm.heightPixels} (${UiScaleHelper.getUiScale(activity)}%)")
            appendLine()
            appendLine("ОЗУ устройства: ${d.optLong("totalRamMb")} МБ (lowRam=${d.optBoolean("isLowRam")})")
            appendLine("Свободно в системе: $availMb МБ")
            appendLine("Процесс PSS (всё вместе): $totalPssMb МБ")
            appendLine("JVM Heap занято: $jvmUsedMb МБ")
            appendLine("QuickJS активен: ${if (d.optBoolean("quickJsActive")) "Да" else "Нет (выгружен)"}")
            appendLine()
            appendLine("Seedpipe порт: ${d.optInt("seedpipePort")} · кэш: ${d.optLong("seedpipeCacheMb")} МБ · пиры: ${d.optInt("seedpipeMaxPeers")}")
            appendLine("Edge-прокси: ${d.optString("edgeMode")} · шлюз: ${d.optString("edgeLastUsed")}")
            appendLine("Источников: $sourcesCount · EPG: ${d.optLong("epgChannels")} кан. / ${d.optLong("epgPrograms")} прогр.")
        }.trimEnd()
    }

    private fun sendFeedbackToTelegram(activity: Activity, scope: CoroutineScope, userMessage: String) {
        Toast.makeText(activity, activity.getString(R.string.feedback_sending), Toast.LENGTH_SHORT).show()
        scope.launch {
            val d = CoreBridge.optDataObject(CoreBridge.call("diag.info"))
            val srcArr = CoreBridge.optDataArray(CoreBridge.call("sources.list"))
            val edgeCfg = CoreBridge.optDataObject(CoreBridge.call("edge.getConfig"))
            val appSettings = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            val report = buildDiagReport(activity, d, srcArr.length())
            val lastCrash = SergApp.readLastCrash(activity)
            val dm = activity.resources.displayMetrics

            val logs = JSONArray()
            report.lines().forEach { logs.put(it) }
            if (lastCrash.isNotEmpty()) {
                logs.put("")
                logs.put("--- Last crash ---")
                lastCrash.lines().take(12).forEach { logs.put(it) }
            }

            val payload = JSONObject()
                .put("kind", "diagnostic")
                .put("appVersion", AppUpdater.currentVersionName(activity))
                .put(
                    "platform",
                    JSONObject()
                        .put("isAndroid", true)
                        .put("screen", "${dm.widthPixels}x${dm.heightPixels}")
                        .put("modelName", "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"),
                )
                .put(
                    "appInfo",
                    JSONObject()
                        .put("playerEngine", appSettings.optString("playerMode", "internal"))
                        .put("skin", appSettings.optString("skin", "default"))
                        .put("language", appSettings.optString("language", "ru"))
                        .put("sourcesCount", srcArr.length()),
                )
                .put("comment", userMessage.take(500))
                .put("logs", logs)
                .toString()

            val gwKey = edgeCfg.optString("gatewayKey", "sp4gw_9f3c7a2e5b1d8046").ifBlank { "sp4gw_9f3c7a2e5b1d8046" }
            val gwArr = edgeCfg.optJSONArray("gateways") ?: JSONArray()
            val urls = mutableListOf<String>()
            for (i in 0 until gwArr.length()) {
                val gw = gwArr.optJSONObject(i) ?: continue
                if (!gw.optBoolean("enabled", true)) continue
                val u = gw.optString("url", "").trim().trimEnd('/')
                if (u.startsWith("http")) urls.add(u)
            }
            // Prefer non-workers gateways first (Vercel/Netlify often reachable when workers.dev is throttled)
            val ordered = urls.sortedBy { if (it.contains("workers.dev", ignoreCase = true)) 1 else 0 }
                .ifEmpty {
                    listOf(
                        "https://sp-edge-gw-se.vercel.app",
                        "https://sp-edge-gw-uk.vercel.app",
                        "https://sp-edge-gw-de.vercel.app",
                        "https://sp-edge-gw-nf.netlify.app",
                        "https://sp-edge-gw1.sp-edge-net.workers.dev",
                        "https://sp-edge-gw2.sp-edge-net.workers.dev",
                    )
                }

            val result = withContext(Dispatchers.IO) {
                var lastErr = "no gateways"
                for (base in ordered) {
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL("$base/report").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 6000
                            readTimeout = 8000
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json; charset=utf-8")
                            setRequestProperty("X-SP-Gateway-Key", gwKey)
                        }
                        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                            w.write(payload)
                            w.flush()
                        }
                        val code = conn.responseCode
                        if (code in 200..299) {
                            return@withContext null
                        } else {
                            lastErr = "HTTP $code"
                        }
                    } catch (e: Throwable) {
                        lastErr = e.message ?: e.javaClass.simpleName
                    } finally {
                        conn?.disconnect()
                    }
                }
                lastErr
            }

            if (result == null) {
                Toast.makeText(activity, activity.getString(R.string.feedback_sent_ok), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(activity, activity.getString(R.string.feedback_sent_fail, result), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showTvChannelsDialog(
        activity: Activity,
        scope: CoroutineScope,
        onUpdated: () -> Unit,
    ) {
        val options = com.sergplayer.lite.tv.TvChannelManager.defaultChannelOptions(activity)
        val selected = com.sergplayer.lite.tv.TvChannelManager.getEnabledRowIds(activity).toMutableSet()
        val t = ThemeEngine.tokens

        FocusTrapDialog.showCustom(
            activity,
            activity.getString(R.string.tv_channels_title),
            widthDp = 560,
        ) { dlg, body ->
            body.addView(TextView(activity).apply {
                text = activity.getString(R.string.tv_channels_hint)
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, 0, 0, dp(activity, 10))
            })

            val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            var firstBtn: View? = null
            for (opt in options) {
                val btn = FocusTrapDialog.makeButton(activity, "").apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    fun refreshLabel() {
                        val on = opt.id in selected
                        text = if (on) "☑  ${opt.title}" else "☐  ${opt.title}"
                        setTextColor(if (on) t.accent else t.text)
                    }
                    refreshLabel()
                    setOnClickListener {
                        if (opt.id in selected) selected.remove(opt.id) else selected.add(opt.id)
                        com.sergplayer.lite.tv.TvChannelManager.setEnabledRowIds(activity, selected)
                        refreshLabel()
                    }
                }
                if (firstBtn == null) firstBtn = btn
                listCol.addView(
                    btn,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(activity, 6)
                    },
                )
            }
            val scroll = ScrollView(activity).apply {
                isVerticalScrollBarEnabled = true
                isFocusable = false
                addView(listCol)
            }
            body.addView(
                scroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 250)).apply {
                    bottomMargin = dp(activity, 12)
                },
            )

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val publishBtn = FocusTrapDialog.makeButton(
                activity,
                activity.getString(R.string.tv_channels_publish_now),
                primary = true,
            ).apply {
                setOnClickListener {
                    com.sergplayer.lite.tv.TvChannelManager.setEnabledRowIds(activity, selected)
                    dlg.dismiss()
                    scope.launch {
                        val count = withContext(Dispatchers.IO) {
                            com.sergplayer.lite.tv.TvChannelManager.syncNowBlocking(activity)
                        }
                        Toast.makeText(
                            activity,
                            if (count > 0) activity.getString(R.string.tv_channels_published, count)
                            else activity.getString(R.string.tv_channels_cleared),
                            Toast.LENGTH_LONG,
                        ).show()
                        onUpdated()
                    }
                }
            }
            val closeBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_close)).apply {
                setOnClickListener {
                    dlg.dismiss()
                    com.sergplayer.lite.tv.TvChannelManager.syncInBackground(activity)
                    onUpdated()
                }
            }
            btnRow.addView(publishBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(activity, 8) })
            btnRow.addView(closeBtn)
            body.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            firstBtn ?: publishBtn
        }
    }

    private fun showLicensesDialog(activity: Activity, scope: CoroutineScope) {
        val t = ThemeEngine.tokens
        FocusTrapDialog.showCustom(
            activity,
            activity.getString(R.string.settings_about_licenses),
            widthDp = 600,
        ) { dlg, body ->
            body.addView(TextView(activity).apply {
                text = activity.getString(R.string.settings_about_licenses_body, AppUpdater.currentVersionName(activity))
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(dp(activity, 2).toFloat(), 1f)
                setPadding(0, 0, 0, dp(activity, 14))
            })

            val btnNotice = FocusTrapDialog.makeButton(activity, activity.getString(R.string.license_btn_seedpipe_notice), primary = true).apply {
                setOnClickListener {
                    showAssetLicenseViewer(activity, scope, activity.getString(R.string.license_btn_seedpipe_notice), "licenses/SEEDPIPE_NOTICE.txt")
                }
            }
            val btnApache = FocusTrapDialog.makeButton(activity, activity.getString(R.string.license_btn_seedpipe_apache)).apply {
                setOnClickListener {
                    showAssetLicenseViewer(activity, scope, activity.getString(R.string.license_btn_seedpipe_apache), "licenses/SEEDPIPE_LICENSE.txt")
                }
            }
            val btnThirdParty = FocusTrapDialog.makeButton(activity, activity.getString(R.string.license_btn_seedpipe_third_party)).apply {
                setOnClickListener {
                    showAssetLicenseViewer(activity, scope, activity.getString(R.string.license_btn_seedpipe_third_party), "licenses/SEEDPIPE_THIRD_PARTY_LICENSES.txt")
                }
            }
            val btnClose = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_close)).apply {
                gravity = Gravity.CENTER
                setOnClickListener { dlg.dismiss() }
            }

            for (b in listOf(btnNotice, btnApache, btnThirdParty)) {
                body.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(activity, 8)
                })
            }
            body.addView(btnClose, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 4)
            })
            btnNotice
        }
    }

    private fun showAssetLicenseViewer(
        activity: Activity,
        scope: CoroutineScope,
        title: String,
        assetPath: String,
    ) {
        val t = ThemeEngine.tokens
        scope.launch {
            val pages = withContext(Dispatchers.IO) {
                val raw = try {
                    activity.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
                } catch (e: Throwable) {
                    "Failed to load $assetPath: ${e.message}"
                }
                val chunkSize = 12_000
                if (raw.length <= chunkSize) {
                    listOf(raw)
                } else {
                    val out = mutableListOf<String>()
                    var start = 0
                    while (start < raw.length) {
                        var end = (start + chunkSize).coerceAtMost(raw.length)
                        if (end < raw.length) {
                            val nl = raw.lastIndexOf('\n', end)
                            if (nl > start + 2000) end = nl + 1
                        }
                        out.add(raw.substring(start, end))
                        start = end
                    }
                    out
                }
            }
            if (activity.isFinishing) return@launch

            var pageIdx = 0
            FocusTrapDialog.showCustom(activity, title, widthDp = 660) { dlg, body ->
                val textTv = TextView(activity).apply {
                    text = pages[0]
                    setTextColor(t.text2)
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setLineSpacing(dp(activity, 2).toFloat(), 1f)
                }
                val scroll = android.widget.ScrollView(activity).apply {
                    isVerticalScrollBarEnabled = true
                    isFocusable = false
                    background = ThemeEngine.panelDrawable(activity, elevated = false)
                    setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                    addView(textTv)
                }
                val maxTextH = (activity.resources.displayMetrics.heightPixels * 0.46f).toInt().coerceAtLeast(dp(activity, 220))
                body.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxTextH).apply {
                    bottomMargin = dp(activity, 10)
                })

                val navRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val pageInfoTv = TextView(activity).apply {
                    setTextColor(t.text)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                }
                lateinit var btnPrev: android.widget.Button
                lateinit var btnNext: android.widget.Button
                fun renderPage() {
                    textTv.text = pages[pageIdx]
                    scroll.scrollTo(0, 0)
                    pageInfoTv.text = activity.getString(R.string.license_page_info, pageIdx + 1, pages.size)
                    btnPrev.isEnabled = pageIdx > 0
                    btnPrev.alpha = if (pageIdx > 0) 1f else 0.45f
                    btnNext.isEnabled = pageIdx < pages.lastIndex
                    btnNext.alpha = if (pageIdx < pages.lastIndex) 1f else 0.45f
                }

                btnPrev = FocusTrapDialog.makeButton(activity, activity.getString(R.string.license_page_prev)).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        if (pageIdx > 0) {
                            pageIdx--
                            renderPage()
                        }
                    }
                }
                btnNext = FocusTrapDialog.makeButton(activity, activity.getString(R.string.license_page_next)).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        if (pageIdx < pages.lastIndex) {
                            pageIdx++
                            renderPage()
                        }
                    }
                }
                val btnClose = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_close), primary = true).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener { dlg.dismiss() }
                }

                if (pages.size > 1) {
                    navRow.addView(btnPrev, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(activity, 8) })
                    navRow.addView(pageInfoTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    navRow.addView(btnNext, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(activity, 8); marginEnd = dp(activity, 12) })
                } else {
                    navRow.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
                }
                navRow.addView(btnClose, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                body.addView(navRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                renderPage()
                btnClose
            }
        }
    }

    private fun dp(activity: Activity, v: Int): Int = FocusTrapDialog.dp(activity, v)
}
