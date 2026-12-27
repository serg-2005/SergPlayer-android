package com.sergplayer.lite.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Full WebOS-parity port of `aSergPlayer4/app/src/ui/screens/Sources.tsx` + `SourceCard.tsx`:
 *  - Grid (`Плитка`) / Row (`Строка`) view switcher persisted via `UiScaleHelper.sourcesView`.
 *  - Uniform-size scale buttons (`-`/`+` for tile scale and `A−`/`A+` for font scale).
 *  - Pinned Favorite Folders (`Избранное: Плейлисты`, `Избранное: Каталоги`) with ★ badge & live counts.
 *  - Source cards in Grid mode (cover + type badge + ★ default star + title) and Row mode
 *    (icon + name + metadata chips + inline Default / Edit-or-Settings / Delete action buttons).
 *  - Trailing `+ Добавить источник` card + toolbar `+ Добавить источник`, `С телефона`, `Модули`.
 *  - Default focus ALWAYS lands on the first content card (never on menu/toolbar buttons).
 */
object SourcesParsersView {

    private sealed class GridEntry {
        data class FavFolder(val category: String, val label: String, val count: Int) : GridEntry()
        data class SourceItem(
            val raw: JSONObject,
            val id: String,
            val name: String,
            val url: String,
            val type: String,
            val typeBadge: String,
            val builtin: Boolean,
            val enabled: Boolean,
            val isDefault: Boolean,
            val parserObj: JSONObject?,
        ) : GridEntry()
        object AddCard : GridEntry()
    }

    fun build(
        activity: Activity,
        scope: CoroutineScope,
        onOpenSource: (url: String, name: String, sourceType: String) -> Unit = { _, _, _ -> },
        onOpenFavorites: (category: String) -> Unit = {},
        onRequestTopMenu: () -> Unit = {},
        onSourcesChanged: () -> Unit,
    ): View {
        val t = ThemeEngine.tokens
        var viewMode = UiScaleHelper.getSourcesView(activity) // "grid" | "list"
        var tileScale = UiScaleHelper.getSourcesTileScale(activity)
        var fontScale = 100

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 12))
        }

        var contentRv: RecyclerView? = null
        val upToTopMenu = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    onRequestTopMenu()
                    return@OnKeyListener true
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    val rv = contentRv
                    if (rv != null && (rv.adapter?.itemCount ?: 0) > 0) {
                        UiIcons.focusRecyclerItemWhenReady(rv, 0)
                        return@OnKeyListener true
                    }
                }
            }
            false
        }

        // ── Toolbar ─────────────────────────────────────────────────
        val toolbar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 10))
        }

        val btnAdd = UiIcons.makeToolbarButton(
            activity,
            label = activity.getString(R.string.sources_add),
            iconRes = R.drawable.ic_ui_plus,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            primary = true,
        )
        val btnPhone = UiIcons.makeToolbarButton(
            activity,
            label = activity.getString(R.string.sources_from_phone),
            iconRes = R.drawable.ic_ui_phone,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
        )
        val btnModules = UiIcons.makeToolbarButton(
            activity,
            label = activity.getString(R.string.sources_manage_modules),
            iconRes = R.drawable.ic_ui_settings,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
        )

        val fontGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val fontTitleTv = TextView(activity).apply {
            text = activity.getString(R.string.home_text)
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, dp(activity, 6), 0)
        }
        val fontValTv = TextView(activity).apply {
            text = "$fontScale%"
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            minimumWidth = dp(activity, 42)
            setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
        }
        val btnFontDec = UiIcons.makeScaleStepButton(
            activity,
            label = activity.getString(R.string.common_font_dec),
            widthDp = 40,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            textSizeSp = 12f,
        )
        val btnFontInc = UiIcons.makeScaleStepButton(
            activity,
            label = activity.getString(R.string.common_font_inc),
            widthDp = 40,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            textSizeSp = 12f,
        )
        fontGroup.addView(fontTitleTv)
        fontGroup.addView(btnFontDec)
        fontGroup.addView(fontValTv)
        fontGroup.addView(btnFontInc)

        val tileGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tileTitleTv = TextView(activity).apply {
            text = activity.getString(R.string.portal_tiles_label)
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, dp(activity, 6), 0)
        }
        val tileValTv = TextView(activity).apply {
            text = "$tileScale%"
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            minimumWidth = dp(activity, 42)
            setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
        }
        val btnTileDec = UiIcons.makeScaleStepButton(
            activity,
            iconRes = R.drawable.ic_ui_minus,
            widthDp = 40,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            iconSizeDp = 15,
            contentDesc = "-",
        )
        val btnTileInc = UiIcons.makeScaleStepButton(
            activity,
            iconRes = R.drawable.ic_ui_plus,
            widthDp = 40,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            iconSizeDp = 15,
            contentDesc = "+",
        )
        tileGroup.addView(tileTitleTv)
        tileGroup.addView(btnTileDec)
        tileGroup.addView(tileValTv)
        tileGroup.addView(btnTileInc)

        val btnSwitchView = UiIcons.makeToolbarButton(
            activity,
            label = if (viewMode == "grid") activity.getString(R.string.common_mode_row) else activity.getString(R.string.common_mode_grid),
            iconRes = if (viewMode == "grid") R.drawable.ic_ui_list else R.drawable.ic_ui_grid,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
        )

        for (b in listOf(btnAdd, btnPhone, btnModules)) {
            b.setOnKeyListener { v, kc, ev ->
                if (ev.action == KeyEvent.ACTION_DOWN && kc == KeyEvent.KEYCODE_DPAD_LEFT && v === btnAdd) return@setOnKeyListener true
                upToTopMenu.onKey(v, kc, ev)
            }
            toolbar.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, UiIcons.HEIGHT_ROW1_DP)).apply {
                marginEnd = dp(activity, 6)
            })
        }
        toolbar.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        for (b in listOf(btnFontDec, btnFontInc, btnTileDec, btnTileInc)) {
            b.setOnKeyListener(upToTopMenu)
        }
        btnSwitchView.setOnKeyListener { v, kc, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN && kc == KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener true
            upToTopMenu.onKey(v, kc, ev)
        }
        toolbar.addView(fontGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(activity, 10)
        })
        toolbar.addView(tileGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(activity, 8)
        })
        toolbar.addView(btnSwitchView)
        root.addView(toolbar)

        val bodyHost = FrameLayout(activity)
        root.addView(bodyHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        var entries: List<GridEntry> = emptyList()
        var allSourcesRaw: List<JSONObject> = emptyList()
        var allParsersRaw: List<JSONObject> = emptyList()

        lateinit var reloadData: (focusFirstCard: Boolean) -> Unit
        lateinit var renderContent: (focusIdx: Int?) -> Unit

        fun syncToolbarState() {
            fontValTv.text = "$fontScale%"
            tileValTv.text = "$tileScale%"
            btnFontDec.alpha = if (fontScale <= 75) 0.45f else 1f
            btnFontInc.alpha = if (fontScale >= 175) 0.45f else 1f
            btnTileDec.alpha = if (tileScale <= 50) 0.45f else 1f
            btnTileInc.alpha = if (tileScale >= 150) 0.45f else 1f
            tileGroup.visibility = if (viewMode == "grid") View.VISIBLE else View.GONE
            UiIcons.setButtonLabelAndIcon(
                btnSwitchView,
                if (viewMode == "grid") activity.getString(R.string.common_mode_row) else activity.getString(R.string.common_mode_grid),
                if (viewMode == "grid") R.drawable.ic_ui_list else R.drawable.ic_ui_grid,
            )
        }

        fun persistFontScale() {
            scope.launch {
                val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
                s.put("catalogFontScale", fontScale)
                CoreBridge.call("settings.save", s)
                onSourcesChanged()
            }
        }

        fun openPlaylistEditor(existing: JSONObject?) {
            val isEdit = existing != null
            val initName = existing?.optString("name", "") ?: ""
            val initUrl = existing?.optString("url", "") ?: ""
            var selType = existing?.optString("type", "m3u") ?: "m3u"
            val initEpg = existing?.optString("epgUrl", "") ?: ""
            val initUser = existing?.optString("username", "") ?: ""
            val initPass = existing?.optString("password", "") ?: ""

            FocusTrapDialog.showCustom(
                activity,
                activity.getString(if (isEdit) R.string.sources_edit else R.string.sources_add_playlist),
                580,
            ) { dlg, body ->
                fun makeField(label: String, value: String, hint: String = "", isPassword: Boolean = false): EditText {
                    body.addView(TextView(activity).apply {
                        text = label
                        setTextColor(t.text3)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(0, dp(activity, 4), 0, dp(activity, 2))
                    })
                    return EditText(activity).apply {
                        setText(value)
                        this.hint = hint
                        setTextColor(t.text)
                        setHintTextColor(t.text3)
                        typeface = ThemeEngine.typeface()
                        background = ThemeEngine.panelDrawable(activity)
                        setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                        inputType = if (isPassword) {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        } else {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        }
                        isFocusable = true
                        isFocusableInTouchMode = true
                        body.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(activity, 6)
                        })
                    }
                }

                val typeRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(activity, 8))
                }
                val types = listOf("m3u" to "M3U", "fxml" to "FXML", "json" to "JSON", "xtream" to activity.getString(R.string.sources_type_xtream))
                val typeBtns = mutableListOf<Pair<String, View>>()
                val xtreamBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

                fun syncTypes() {
                    typeBtns.forEach { (tv, btn) ->
                        btn.isSelected = (tv == selType)
                        (btn as? TextView)?.setTextColor(ThemeEngine.focusedTextColor(btn.hasFocus(), btn.isSelected))
                    }
                    xtreamBox.visibility = if (selType == "xtream") View.VISIBLE else View.GONE
                }
                for ((tv, tl) in types) {
                    val b = FocusTrapDialog.makeChipButton(activity, tl, selected = (tv == selType)).apply {
                        setOnClickListener { selType = tv; syncTypes() }
                    }
                    typeBtns.add(tv to b)
                    typeRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 6)
                    })
                }
                body.addView(typeRow)

                val nameEt = makeField(activity.getString(R.string.sources_name_label), initName, "My IPTV")
                val urlEt = makeField(activity.getString(R.string.sources_url_label), initUrl, "https://example.com/playlist.m3u")

                xtreamBox.addView(TextView(activity).apply {
                    text = activity.getString(R.string.sources_username)
                    setTextColor(t.text3)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                })
                val userEt = EditText(activity).apply {
                    setText(initUser); setTextColor(t.text); background = ThemeEngine.panelDrawable(activity)
                    setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    isFocusable = true; isFocusableInTouchMode = true
                }
                xtreamBox.addView(userEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 6) })
                xtreamBox.addView(TextView(activity).apply {
                    text = activity.getString(R.string.sources_password)
                    setTextColor(t.text3)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                })
                val passEt = EditText(activity).apply {
                    setText(initPass); setTextColor(t.text); background = ThemeEngine.panelDrawable(activity)
                    setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    isFocusable = true; isFocusableInTouchMode = true
                }
                xtreamBox.addView(passEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 6) })
                body.addView(xtreamBox)
                syncTypes()

                val epgEt = makeField(activity.getString(R.string.sources_epg_url), initEpg, "http://epg.example/epg.xml.gz")

                val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val testBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.sources_test)).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        val u = urlEt.text.toString().trim()
                        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) {
                            Toast.makeText(activity, activity.getString(R.string.sources_url_invalid), Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        scope.launch {
                            val r = CoreBridge.call(
                                "sources.test",
                                JSONObject().put("url", u).put("type", selType)
                                    .put("username", userEt.text.toString().trim())
                                    .put("password", passEt.text.toString().trim()),
                            )
                            val d = CoreBridge.optDataObject(r)
                            val msg = if (d.optBoolean("ok")) {
                                activity.getString(R.string.sources_test_ok, d.optInt("count", 0), d.optLong("latencyMs", 0))
                            } else {
                                activity.getString(R.string.sources_test_fail, d.optString("error", r.optString("error")))
                            }
                            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                val saveBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_save), primary = true).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        val u = urlEt.text.toString().trim()
                        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) {
                            Toast.makeText(activity, activity.getString(R.string.sources_url_invalid), Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        val n = nameEt.text.toString().trim().ifBlank { "Playlist" }
                        val payload = JSONObject()
                            .put("name", n)
                            .put("url", u)
                            .put("type", selType)
                            .put("epgUrl", epgEt.text.toString().trim())
                            .put("username", userEt.text.toString().trim())
                            .put("password", passEt.text.toString().trim())
                        if (isEdit) payload.put("id", existing!!.optString("id"))
                        dlg.dismiss()
                        scope.launch {
                            val r = CoreBridge.call(if (isEdit) "sources.update" else "sources.add", payload)
                            Toast.makeText(
                                activity,
                                if (r.optBoolean("ok")) activity.getString(R.string.common_ok) else r.optString("error"),
                                Toast.LENGTH_SHORT,
                            ).show()
                            onSourcesChanged()
                            reloadData(false)
                        }
                    }
                }
                val cancelBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_cancel)).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener { dlg.dismiss() }
                }
                btnRow.addView(testBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(activity, 6) })
                btnRow.addView(saveBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(activity, 6) })
                btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                body.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(activity, 8) })
                nameEt
            }
        }

        fun openAddParserDialog() {
            FocusTrapDialog.showSelect(
                activity,
                activity.getString(R.string.sources_add_parser),
                listOf(
                    FocusTrapDialog.Option("local", activity.getString(R.string.sources_parser_local_file)),
                    FocusTrapDialog.Option("url", "${activity.getString(R.string.sources_url_label)} (.js / .zip / .json)"),
                    FocusTrapDialog.Option("code", "JS / JSON"),
                ),
            ) { pick ->
                when (pick.value) {
                    "local" -> {
                        val ma = activity as? MainActivity
                        if (ma == null) {
                            Toast.makeText(activity, activity.getString(R.string.sources_file_picker_unavailable), Toast.LENGTH_LONG).show()
                            return@showSelect
                        }
                        ma.launchParserFilePicker { uri ->
                            scope.launch {
                                val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    var tmpFile: java.io.File? = null
                                    try {
                                        var displayName = "parser.zip"
                                        activity.contentResolver.query(
                                            uri,
                                            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                                            null,
                                            null,
                                            null,
                                        )?.use { c ->
                                            if (c.moveToFirst()) {
                                                val dn = c.getString(0)
                                                if (!dn.isNullOrBlank()) displayName = dn
                                            }
                                        }
                                        val safeExt = displayName.substringAfterLast('.', "zip").take(8)
                                        tmpFile = java.io.File(activity.cacheDir, "picked_parser_${System.currentTimeMillis()}.$safeExt")
                                        activity.contentResolver.openInputStream(uri)?.use { input ->
                                            tmpFile!!.outputStream().use { output -> input.copyTo(output) }
                                        } ?: return@withContext JSONObject().put("ok", false).put("error", "Cannot open stream")
                                        CoreBridge.callSync(
                                            "parsers.installLocal",
                                            JSONObject()
                                                .put("path", tmpFile!!.absolutePath)
                                                .put("fileName", displayName),
                                        )
                                    } catch (e: Throwable) {
                                        JSONObject().put("ok", false).put(
                                            "error",
                                            activity.getString(R.string.sources_file_read_error, e.message ?: e.javaClass.simpleName),
                                        )
                                    } finally {
                                        runCatching { tmpFile?.delete() }
                                    }
                                }
                                Toast.makeText(
                                    activity,
                                    if (res.optBoolean("ok")) activity.getString(R.string.sources_installed_ok) else res.optString("error"),
                                    Toast.LENGTH_LONG,
                                ).show()
                                if (res.optBoolean("ok")) {
                                    onSourcesChanged()
                                    reloadData(false)
                                }
                            }
                        }
                    }
                    "url" -> {
                        FocusTrapDialog.showInput(activity, activity.getString(R.string.sources_url_label), "", "https://example.com/parser.zip") { url ->
                            val clean = url.trim()
                            if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) {
                                Toast.makeText(activity, activity.getString(R.string.sources_url_invalid), Toast.LENGTH_SHORT).show()
                                return@showInput
                            }
                            scope.launch {
                                val r = CoreBridge.call("parsers.installUrl", JSONObject().put("url", clean))
                                Toast.makeText(
                                    activity,
                                    if (r.optBoolean("ok")) activity.getString(R.string.sources_installed_ok) else r.optString("error"),
                                    Toast.LENGTH_LONG,
                                ).show()
                                onSourcesChanged()
                                reloadData(false)
                            }
                        }
                    }
                    else -> {
                        FocusTrapDialog.showInput(activity, activity.getString(R.string.sources_parser_hint), "", multiline = true) { code ->
                            scope.launch {
                                val r = CoreBridge.call("parsers.installCode", JSONObject().put("code", code))
                                Toast.makeText(
                                    activity,
                                    if (r.optBoolean("ok")) activity.getString(R.string.sources_installed_ok) else r.optString("error"),
                                    Toast.LENGTH_LONG,
                                ).show()
                                onSourcesChanged()
                                reloadData(false)
                            }
                        }
                    }
                }
            }
        }

        fun openAddSourceChoice() {
            FocusTrapDialog.showSelect(
                activity,
                activity.getString(R.string.sources_add),
                listOf(
                    FocusTrapDialog.Option("playlist", activity.getString(R.string.sources_add_playlist)),
                    FocusTrapDialog.Option("parser", activity.getString(R.string.sources_add_parser)),
                    FocusTrapDialog.Option("phone", activity.getString(R.string.sources_from_phone)),
                ),
            ) { pick ->
                when (pick.value) {
                    "playlist" -> openPlaylistEditor(null)
                    "parser" -> openAddParserDialog()
                    "phone" -> btnPhone.performClick()
                }
            }
        }

        fun openModulesManager() {
            scope.launch {
                val parsersArr = CoreBridge.optDataArray(CoreBridge.call("parsers.list"))
                val pList = (0 until parsersArr.length()).mapNotNull { parsersArr.optJSONObject(it) }
                val sourcesArr = CoreBridge.optDataArray(CoreBridge.call("sources.list"))
                val sList = (0 until sourcesArr.length()).mapNotNull { sourcesArr.optJSONObject(it) }

                val opts = mutableListOf<FocusTrapDialog.Option>()
                sList.forEach { s ->
                    val en = s.optBoolean("enabled", true)
                    val mark = if (en) "✓" else "✕"
                    opts.add(FocusTrapDialog.Option("src:${s.optString("id")}", "$mark  ${s.optString("name")} (${activity.getString(R.string.rail_sources)})"))
                }
                pList.forEach { p ->
                    val en = p.optBoolean("enabled", true)
                    val mark = if (en) "✓" else "✕"
                    opts.add(FocusTrapDialog.Option("prs:${p.optString("id")}", "$mark  ${p.optString("name")} v${p.optString("version")}"))
                }
                if (opts.isEmpty()) return@launch
                FocusTrapDialog.showSelect(activity, activity.getString(R.string.sources_manage_modules), opts) { picked ->
                    if (picked.value.startsWith("src:")) {
                        val sid = picked.value.removePrefix("src:")
                        val s = sList.firstOrNull { it.optString("id") == sid } ?: return@showSelect
                        val en = s.optBoolean("enabled", true)
                        scope.launch {
                            CoreBridge.call("sources.setEnabled", JSONObject().put("id", sid).put("enabled", !en))
                            onSourcesChanged()
                            reloadData(false)
                            openModulesManager()
                        }
                    } else {
                        val pid = picked.value.removePrefix("prs:")
                        val p = pList.firstOrNull { it.optString("id") == pid } ?: return@showSelect
                        val en = p.optBoolean("enabled", true)
                        val builtin = p.optBoolean("builtin", false)
                        val subOpts = mutableListOf(
                            FocusTrapDialog.Option("settings", activity.getString(R.string.sources_module_settings)),
                            FocusTrapDialog.Option("toggle", if (en) activity.getString(R.string.common_off) else activity.getString(R.string.common_on)),
                        )
                        if (!builtin) subOpts.add(FocusTrapDialog.Option("delete", activity.getString(R.string.common_delete)))
                        FocusTrapDialog.showSelect(activity, p.optString("name"), subOpts) { sub ->
                            when (sub.value) {
                                "settings" -> openModuleSettings(activity, scope, pid, p.optString("name"), p.optString("manifestJson", "{}"))
                                "toggle" -> scope.launch {
                                    CoreBridge.call("parsers.setEnabled", JSONObject().put("id", pid).put("enabled", !en))
                                    onSourcesChanged()
                                    reloadData(false)
                                }
                                "delete" -> scope.launch {
                                    CoreBridge.call("parsers.delete", JSONObject().put("id", pid))
                                    onSourcesChanged()
                                    reloadData(false)
                                }
                            }
                        }
                    }
                }
            }
        }

        fun toggleDefaultSource(src: GridEntry.SourceItem) {
            scope.launch {
                val st = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
                st.put("defaultSourceId", if (src.isDefault) "" else src.id)
                CoreBridge.call("settings.save", st)
                onSourcesChanged()
                reloadData(false)
            }
        }

        fun confirmDeleteSource(src: GridEntry.SourceItem) {
            FocusTrapDialog.showConfirm(
                activity,
                activity.getString(R.string.common_delete),
                activity.getString(R.string.sources_delete_confirm, src.name),
                activity.getString(R.string.common_delete),
                activity.getString(R.string.common_cancel),
                onPositive = {
                    scope.launch {
                        CoreBridge.call("sources.delete", JSONObject().put("id", src.id))
                        onSourcesChanged()
                        reloadData(true)
                    }
                },
            )
        }

        fun showSourceContextMenu(src: GridEntry.SourceItem) {
            val idxInSources = allSourcesRaw.indexOfFirst { it.optString("id") == src.id }
            val opts = mutableListOf(
                FocusTrapDialog.Option("open", activity.getString(R.string.sources_open)),
                FocusTrapDialog.Option(
                    "default",
                    activity.getString(if (src.isDefault) R.string.sources_clear_default else R.string.sources_set_default),
                ),
            )
            if (src.parserObj != null && hasModuleSettings(src.parserObj)) {
                opts.add(FocusTrapDialog.Option("mod_settings", activity.getString(R.string.sources_module_settings)))
            }
            if (!src.builtin) {
                opts.add(FocusTrapDialog.Option("edit", activity.getString(R.string.sources_edit)))
                opts.add(FocusTrapDialog.Option("test", activity.getString(R.string.sources_test)))
            }
            if (idxInSources > 0) opts.add(FocusTrapDialog.Option("up", activity.getString(R.string.sources_move_up)))
            if (idxInSources >= 0 && idxInSources < allSourcesRaw.lastIndex) opts.add(FocusTrapDialog.Option("down", activity.getString(R.string.sources_move_down)))
            opts.add(FocusTrapDialog.Option("toggle", if (src.enabled) activity.getString(R.string.common_off) else activity.getString(R.string.common_on)))
            if (!src.builtin) opts.add(FocusTrapDialog.Option("delete", activity.getString(R.string.common_delete)))

            FocusTrapDialog.showSelect(activity, src.name, opts) { pick ->
                when (pick.value) {
                    "open" -> onOpenSource(src.url, src.name, src.type)
                    "default" -> toggleDefaultSource(src)
                    "mod_settings" -> src.parserObj?.let { p ->
                        openModuleSettings(activity, scope, p.optString("id"), p.optString("name"), p.optString("manifestJson", "{}"))
                    }
                    "edit" -> openPlaylistEditor(src.raw)
                    "test" -> scope.launch {
                        val r = CoreBridge.call(
                            "sources.test",
                            JSONObject().put("url", src.url).put("type", src.type)
                                .put("username", src.raw.optString("username", ""))
                                .put("password", src.raw.optString("password", "")),
                        )
                        val d = CoreBridge.optDataObject(r)
                        val msg = if (d.optBoolean("ok")) {
                            activity.getString(R.string.sources_test_ok, d.optInt("count", 0), d.optLong("latencyMs", 0))
                        } else {
                            activity.getString(R.string.sources_test_fail, d.optString("error", r.optString("error")))
                        }
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                    }
                    "up", "down" -> scope.launch {
                        val ids = allSourcesRaw.map { it.optString("id") }.toMutableList()
                        val swap = if (pick.value == "up") idxInSources - 1 else idxInSources + 1
                        if (idxInSources in ids.indices && swap in ids.indices) {
                            val tmp = ids[swap]; ids[swap] = ids[idxInSources]; ids[idxInSources] = tmp
                            CoreBridge.call("sources.reorder", JSONObject().put("ids", JSONArray(ids)))
                            onSourcesChanged()
                            reloadData(false)
                        }
                    }
                    "toggle" -> scope.launch {
                        CoreBridge.call("sources.setEnabled", JSONObject().put("id", src.id).put("enabled", !src.enabled))
                        onSourcesChanged()
                        reloadData(false)
                    }
                    "delete" -> confirmDeleteSource(src)
                }
            }
        }

        fun computeGridCols(): Int {
            val dm = activity.resources.displayMetrics
            val availDp = (dm.widthPixels / dm.density - 36f).coerceAtLeast(360f)
            val cardDp = (195f * (tileScale / 100f)).coerceIn(120f, 310f)
            return (availDp / (cardDp + 10f)).toInt().coerceIn(2, 6)
        }

        renderContent = { focusIdx ->
            syncToolbarState()
            bodyHost.removeAllViews()
            contentRv = null

            if (viewMode == "grid") {
                val cols = computeGridCols()
                val rv = RecyclerView(activity).apply {
                    itemAnimator = null
                    clipToPadding = false
                    setPadding(dp(activity, 2), dp(activity, 4), dp(activity, 2), dp(activity, 12))
                    layoutManager = GridLayoutManager(activity, cols)
                    adapter = SourcesGridAdapter(
                        activity = activity,
                        entries = entries,
                        cols = cols,
                        tileScale = tileScale,
                        fontScale = fontScale,
                        onFocusTopUp = { btnAdd.requestFocus() },
                        onOpenFav = { cat -> onOpenFavorites(cat) },
                        onOpenSource = { s -> onOpenSource(s.url, s.name, s.type) },
                        onContextSource = { s -> showSourceContextMenu(s) },
                        onAddSource = { openAddSourceChoice() },
                    )
                }
                contentRv = rv
                bodyHost.addView(rv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                if (focusIdx != null && entries.isNotEmpty()) {
                    UiIcons.focusRecyclerItemWhenReady(rv, focusIdx.coerceIn(0, entries.lastIndex))
                }
            } else {
                val rv = RecyclerView(activity).apply {
                    itemAnimator = null
                    clipToPadding = false
                    setPadding(dp(activity, 2), dp(activity, 4), dp(activity, 2), dp(activity, 12))
                    layoutManager = LinearLayoutManager(activity)
                    adapter = SourcesRowAdapter(
                        activity = activity,
                        entries = entries,
                        fontScale = fontScale,
                        onFocusTopUp = { btnAdd.requestFocus() },
                        onOpenFav = { cat -> onOpenFavorites(cat) },
                        onOpenSource = { s -> onOpenSource(s.url, s.name, s.type) },
                        onContextSource = { s -> showSourceContextMenu(s) },
                        onToggleDefault = { s -> toggleDefaultSource(s) },
                        onEditOrSettings = { s ->
                            if (!s.builtin) openPlaylistEditor(s.raw)
                            else if (s.parserObj != null && hasModuleSettings(s.parserObj)) {
                                openModuleSettings(activity, scope, s.parserObj.optString("id"), s.parserObj.optString("name"), s.parserObj.optString("manifestJson", "{}"))
                            } else {
                                showSourceContextMenu(s)
                            }
                        },
                        onDeleteSource = { s -> confirmDeleteSource(s) },
                        onAddSource = { openAddSourceChoice() },
                    )
                }
                contentRv = rv
                bodyHost.addView(rv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                if (focusIdx != null && entries.isNotEmpty()) {
                    UiIcons.focusRecyclerItemWhenReady(rv, focusIdx.coerceIn(0, entries.lastIndex))
                }
            }
        }

        reloadData = { focusFirstCard ->
            scope.launch {
                val settings = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
                fontScale = settings.optInt("catalogFontScale", 100).coerceIn(75, 175)
                val defaultSrcId = settings.optString("defaultSourceId", "")

                val favArr = CoreBridge.optDataArray(CoreBridge.call("favorites.list"))
                var favPlCount = 0
                var favPrsCount = 0
                for (i in 0 until favArr.length()) {
                    val itObj = favArr.optJSONObject(i)?.optJSONObject("item") ?: continue
                    val kind = itObj.optString("kind", "")
                    val id = itObj.optString("id", "")
                    if (kind == "live" || id.startsWith("m3u:") || id.startsWith("xtream:")) favPlCount++ else favPrsCount++
                }

                val parsersArr = CoreBridge.optDataArray(CoreBridge.call("parsers.list"))
                allParsersRaw = (0 until parsersArr.length()).mapNotNull { parsersArr.optJSONObject(it) }

                val sourcesArr = CoreBridge.optDataArray(CoreBridge.call("sources.list"))
                allSourcesRaw = (0 until sourcesArr.length()).mapNotNull { sourcesArr.optJSONObject(it) }

                val list = mutableListOf<GridEntry>()
                list.add(GridEntry.FavFolder("playlists", activity.getString(R.string.sources_fav_playlists), favPlCount))
                list.add(GridEntry.FavFolder("parsers", activity.getString(R.string.sources_fav_parsers), favPrsCount))

                for (s in allSourcesRaw) {
                    if (!s.optBoolean("enabled", true)) continue
                    val id = s.optString("id")
                    val name = s.optString("name")
                    val url = s.optString("url")
                    val sType = s.optString("type", "auto")
                    val builtin = s.optBoolean("builtin", false)
                    val matchedParser = matchParserForSource(url, id, allParsersRaw)
                    val badge = when {
                        sType.equals("m3u", true) || url.startsWith("freetv://", true) -> "IPTV / M3U"
                        sType.equals("xtream", true) -> "XTREAM"
                        sType.equals("fxml", true) -> "FXML"
                        sType.equals("json", true) -> "JSON"
                        matchedParser != null -> matchedParser.optString("format", "CATALOG").uppercase(Locale.US)
                        else -> sType.uppercase(Locale.US)
                    }
                    list.add(
                        GridEntry.SourceItem(
                            raw = s,
                            id = id,
                            name = name,
                            url = url,
                            type = sType,
                            typeBadge = badge,
                            builtin = builtin,
                            enabled = true,
                            isDefault = (id == defaultSrcId),
                            parserObj = matchedParser,
                        ),
                    )
                }
                list.add(GridEntry.AddCard)
                entries = list

                // Default focus lands on first real source card (index 2) if present, else first card (index 0)
                val defaultIdx = if (focusFirstCard) {
                    val firstSrc = entries.indexOfFirst { it is GridEntry.SourceItem }
                    if (firstSrc >= 0) firstSrc else 0
                } else null
                renderContent(defaultIdx)
            }
        }

        btnAdd.setOnClickListener { openAddSourceChoice() }
        btnPhone.setOnClickListener {
            scope.launch {
                val baseSourcesSig = CoreBridge.optDataArray(CoreBridge.call("sources.list")).toString()
                val baseParsersSig = CoreBridge.optDataArray(CoreBridge.call("parsers.list")).toString()
                val r = CoreBridge.call("phone.start")
                val url = CoreBridge.optDataObject(r).optString("url", "")
                if (url.isEmpty()) {
                    FocusTrapDialog.showMessage(
                        activity,
                        activity.getString(R.string.common_error),
                        r.optString("error", activity.getString(R.string.common_error)),
                    )
                    return@launch
                }

                var pollJob: kotlinx.coroutines.Job? = null
                val d = FocusTrapDialog.showCustom(
                    activity,
                    activity.getString(R.string.sources_from_phone),
                    widthDp = 620,
                ) { dlg, body ->
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(activity, 2), 0, dp(activity, 14))
                    }

                    // Left: crisp white QR Code card (webOS `.phone-qr` parity)
                    val qrCardSize = dp(activity, 184)
                    val qrInnerPx = dp(activity, 168)
                    val qrCard = FrameLayout(activity).apply {
                        background = GradientDrawable().apply {
                            setColor(Color.WHITE)
                            cornerRadius = dp(activity, 12).toFloat()
                        }
                        val pad = dp(activity, 8)
                        setPadding(pad, pad, pad, pad)
                    }
                    val qrBmp = QrCodeBitmap.generate(url, qrInnerPx)
                    val qrIv = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        if (qrBmp != null) setImageBitmap(qrBmp)
                    }
                    qrCard.addView(qrIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

                    // Right: instructions, 3 steps, URL badge, live waiting status, Wi-Fi note
                    val copyCol = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(activity, 18), 0, 0, 0)
                    }
                    copyCol.addView(TextView(activity).apply {
                        text = activity.getString(R.string.phone_qr_lead)
                        setTextColor(t.text)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        setPadding(0, 0, 0, dp(activity, 8))
                    })
                    for (stepRes in listOf(R.string.phone_qr_step1, R.string.phone_qr_step2, R.string.phone_qr_step3)) {
                        copyCol.addView(TextView(activity).apply {
                            text = activity.getString(stepRes)
                            setTextColor(t.text2)
                            typeface = ThemeEngine.typeface()
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            setPadding(0, dp(activity, 2), 0, dp(activity, 2))
                        })
                    }

                    val urlBadge = TextView(activity).apply {
                        text = url
                        setTextColor(t.accent)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        background = ThemeEngine.chipDrawable(activity, ThemeEngine.blendAlpha(t.accent, 0.16f), t.accent)
                        setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6))
                    }
                    copyCol.addView(urlBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(activity, 10)
                        bottomMargin = dp(activity, 8)
                    })

                    val statusRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val waitSpin = ProgressBar(activity).apply {
                        isIndeterminate = true
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            indeterminateTintList = ColorStateList.valueOf(t.accent)
                        }
                    }
                    val waitTv = TextView(activity).apply {
                        text = activity.getString(R.string.phone_qr_waiting)
                        setTextColor(t.text2)
                        typeface = ThemeEngine.typeface()
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setPadding(dp(activity, 8), 0, 0, 0)
                    }
                    statusRow.addView(waitSpin, LinearLayout.LayoutParams(dp(activity, 16), dp(activity, 16)))
                    statusRow.addView(waitTv)
                    copyCol.addView(statusRow)

                    copyCol.addView(TextView(activity).apply {
                        text = activity.getString(R.string.phone_qr_same_net)
                        setTextColor(t.text3)
                        typeface = ThemeEngine.typeface()
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setPadding(0, dp(activity, 6), 0, 0)
                    })

                    row.addView(qrCard, LinearLayout.LayoutParams(qrCardSize, qrCardSize))
                    row.addView(copyCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                    val closeBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_close), primary = true).apply {
                        gravity = Gravity.CENTER
                        setOnClickListener { dlg.dismiss() }
                    }
                    body.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                    var prevSrcSig = baseSourcesSig
                    var prevParSig = baseParsersSig
                    pollJob = scope.launch {
                        while (isActive && dlg.isShowing) {
                            delay(1200L)
                            if (!dlg.isShowing) break
                            val curSrcSig = CoreBridge.optDataArray(CoreBridge.call("sources.list")).toString()
                            val curParSig = CoreBridge.optDataArray(CoreBridge.call("parsers.list")).toString()
                            if (curSrcSig != prevSrcSig || curParSig != prevParSig) {
                                prevSrcSig = curSrcSig
                                prevParSig = curParSig
                                waitSpin.visibility = View.GONE
                                waitTv.text = activity.getString(R.string.phone_qr_added)
                                waitTv.setTextColor(t.ok)
                                waitTv.typeface = ThemeEngine.typeface(bold = true)
                                waitTv.setPadding(0, 0, 0, 0)
                                onSourcesChanged()
                                reloadData(false)
                            }
                        }
                    }

                    closeBtn
                }
                d.setOnDismissListener {
                    pollJob?.cancel()
                    scope.launch {
                        CoreBridge.call("phone.stop")
                        onSourcesChanged()
                        reloadData(false)
                    }
                }
            }
        }
        btnModules.setOnClickListener { openModulesManager() }

        btnFontDec.setOnClickListener {
            fontScale = (fontScale - 10).coerceIn(75, 175)
            persistFontScale()
            renderContent(null)
        }
        btnFontInc.setOnClickListener {
            fontScale = (fontScale + 10).coerceIn(75, 175)
            persistFontScale()
            renderContent(null)
        }
        btnTileDec.setOnClickListener {
            tileScale = (tileScale - 10).coerceIn(50, 150)
            UiScaleHelper.setSourcesTileScale(activity, tileScale)
            renderContent(null)
        }
        btnTileInc.setOnClickListener {
            tileScale = (tileScale + 10).coerceIn(50, 150)
            UiScaleHelper.setSourcesTileScale(activity, tileScale)
            renderContent(null)
        }
        btnSwitchView.setOnClickListener {
            viewMode = if (viewMode == "grid") "list" else "grid"
            UiScaleHelper.setSourcesView(activity, viewMode)
            val firstSrc = entries.indexOfFirst { it is GridEntry.SourceItem }.takeIf { it >= 0 } ?: 0
            renderContent(firstSrc)
        }

        reloadData(true)
        return root
    }

    private fun matchParserForSource(url: String, sourceId: String, parsers: List<JSONObject>): JSONObject? {
        val scheme = url.substringBefore("://", "").lowercase(Locale.US)
        return parsers.firstOrNull { p ->
            val pid = p.optString("id", "").lowercase(Locale.US)
            pid == sourceId.lowercase(Locale.US) ||
                (scheme.isNotEmpty() && scheme != "http" && scheme != "https" && (pid.contains(scheme) || scheme.contains(pid.substringAfterLast('.'))))
        }
    }

    private fun hasModuleSettings(parserObj: JSONObject): Boolean {
        val manifest = try { JSONObject(parserObj.optString("manifestJson", "{}")) } catch (_: Throwable) { JSONObject() }
        val arr = manifest.optJSONArray("settings") ?: return false
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optBoolean("hidden", false) == false) return true
        }
        return false
    }

    private fun iconForSource(type: String, url: String): Int = when {
        type.equals("m3u", true) || type.equals("xtream", true) || url.startsWith("freetv://", true) -> R.drawable.ic_ui_tv
        else -> R.drawable.ic_ui_layers
    }

    private fun hostSummary(url: String): String {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return url
        return try {
            URI(url).host ?: url
        } catch (_: Throwable) {
            url
        }
    }

    // ── Grid Adapter (`Плитка`) ─────────────────────────────────────────────
    private class SourcesGridAdapter(
        private val activity: Activity,
        private val entries: List<GridEntry>,
        private val cols: Int,
        private val tileScale: Int,
        private val fontScale: Int,
        private val onFocusTopUp: () -> Unit,
        private val onOpenFav: (String) -> Unit,
        private val onOpenSource: (GridEntry.SourceItem) -> Unit,
        private val onContextSource: (GridEntry.SourceItem) -> Unit,
        private val onAddSource: () -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val coverH = dp(activity, (108 * (tileScale / 100f)).toInt().coerceIn(74, 168))
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = ThemeEngine.cardSelector(activity)
                isFocusable = true
                isFocusableInTouchMode = false
                setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 10))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(activity, 5), dp(activity, 5), dp(activity, 5), dp(activity, 5))
                }
            }
            val cover = FrameLayout(activity).apply {
                id = ID_COVER
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(ThemeEngine.tokens.bg1, ThemeEngine.blendAlpha(ThemeEngine.tokens.accent, 0.24f)),
                ).apply {
                    cornerRadius = dp(activity, 8).toFloat()
                }
            }
            val centerIcon = ImageView(activity).apply {
                id = ID_ICON
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val badgeTv = TextView(activity).apply {
                id = ID_BADGE
                setTextColor(Color.WHITE)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#AA0F172A"))
                    cornerRadius = dp(activity, 4).toFloat()
                }
                setPadding(dp(activity, 6), dp(activity, 2), dp(activity, 6), dp(activity, 2))
            }
            val starIv = UiIcons.makeIconView(activity, R.drawable.ic_ui_star_filled, 15, Color.parseColor("#FFFFD166")).apply {
                id = ID_STAR
                visibility = View.GONE
            }
            val iconPx = dp(activity, 34)
            cover.addView(centerIcon, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
            cover.addView(badgeTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                marginStart = dp(activity, 6); bottomMargin = dp(activity, 6)
            })
            cover.addView(starIv, FrameLayout.LayoutParams(dp(activity, 18), dp(activity, 18), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(activity, 6); marginEnd = dp(activity, 6)
            })

            val titleTv = TextView(activity).apply {
                id = ID_TITLE
                setTextColor(ThemeEngine.tokens.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f * (fontScale / 100f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(activity, 2), dp(activity, 8), dp(activity, 2), 0)
            }
            val subTv = TextView(activity).apply {
                id = ID_SUB
                setTextColor(ThemeEngine.tokens.text3)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * (fontScale / 100f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(activity, 2), dp(activity, 1), dp(activity, 2), 0)
            }
            card.addView(cover, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, coverH))
            card.addView(titleTv)
            card.addView(subTv)
            return object : RecyclerView.ViewHolder(card) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val t = ThemeEngine.tokens
            val card = holder.itemView
            val iconIv = card.findViewById<ImageView>(ID_ICON)
            val badgeTv = card.findViewById<TextView>(ID_BADGE)
            val starIv = card.findViewById<ImageView>(ID_STAR)
            val titleTv = card.findViewById<TextView>(ID_TITLE)
            val subTv = card.findViewById<TextView>(ID_SUB)

            card.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP && position < cols) {
                        onFocusTopUp()
                        return@setOnKeyListener true
                    }
                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && position % cols == 0) {
                        return@setOnKeyListener true
                    }
                    if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && (position % cols == cols - 1 || position == entries.lastIndex)) {
                        return@setOnKeyListener true
                    }
                    if (keyCode == KeyEvent.KEYCODE_MENU) {
                        (entries[position] as? GridEntry.SourceItem)?.let { onContextSource(it); return@setOnKeyListener true }
                    }
                }
                false
            }

            when (val e = entries[position]) {
                is GridEntry.FavFolder -> {
                    iconIv.setImageResource(if (e.category == "playlists") R.drawable.ic_ui_tv else R.drawable.ic_ui_folder)
                    UiIcons.tintIcon(iconIv, Color.parseColor("#FFFFD166"))
                    badgeTv.text = e.count.toString()
                    badgeTv.visibility = View.VISIBLE
                    starIv.visibility = View.VISIBLE
                    titleTv.text = e.label
                    subTv.text = activity.getString(R.string.nav_favorites)
                    card.setOnClickListener { onOpenFav(e.category) }
                    card.setOnLongClickListener(null)
                }
                is GridEntry.SourceItem -> {
                    iconIv.setImageResource(iconForSource(e.type, e.url))
                    UiIcons.tintIcon(iconIv, t.accent)
                    badgeTv.text = e.typeBadge
                    badgeTv.visibility = if (e.typeBadge.isNotEmpty() && !e.typeBadge.equals("AUTO", true)) View.VISIBLE else View.GONE
                    starIv.visibility = if (e.isDefault) View.VISIBLE else View.GONE
                    titleTv.text = e.name
                    subTv.text = if (e.builtin) activity.getString(R.string.sources_builtin) else hostSummary(e.url)
                    card.setOnClickListener { onOpenSource(e) }
                    card.setOnLongClickListener { onContextSource(e); true }
                }
                GridEntry.AddCard -> {
                    iconIv.setImageResource(R.drawable.ic_ui_plus)
                    UiIcons.tintIcon(iconIv, t.accent)
                    badgeTv.visibility = View.GONE
                    starIv.visibility = View.GONE
                    titleTv.text = activity.getString(R.string.sources_add)
                    subTv.text = activity.getString(R.string.sources_add_types_sub)
                    card.setOnClickListener { onAddSource() }
                    card.setOnLongClickListener(null)
                }
            }
        }
    }

    // ── Row / List Adapter (`Строка`, 1:1 webOS `SourceCard list-mode`) ─────
    private class SourcesRowAdapter(
        private val activity: Activity,
        private val entries: List<GridEntry>,
        private val fontScale: Int,
        private val onFocusTopUp: () -> Unit,
        private val onOpenFav: (String) -> Unit,
        private val onOpenSource: (GridEntry.SourceItem) -> Unit,
        private val onContextSource: (GridEntry.SourceItem) -> Unit,
        private val onToggleDefault: (GridEntry.SourceItem) -> Unit,
        private val onEditOrSettings: (GridEntry.SourceItem) -> Unit,
        private val onDeleteSource: (GridEntry.SourceItem) -> Unit,
        private val onAddSource: () -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val rowWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(activity, 7)
                }
            }
            return object : RecyclerView.ViewHolder(rowWrap) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val t = ThemeEngine.tokens
            val wrap = holder.itemView as LinearLayout
            wrap.removeAllViews()

            val mainBtn = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ThemeEngine.cardSelector(activity)
                isFocusable = true
                isFocusableInTouchMode = false
                setPadding(dp(activity, 14), dp(activity, 11), dp(activity, 14), dp(activity, 11))
            }
            val iconIv = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 14), 0, dp(activity, 10), 0)
            }
            val nameTv = TextView(activity).apply {
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f * (fontScale / 100f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val chipsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(activity, 3), 0, 0)
            }
            fun addChip(txt: String, accent: Boolean = false) {
                if (txt.isEmpty()) return
                chipsRow.addView(TextView(activity).apply {
                    text = txt
                    setTextColor(if (accent) t.accent else t.text2)
                    typeface = ThemeEngine.typeface(bold = accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * (fontScale / 100f))
                    background = if (accent) ThemeEngine.chipDrawable(activity, ThemeEngine.blendAlpha(t.accent, 0.16f), t.accent)
                    else ThemeEngine.chipDrawable(activity)
                    setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 8), dp(activity, 2))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(activity, 6)
                })
            }

            textCol.addView(nameTv)
            textCol.addView(chipsRow)
            mainBtn.addView(iconIv, LinearLayout.LayoutParams(dp(activity, 24), dp(activity, 24)))
            mainBtn.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            mainBtn.addView(UiIcons.makeIconView(activity, R.drawable.ic_ui_chevron_right, 18, t.text3))

            val rowButtons = mutableListOf<View>(mainBtn)

            when (val e = entries[position]) {
                is GridEntry.FavFolder -> {
                    iconIv.setImageResource(if (e.category == "playlists") R.drawable.ic_ui_tv else R.drawable.ic_ui_folder)
                    UiIcons.tintIcon(iconIv, Color.parseColor("#FFFFD166"))
                    nameTv.text = e.label
                    addChip("★ ${activity.getString(R.string.nav_favorites)}", accent = true)
                    addChip(activity.getString(R.string.common_items_count, e.count))
                    mainBtn.setOnClickListener { onOpenFav(e.category) }
                    wrap.addView(mainBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                is GridEntry.SourceItem -> {
                    iconIv.setImageResource(iconForSource(e.type, e.url))
                    UiIcons.tintIcon(iconIv, t.accent)
                    nameTv.text = e.name
                    if (!e.typeBadge.equals("AUTO", true)) addChip(e.typeBadge)
                    addChip(if (e.builtin) activity.getString(R.string.sources_builtin) else hostSummary(e.url))
                    if (e.isDefault) addChip("★ ${activity.getString(R.string.sources_default_badge)}", accent = true)

                    mainBtn.setOnClickListener { onOpenSource(e) }
                    mainBtn.setOnLongClickListener { onContextSource(e); true }
                    wrap.addView(mainBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                    val defBtn = UiIcons.makeIconOnlyButton(
                        activity,
                        iconRes = if (e.isDefault) R.drawable.ic_ui_star_filled else R.drawable.ic_ui_star,
                        widthDp = 42,
                        heightDp = 42,
                        iconSizeDp = 17,
                        contentDesc = activity.getString(if (e.isDefault) R.string.sources_clear_default else R.string.sources_set_default),
                        iconTintOverride = if (e.isDefault) Color.parseColor("#FFFFD166") else null,
                    ).apply {
                        setOnClickListener { onToggleDefault(e) }
                    }
                    wrap.addView(defBtn, LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 42)).apply { marginStart = dp(activity, 6) })
                    rowButtons.add(defBtn)

                    val showGearOrEdit = !e.builtin || (e.parserObj != null && hasModuleSettings(e.parserObj))
                    if (showGearOrEdit) {
                        val editBtn = UiIcons.makeIconOnlyButton(
                            activity,
                            iconRes = if (!e.builtin) R.drawable.ic_ui_edit else R.drawable.ic_ui_settings,
                            widthDp = 42,
                            heightDp = 42,
                            iconSizeDp = 17,
                            contentDesc = activity.getString(if (!e.builtin) R.string.sources_edit else R.string.sources_module_settings),
                        ).apply {
                            setOnClickListener { onEditOrSettings(e) }
                        }
                        wrap.addView(editBtn, LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 42)).apply { marginStart = dp(activity, 6) })
                        rowButtons.add(editBtn)
                    }

                    if (!e.builtin) {
                        val delBtn = UiIcons.makeIconOnlyButton(
                            activity,
                            iconRes = R.drawable.ic_ui_trash,
                            widthDp = 42,
                            heightDp = 42,
                            iconSizeDp = 17,
                            contentDesc = activity.getString(R.string.common_delete),
                            iconTintOverride = t.danger,
                        ).apply {
                            setOnClickListener { onDeleteSource(e) }
                        }
                        wrap.addView(delBtn, LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 42)).apply { marginStart = dp(activity, 6) })
                        rowButtons.add(delBtn)
                    }
                }
                GridEntry.AddCard -> {
                    iconIv.setImageResource(R.drawable.ic_ui_plus)
                    UiIcons.tintIcon(iconIv, t.accent)
                    nameTv.text = activity.getString(R.string.sources_add)
                    addChip(activity.getString(R.string.sources_add_types_sub))
                    mainBtn.setOnClickListener { onAddSource() }
                    wrap.addView(mainBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
            }

            rowButtons.forEachIndexed { bIdx, btn ->
                btn.setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> if (position == 0) {
                                onFocusTopUp()
                                return@setOnKeyListener true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> if (position == entries.lastIndex) {
                                return@setOnKeyListener true
                            }
                            KeyEvent.KEYCODE_DPAD_LEFT -> {
                                if (bIdx > 0) rowButtons[bIdx - 1].requestFocus()
                                return@setOnKeyListener true
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                if (bIdx < rowButtons.lastIndex) rowButtons[bIdx + 1].requestFocus()
                                return@setOnKeyListener true
                            }
                            KeyEvent.KEYCODE_MENU -> {
                                (entries[position] as? GridEntry.SourceItem)?.let { onContextSource(it); return@setOnKeyListener true }
                            }
                        }
                    }
                    false
                }
            }
        }
    }

    private fun openAuthDialog(
        activity: Activity,
        scope: CoroutineScope,
        moduleId: String,
        title: String,
        saved: JSONObject,
        onDone: () -> Unit,
    ) {
        val t = ThemeEngine.tokens
        FocusTrapDialog.showCustom(activity, title, 500) { dlg, body ->
            body.addView(TextView(activity).apply {
                text = activity.getString(R.string.sources_username)
                setTextColor(t.text3); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            })
            val loginEt = EditText(activity).apply {
                setText(saved.optString("login", ""))
                setTextColor(t.text); background = ThemeEngine.panelDrawable(activity)
                setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isFocusable = true; isFocusableInTouchMode = true
            }
            body.addView(loginEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 8) })

            body.addView(TextView(activity).apply {
                text = activity.getString(R.string.sources_password)
                setTextColor(t.text3); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            })
            val passEt = EditText(activity).apply {
                setText(saved.optString("password", ""))
                setTextColor(t.text); background = ThemeEngine.panelDrawable(activity)
                setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isFocusable = true; isFocusableInTouchMode = true
            }
            body.addView(passEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 12) })

            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val okBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.sources_auth_login), primary = true).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    val user = loginEt.text.toString().trim()
                    val pass = passEt.text.toString().trim()
                    dlg.dismiss()
                    scope.launch {
                        CoreBridge.call("parsers.setSetting", JSONObject().put("moduleId", moduleId).put("key", "login").put("value", user))
                        CoreBridge.call("parsers.setSetting", JSONObject().put("moduleId", moduleId).put("key", "password").put("value", pass))
                        val r = CoreBridge.call("parsers.runAction", JSONObject().put("moduleId", moduleId).put("key", "auth"))
                        val msg = if (r.optBoolean("ok")) {
                            val d = r.opt("data")?.toString().orEmpty()
                            if (d.isNotEmpty() && d != "null" && d != "{}") d else activity.getString(R.string.common_ok)
                        } else {
                            r.optString("error", activity.getString(R.string.common_error))
                        }
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                        onDone()
                    }
                }
            }
            val cancelBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_cancel)).apply {
                gravity = Gravity.CENTER
                setOnClickListener { dlg.dismiss() }
            }
            row.addView(okBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(activity, 8) })
            row.addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            body.addView(row)
            loginEt
        }
    }

    private fun openModuleSettings(
        activity: Activity,
        scope: CoroutineScope,
        moduleId: String,
        name: String,
        manifestJson: String,
    ) {
        val manifest = try { JSONObject(manifestJson) } catch (_: Throwable) { JSONObject() }
        val defs = manifest.optJSONArray("settings") ?: JSONArray()
        if (defs.length() == 0) {
            FocusTrapDialog.showMessage(activity, name, activity.getString(R.string.common_empty))
            return
        }
        scope.launch {
            val saved = CoreBridge.optDataObject(CoreBridge.call("parsers.getAllSettings", JSONObject().put("moduleId", moduleId)))
            val lang = Locale.getDefault().language.ifBlank { "ru" }
            val visibleDefs = mutableListOf<JSONObject>()
            val opts = mutableListOf<FocusTrapDialog.Option>()
            for (i in 0 until defs.length()) {
                val def = defs.optJSONObject(i) ?: continue
                if (def.optBoolean("hidden", false)) continue
                visibleDefs.add(def)
                val key = def.optString("key")
                val type = def.optString("type", "text")
                val labelObj = def.optJSONObject("label")
                val label = labelObj?.optString(lang)?.ifBlank { labelObj.optString("ru").ifBlank { labelObj.optString("en") } }
                    ?: def.optString("label", key)
                val cur = if (saved.has(key)) saved.opt(key)?.toString().orEmpty() else def.opt("default")?.toString().orEmpty()
                val shown = when {
                    type == "auth" -> {
                        val u = saved.optString("login", "")
                        if (u.isNotEmpty()) "$u · ••••••" else activity.getString(R.string.sources_auth_login)
                    }
                    type == "action" -> "▶"
                    type == "password" && cur.isNotEmpty() -> "••••••"
                    type == "toggle" || type == "boolean" -> if (cur == "true") activity.getString(R.string.common_on) else activity.getString(R.string.common_off)
                    else -> cur.ifBlank { "—" }
                }
                opts.add(FocusTrapDialog.Option(key, "$label:  $shown"))
            }
            if (opts.isEmpty()) {
                FocusTrapDialog.showMessage(activity, name, activity.getString(R.string.common_empty))
                return@launch
            }
            FocusTrapDialog.showSelect(activity, name, opts) { picked ->
                val def = visibleDefs.firstOrNull { it.optString("key") == picked.value } ?: return@showSelect
                if (def.optBoolean("readonly", false)) {
                    openModuleSettings(activity, scope, moduleId, name, manifestJson)
                    return@showSelect
                }
                val type = def.optString("type", "text")
                val cur = if (saved.has(picked.value)) saved.opt(picked.value) else def.opt("default")
                when (type) {
                    "auth" -> openAuthDialog(activity, scope, moduleId, picked.label.substringBefore(':'), saved) {
                        openModuleSettings(activity, scope, moduleId, name, manifestJson)
                    }
                    "action" -> scope.launch {
                        val r = CoreBridge.call("parsers.runAction", JSONObject().put("moduleId", moduleId).put("key", picked.value))
                        Toast.makeText(
                            activity,
                            if (r.optBoolean("ok")) activity.getString(R.string.common_ok) else r.optString("error"),
                            Toast.LENGTH_SHORT,
                        ).show()
                        openModuleSettings(activity, scope, moduleId, name, manifestJson)
                    }
                    "toggle", "boolean" -> {
                        val next = !(cur as? Boolean ?: (cur?.toString() == "true"))
                        scope.launch {
                            CoreBridge.call("parsers.setSetting", JSONObject().put("moduleId", moduleId).put("key", picked.value).put("value", next))
                            openModuleSettings(activity, scope, moduleId, name, manifestJson)
                        }
                    }
                    "select" -> {
                        val valsArr = def.optJSONArray("options") ?: def.optJSONArray("values") ?: JSONArray()
                        val selOpts = (0 until valsArr.length()).mapNotNull { idx ->
                            val o = valsArr.optJSONObject(idx)
                            if (o != null) FocusTrapDialog.Option(o.optString("value"), o.optString("label", o.optString("value")))
                            else valsArr.optString(idx).takeIf(String::isNotEmpty)?.let { FocusTrapDialog.Option(it, it) }
                        }
                        FocusTrapDialog.showSelect(activity, picked.label.substringBefore(':'), selOpts, cur?.toString()) { p ->
                            scope.launch {
                                CoreBridge.call("parsers.setSetting", JSONObject().put("moduleId", moduleId).put("key", picked.value).put("value", p.value))
                                openModuleSettings(activity, scope, moduleId, name, manifestJson)
                            }
                        }
                    }
                    else -> {
                        FocusTrapDialog.showInput(
                            activity,
                            picked.label.substringBefore(':'),
                            cur?.toString().orEmpty(),
                            password = (type == "password"),
                        ) { v ->
                            scope.launch {
                                val finalVal: Any = if (type == "number") v.trim().toIntOrNull() ?: v else v
                                CoreBridge.call("parsers.setSetting", JSONObject().put("moduleId", moduleId).put("key", picked.value).put("value", finalVal))
                                openModuleSettings(activity, scope, moduleId, name, manifestJson)
                            }
                        }
                    }
                }
            }
        }
    }

    private const val ID_COVER = 0x62001
    private const val ID_ICON = 0x62002
    private const val ID_BADGE = 0x62003
    private const val ID_STAR = 0x62004
    private const val ID_TITLE = 0x62005
    private const val ID_SUB = 0x62006

    private fun dp(activity: Activity, v: Int): Int = FocusTrapDialog.dp(activity, v)
}
