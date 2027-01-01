package com.sergplayer.lite.ui

import android.animation.ObjectAnimator
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.PosterLoader
import com.sergplayer.lite.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/**
 * Full WebOS-parity port of `aSergPlayer4/app/src/ui/screens/Home.tsx` (Vitrine Showcase):
 *  - Preserves row + horizontal tile + scroll position across Back navigation (HomeMemory).
 *  - Non-focusable row titles (matching webOS) + trailing "Open all" card for smooth vertical D-pad navigation.
 *  - Genre & custom categories render as real horizontal poster swimlanes from `top.json` (and folder rows in List mode),
 *    opening `novinki://search?q=...` instead of raw torrent search.
 *  - Presets include `movies_ru` / `movies_int` + localized genres + custom keyword category.
 *  - Decodes `k`-token low-quality marks, filters CAM/TS out of `top_rated`/`watching`, synthesizes `tvshows`/`humor`.
 *  - Cross-catalog ★ favorite star matching (`favoriteNameKey` + exact key) & live star refresh on long-press.
 *  - Series progress badges (`3/10 сер.`) and cross-key watch progress matching.
 *  - Proper Error + Retry + Sources UI, warm-start from cache, and 60-min auto-refresh.
 *  - Favorites (`local:favorites`) and History (`local:watched`) strictly LAST by default (AGENTS.md).
 */
object HomeShowcaseView {

    data class Callbacks(
        val onOpenItem: (UiMediaItem, List<UiMediaItem>, String) -> Unit,
        val onOpenFeed: (String, String) -> Unit,
        val onOpenWatched: (UiMediaItem) -> Unit,
        val onOpenSearch: () -> Unit,
        val onOpenSources: () -> Unit,
        val onOpenGenre: (String, String) -> Unit,
        val onToggleFavorite: (UiMediaItem, () -> Unit) -> Unit,
        val onSettingsChanged: () -> Unit,
        val onRequestTopMenu: () -> Unit,
    )

    private data class CatEntry(
        val id: String,
        val label: String,
        val visible: Boolean = true,
        val isGenre: Boolean = false,
        val filterKind: String = "",
    )

    // Session focus & scroll restoration across navigation
    private object HomeMemory {
        var lastRowId: String = ""
        var lastItemIdx: Int = 0
        var lastScrollY: Int = 0
    }

    private fun presetCategories(activity: Activity): List<Triple<String, String, String>> = listOf(
        Triple("preset:movies_ru", activity.getString(R.string.home_row_movies_ru), "movie_ru"),
        Triple("preset:movies_int", activity.getString(R.string.home_row_movies_int), "movie_int"),
        Triple("genre:боевик", activity.getString(R.string.home_genre_action), ""),
        Triple("genre:фантастика", activity.getString(R.string.home_genre_scifi), ""),
        Triple("genre:триллер", activity.getString(R.string.home_genre_thriller), ""),
        Triple("genre:комедия", activity.getString(R.string.home_genre_comedy), ""),
        Triple("genre:драма", activity.getString(R.string.home_genre_drama), ""),
        Triple("genre:ужасы", activity.getString(R.string.home_genre_horror), ""),
        Triple("genre:детектив", activity.getString(R.string.home_genre_detective), ""),
        Triple("genre:приключения", activity.getString(R.string.home_genre_adventure), ""),
        Triple("genre:документальный", activity.getString(R.string.home_genre_doc), ""),
    )

    private fun defaultRowTitle(activity: Activity, id: String, fallback: String): String = when (id) {
        "movies" -> activity.getString(R.string.home_row_movies)
        "series" -> activity.getString(R.string.home_row_series)
        "series_ru" -> activity.getString(R.string.home_row_series_ru)
        "series_int" -> activity.getString(R.string.home_row_series_int)
        "cartoons" -> activity.getString(R.string.home_row_cartoons)
        "anime" -> activity.getString(R.string.home_row_anime)
        "tvshows" -> activity.getString(R.string.home_row_tvshows)
        "humor" -> activity.getString(R.string.home_row_humor)
        "top_rated" -> activity.getString(R.string.home_row_top_rated)
        "watching" -> activity.getString(R.string.home_row_watching)
        "uhd" -> activity.getString(R.string.home_row_uhd)
        "local:favorites" -> activity.getString(R.string.home_favorites)
        "local:watched" -> activity.getString(R.string.home_history)
        else -> fallback.ifBlank { id }
    }

    private val AUTO_REFRESH_MS = 60L * 60L * 1000L

    fun build(
        activity: Activity,
        scope: CoroutineScope,
        initialSettings: JSONObject,
        cb: Callbacks,
    ): View {
        val t = ThemeEngine.tokens
        var homeView = UiScaleHelper.getHomeView(activity, initialSettings.optString("homeView", "grid"))
        UiScaleHelper.setHomeView(activity, homeView)
        var tileScale = initialSettings.optInt("homeTileScale", 100).coerceIn(60, 150)
        var fontScale = initialSettings.optInt("homeFontScale", 100).coerceIn(75, 175)
        var categoriesJson = initialSettings.optString("homeCategoriesJson", "")

        var rawHomeRows = emptyList<UiHomeRow>()
        var topPoolItems = emptyList<UiMediaItem>()
        var favItems = emptyList<UiMediaItem>()
        var histItems = emptyList<UiMediaItem>()
        var histProgress = emptyMap<String, Float>()
        var seriesBadges = emptyMap<String, String>()
        var newEpLabels = emptyMap<String, String>()
        var lastError: String? = null
        var isLoading = true

        val refreshHandler = Handler(Looper.getMainLooper())
        lateinit var loadData: (Boolean) -> Unit
        val autoRefreshRunnable = object : Runnable {
            override fun run() {
                loadData(true)
                refreshHandler.postDelayed(this, AUTO_REFRESH_MS)
            }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 12))
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    refreshHandler.removeCallbacks(autoRefreshRunnable)
                    refreshHandler.postDelayed(autoRefreshRunnable, AUTO_REFRESH_MS)
                }
                override fun onViewDetachedFromWindow(v: View) {
                    refreshHandler.removeCallbacks(autoRefreshRunnable)
                }
            })
        }

        // ── Top Toolbar ─────────────────────────────────────────────
        val toolbar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 10))
        }
        var onToolbarDown: ((View) -> Boolean)? = null
        val toolbarKeyHandler = View.OnKeyListener { v, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        cb.onRequestTopMenu()
                        return@OnKeyListener true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (onToolbarDown?.invoke(v) == true) return@OnKeyListener true
                    }
                }
            }
            false
        }

        val btnMode = UiIcons.makeToolbarButton(
            activity,
            label = if (homeView == "list") activity.getString(R.string.common_mode_grid) else activity.getString(R.string.common_mode_list),
            iconRes = if (homeView == "list") R.drawable.ic_ui_grid else R.drawable.ic_ui_list,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
        )
        val btnCats = UiIcons.makeToolbarButton(
            activity,
            label = activity.getString(R.string.home_categories),
            iconRes = R.drawable.ic_ui_layers,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
        )
        val btnRefresh = UiIcons.makeIconOnlyButton(
            activity,
            iconRes = R.drawable.ic_ui_refresh,
            widthDp = UiIcons.HEIGHT_ROW1_DP,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            iconSizeDp = 17,
            contentDesc = activity.getString(R.string.common_refresh),
        )

        val posterScaleGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val posterTitleLbl = TextView(activity).apply {
            text = activity.getString(R.string.home_posters)
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, dp(activity, 6), 0)
        }
        val posterLbl = TextView(activity).apply {
            text = "$tileScale%"
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            minimumWidth = dp(activity, 42)
            setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
        }
        val btnPosterDec = UiIcons.makeScaleStepButton(
            activity,
            iconRes = R.drawable.ic_ui_minus,
            widthDp = 40,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            iconSizeDp = 15,
            contentDesc = "-",
        )
        val btnPosterInc = UiIcons.makeScaleStepButton(
            activity,
            iconRes = R.drawable.ic_ui_plus,
            widthDp = 40,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            iconSizeDp = 15,
            contentDesc = "+",
        )
        btnPosterDec.setOnKeyListener(toolbarKeyHandler)
        btnPosterInc.setOnKeyListener(toolbarKeyHandler)
        posterScaleGroup.addView(posterTitleLbl)
        posterScaleGroup.addView(btnPosterDec)
        posterScaleGroup.addView(posterLbl)
        posterScaleGroup.addView(btnPosterInc)

        val textLbl = TextView(activity).apply {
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

        for (b in listOf(btnMode, btnCats, btnRefresh)) {
            b.setOnKeyListener { v, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT && v === btnMode) {
                    return@setOnKeyListener true
                }
                toolbarKeyHandler.onKey(v, keyCode, event)
            }
            val lp = b.layoutParams as? LinearLayout.LayoutParams
                ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, UiIcons.HEIGHT_ROW1_DP))
            lp.marginEnd = dp(activity, 6)
            toolbar.addView(b, lp)
        }
        toolbar.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        toolbar.addView(posterScaleGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(activity, 12)
        })
        for (b in listOf(btnFontDec, textLbl, btnFontInc)) {
            b.setOnKeyListener { v, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && v === btnFontInc) {
                    return@setOnKeyListener true
                }
                toolbarKeyHandler.onKey(v, keyCode, event)
            }
            toolbar.addView(b)
        }
        root.addView(toolbar)

        // ── Swimlanes Container (webOS-parity sticky row snap) ──────
        val scroll = StickyHomeScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
        }
        val lanesBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(activity, 2), 0, dp(activity, 12))
        }
        scroll.addView(lanesBox)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val sectionRows = mutableListOf<Pair<View, SwimlaneRecyclerView>>()
        val listFolderViews = mutableListOf<View>()
        var activeRowIdx = 0

        fun snapToRow(rowIndex: Int, instant: Boolean = false) {
            if (homeView != "grid" || sectionRows.isEmpty()) return
            val idx = rowIndex.coerceIn(0, sectionRows.lastIndex)
            activeRowIdx = idx
            val applySnap = {
                if (idx in sectionRows.indices) {
                    val maxY = (lanesBox.height - scroll.height).coerceAtLeast(0)
                    val sec = sectionRows[idx].first
                    val rawY = if (idx == 0) 0 else (sec.top - dp(activity, 4)).coerceAtLeast(0)
                    val targetY = rawY.coerceAtMost(maxY)
                    HomeMemory.lastScrollY = targetY
                    scroll.animateScrollToY(targetY, instant)
                }
            }
            if (lanesBox.height > 0 && scroll.height > 0) {
                applySnap()
            } else {
                scroll.post { applySnap() }
            }
        }

        fun focusRow(targetIdx: Int, anchorCenterX: Int = -1, instant: Boolean = false): Boolean {
            if (sectionRows.isEmpty()) return false
            val idx = targetIdx.coerceIn(0, sectionRows.lastIndex)
            val (_, targetRv) = sectionRows[idx]
            snapToRow(idx, instant = instant)
            var bestChild: View? = null
            var bestScore = Int.MAX_VALUE
            val padL = targetRv.paddingLeft - dp(activity, 8)
            val padR = targetRv.width - targetRv.paddingRight + dp(activity, 8)
            for (i in 0 until targetRv.childCount) {
                val ch = targetRv.getChildAt(i) ?: continue
                if (!ch.isFocusable) continue
                val fullyVis = targetRv.width <= 0 || (ch.left >= padL && ch.right <= padR)
                if (anchorCenterX >= 0) {
                    val dist = kotlin.math.abs((ch.left + ch.width / 2) - anchorCenterX) + (if (fullyVis) 0 else 10000)
                    if (dist < bestScore) {
                        bestScore = dist
                        bestChild = ch
                    }
                } else if (fullyVis) {
                    bestChild = ch
                    break
                } else if (bestChild == null) {
                    bestChild = ch
                }
            }
            if (bestChild != null) {
                bestChild.requestFocus()
                return true
            }
            val lm = targetRv.layoutManager as? LinearLayoutManager
            val firstPos = (lm?.findFirstCompletelyVisibleItemPosition()?.takeIf { it != RecyclerView.NO_POSITION }
                ?: lm?.findFirstVisibleItemPosition()?.takeIf { it != RecyclerView.NO_POSITION }
                ?: 0)
            targetRv.scrollToPosition(firstPos)
            targetRv.post {
                targetRv.findViewHolderForAdapterPosition(firstPos)?.itemView?.requestFocus()
                    ?: targetRv.getChildAt(0)?.requestFocus()
            }
            return true
        }

        onToolbarDown = { anchorView ->
            if (homeView == "list") {
                val target = listFolderViews.firstOrNull()
                if (target != null) {
                    target.requestFocus()
                    true
                } else {
                    false
                }
            } else if (sectionRows.isNotEmpty()) {
                val loc = IntArray(2)
                anchorView.getLocationInWindow(loc)
                val scrollLoc = IntArray(2)
                scroll.getLocationInWindow(scrollLoc)
                val relX = (loc[0] + anchorView.width / 2) - scrollLoc[0]
                focusRow(activeRowIdx.coerceIn(0, sectionRows.lastIndex), anchorCenterX = relX, instant = false)
            } else {
                false
            }
        }

        fun persistSettings() {
            scope.launch {
                val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
                s.put("homeView", homeView)
                s.put("homeTileScale", tileScale)
                s.put("homeFontScale", fontScale)
                s.put("homeCategoriesJson", categoriesJson)
                CoreBridge.call("settings.save", s)
                cb.onSettingsChanged()
            }
        }

        fun filterPoolForCategory(cat: CatEntry): List<UiMediaItem> {
            if (topPoolItems.isEmpty()) return emptyList()
            return when {
                cat.id == "preset:movies_ru" -> topPoolItems.filter {
                    val k = it.raw.optString("kind", "")
                    val c = it.country.lowercase(Locale.getDefault())
                    (k == "movie" || k.isEmpty()) && (c.contains("россия") || c.contains("ссср") || c.contains("russia"))
                }
                cat.id == "preset:movies_int" -> topPoolItems.filter {
                    val k = it.raw.optString("kind", "")
                    val c = it.country.lowercase(Locale.getDefault())
                    (k == "movie" || k.isEmpty()) && !c.contains("россия") && !c.contains("ссср") && !c.contains("russia")
                }
                cat.id.startsWith("genre:") -> {
                    val q = cat.id.removePrefix("genre:").trim().lowercase(Locale.getDefault())
                    topPoolItems.filter {
                        it.genres.lowercase(Locale.getDefault()).contains(q) ||
                            it.cleanTitle.lowercase(Locale.getDefault()).contains(q) ||
                            it.description.lowercase(Locale.getDefault()).contains(q)
                    }
                }
                else -> emptyList()
            }
        }

        fun openGenreOrPreset(cat: CatEntry) {
            when {
                cat.id == "preset:movies_ru" -> cb.onOpenGenre("novinki://search?kind=movie&filter=ru", cat.label)
                cat.id == "preset:movies_int" -> cb.onOpenGenre("novinki://search?kind=movie&filter=int", cat.label)
                cat.id.startsWith("genre:") -> {
                    val kw = cat.id.removePrefix("genre:").trim()
                    cb.onOpenGenre("novinki://search?q=${URLEncoder.encode(kw, "UTF-8")}", cat.label)
                }
                else -> cb.onOpenFeed(cat.id, cat.label)
            }
        }

        fun resolveCategoryOrder(): List<CatEntry> {
            val avail = LinkedHashMap<String, CatEntry>()
            for (r in rawHomeRows) avail[r.id] = CatEntry(r.id, r.title, visible = true)
            // Favorites & History strictly LAST by default (AGENTS.md)
            avail["local:favorites"] = CatEntry("local:favorites", activity.getString(R.string.home_favorites), visible = true)
            avail["local:watched"] = CatEntry("local:watched", activity.getString(R.string.home_history), visible = true)

            if (categoriesJson.isBlank()) return avail.values.toList()
            return try {
                val arr = JSONArray(categoriesJson)
                val out = mutableListOf<CatEntry>()
                val seen = mutableSetOf<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val vis = o.optBoolean("visible", true)
                    val isGenre = o.optBoolean("isGenre", false) || id.startsWith("genre:") || id.startsWith("preset:")
                    if (id.isEmpty() || seen.contains(id)) continue
                    seen.add(id)
                    if (isGenre) {
                        out.add(CatEntry(id, o.optString("label", id), vis, true))
                    } else if (avail.containsKey(id)) {
                        out.add(avail[id]!!.copy(visible = vis))
                    }
                }
                for ((id, entry) in avail) {
                    if (!seen.contains(id)) out.add(entry)
                }
                out
            } catch (_: Throwable) {
                avail.values.toList()
            }
        }

        fun saveCatOrder(list: List<CatEntry>) {
            val arr = JSONArray()
            for (e in list) {
                arr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("label", e.label)
                        .put("visible", e.visible)
                        .put("isGenre", e.isGenre),
                )
            }
            categoriesJson = arr.toString()
            persistSettings()
        }

        fun renderLanes(restoreFocus: Boolean = false) {
            lanesBox.removeAllViews()
            sectionRows.clear()
            listFolderViews.clear()
            scroll.disableAutoScrollOnFocus = (homeView == "grid")
            posterLbl.text = "$tileScale%"
            textLbl.text = "$fontScale%"
            btnPosterDec.alpha = if (tileScale <= 60) 0.45f else 1f
            btnPosterInc.alpha = if (tileScale >= 150) 0.45f else 1f
            btnFontDec.alpha = if (fontScale <= 75) 0.45f else 1f
            btnFontInc.alpha = if (fontScale >= 175) 0.45f else 1f
            posterScaleGroup.visibility = if (homeView == "list") View.GONE else View.VISIBLE
            UiIcons.setButtonLabelAndIcon(
                btnMode,
                if (homeView == "list") activity.getString(R.string.common_mode_grid) else activity.getString(R.string.common_mode_list),
                if (homeView == "list") R.drawable.ic_ui_grid else R.drawable.ic_ui_list,
            )

            if (isLoading && rawHomeRows.isEmpty()) {
                val hasLocal = favItems.isNotEmpty() || histItems.isNotEmpty()
                val loaderWrap = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    val vPad = if (hasLocal) dp(activity, 20) else dp(activity, 96)
                    setPadding(dp(activity, 24), vPad, dp(activity, 24), vPad)
                }
                val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    isIndeterminate = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        indeterminateTintList = ColorStateList.valueOf(t.accent)
                        progressBackgroundTintList = ColorStateList.valueOf(t.surface3)
                    } else {
                        @Suppress("DEPRECATION")
                        indeterminateDrawable?.setColorFilter(t.accent, PorterDuff.Mode.SRC_IN)
                    }
                }
                val msg = TextView(activity).apply {
                    text = activity.getString(R.string.common_loading)
                    setTextColor(t.text2)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(activity, 12), 0, 0)
                }
                loaderWrap.addView(bar, LinearLayout.LayoutParams(dp(activity, 280), dp(activity, 6)))
                loaderWrap.addView(msg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                lanesBox.addView(loaderWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                if (!hasLocal) return
            }

            if (lastError != null && rawHomeRows.isEmpty()) {
                val errBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ThemeEngine.panelDrawable(activity, elevated = true)
                    setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 16))
                }
                errBox.addView(TextView(activity).apply {
                    text = activity.getString(R.string.home_error_title)
                    setTextColor(t.danger)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                })
                errBox.addView(TextView(activity).apply {
                    text = lastError
                    setTextColor(t.text2)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(0, dp(activity, 6), 0, dp(activity, 12))
                })
                val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val retryBtn = UiIcons.makeToolbarButton(activity, activity.getString(R.string.home_retry), R.drawable.ic_ui_refresh, primary = true).apply {
                    setOnClickListener { loadData(true) }
                }
                val srcBtn = UiIcons.makeToolbarButton(activity, activity.getString(R.string.rail_sources), R.drawable.ic_ui_folder).apply {
                    setOnClickListener { cb.onOpenSources() }
                }
                btnRow.addView(retryBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 38)).apply { marginEnd = dp(activity, 8) })
                btnRow.addView(srcBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 38)))
                errBox.addView(btnRow)
                lanesBox.addView(errBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(activity, 14)
                })
                if (restoreFocus) retryBtn.post { retryBtn.requestFocus() }
            }

            val byId = rawHomeRows.associateBy { it.id }
            val order = resolveCategoryOrder()
            val favKeySet = favItems.flatMap { listOf(it.id, it.url).filter(String::isNotEmpty) }.toSet()
            val favNameSet = favItems.flatMap {
                listOf(favoriteNameKey(it.cleanTitle), favoriteNameKey(it.origTitle)).filter(String::isNotEmpty)
            }.toSet()

            fun isFavMatch(it: UiMediaItem): Boolean {
                if (favKeySet.contains(it.id) || favKeySet.contains(it.url)) return true
                val nk = favoriteNameKey(it.cleanTitle)
                if (nk.isNotEmpty() && favNameSet.contains(nk)) return true
                val onk = favoriteNameKey(it.origTitle)
                return onk.isNotEmpty() && favNameSet.contains(onk)
            }

            var renderedAny = false
            var focusTargetRowIdx = 0
            var focusTargetRv: SwimlaneRecyclerView? = null
            var focusTargetIdx = 0
            var firstFocusableFolder: View? = null
            var matchedFolder: View? = null

            for (cat in order) {
                if (!cat.visible) continue
                val rowItems: List<UiMediaItem>
                val rowTotal: Int
                val progMap: Map<String, Float> = histProgress

                when {
                    cat.isGenre -> {
                        val filteredPool = filterPoolForCategory(cat)
                        rowItems = filteredPool.take(24).map {
                            val fav = isFavMatch(it)
                            if (fav != it.isFavorite) it.copy(isFavorite = fav) else it
                        }
                        rowTotal = filteredPool.size
                    }
                    cat.id == "local:favorites" -> {
                        rowItems = favItems.take(24)
                        rowTotal = favItems.size
                    }
                    cat.id == "local:watched" -> {
                        val mapped = histItems.map {
                            val fav = isFavMatch(it)
                            if (fav != it.isFavorite) it.copy(isFavorite = fav) else it
                        }
                        // Sort series with an active new-episode badge first (preserving recency order inside each group).
                        rowItems = mapped.sortedByDescending { item ->
                            val nk = favoriteNameKey(item.cleanTitle)
                            val cidClean = item.raw.optString("cardId", "").removePrefix("novinki:")
                            val hasNew = newEpLabels.containsKey(item.id) ||
                                newEpLabels.containsKey(item.url) ||
                                (cidClean.isNotEmpty() && newEpLabels.containsKey(cidClean)) ||
                                (nk.isNotEmpty() && newEpLabels.containsKey("name:$nk"))
                            if (hasNew) 1 else 0
                        }
                        rowTotal = rowItems.size
                    }
                    else -> {
                        val r = byId[cat.id] ?: continue
                        rowItems = r.items.map {
                            val fav = isFavMatch(it)
                            if (fav != it.isFavorite) it.copy(isFavorite = fav) else it
                        }
                        rowTotal = r.total.coerceAtLeast(rowItems.size)
                    }
                }
                if (rowItems.isEmpty() && !cat.isGenre) continue

                renderedAny = true
                if (homeView == "list") {
                    val folderIdx = listFolderViews.size
                    val folderRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = ThemeEngine.cardSelector(activity)
                        isFocusable = true
                        isFocusableInTouchMode = false
                        setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
                        setOnFocusChangeListener { _, has ->
                            if (has) {
                                HomeMemory.lastRowId = cat.id
                                HomeMemory.lastItemIdx = 0
                                HomeMemory.lastScrollY = scroll.scrollY
                            }
                        }
                        setOnKeyListener { _, keyCode, event ->
                            if (event.action == KeyEvent.ACTION_DOWN) {
                                when (keyCode) {
                                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return@setOnKeyListener true
                                    KeyEvent.KEYCODE_DPAD_UP -> if (folderIdx == 0) {
                                        btnMode.requestFocus()
                                        return@setOnKeyListener true
                                    }
                                    KeyEvent.KEYCODE_DPAD_DOWN -> if (folderIdx == listFolderViews.lastIndex) {
                                        return@setOnKeyListener true
                                    }
                                }
                            }
                            false
                        }
                        setOnClickListener {
                            if (cat.isGenre) openGenreOrPreset(cat) else cb.onOpenFeed(cat.id, cat.label)
                        }
                    }
                    listFolderViews.add(folderRow)
                    if (firstFocusableFolder == null) firstFocusableFolder = folderRow
                    if (cat.id == HomeMemory.lastRowId) matchedFolder = folderRow
                    val folderIcon = UiIcons.makeIconView(activity, R.drawable.ic_ui_folder, 22, t.accent)
                    val textCol = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(activity, 14), 0, dp(activity, 12), 0)
                    }
                    val fTitle = TextView(activity).apply {
                        text = cat.label
                        setTextColor(t.text)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f * (fontScale / 100f))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    val previewText = rowItems.take(3).map { it.cleanTitle }.filter { it.isNotEmpty() }.joinToString(", ")
                    val fSub = TextView(activity).apply {
                        text = previewText
                        setTextColor(t.text3)
                        typeface = ThemeEngine.typeface()
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * (fontScale / 100f))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        visibility = if (previewText.isNotEmpty()) View.VISIBLE else View.GONE
                    }
                    textCol.addView(fTitle)
                    textCol.addView(fSub)

                    val fCount = TextView(activity).apply {
                        text = rowTotal.toString()
                        setTextColor(t.text2)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        background = ThemeEngine.chipDrawable(activity)
                        setPadding(dp(activity, 9), dp(activity, 2), dp(activity, 9), dp(activity, 2))
                    }
                    val fChev = UiIcons.makeIconView(activity, R.drawable.ic_ui_chevron_right, 18, t.text3)
                    folderRow.addView(folderIcon)
                    folderRow.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    folderRow.addView(fCount, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 8)
                    })
                    folderRow.addView(fChev)
                    lanesBox.addView(folderRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(activity, 7)
                    })
                    continue
                }

                // Grid mode: wrap header + swimlane in a single sectionBox for exact webOS top/bottom sticky snapping
                val rowIdx = sectionRows.size
                val sectionBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                }

                // Non-focusable swimlane header (exact webOS Home.tsx: D-pad UP/DOWN jumps directly row-to-row!)
                val header = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isFocusable = false
                    setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 8), dp(activity, 4))
                    setOnClickListener {
                        if (cat.isGenre) openGenreOrPreset(cat) else cb.onOpenFeed(cat.id, cat.label)
                    }
                }
                header.addView(TextView(activity).apply {
                    text = cat.label
                    setTextColor(t.text)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * (fontScale / 100f))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(activity, 8)
                })
                header.addView(TextView(activity).apply {
                    text = rowTotal.toString()
                    setTextColor(t.text2)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    background = ThemeEngine.chipDrawable(activity)
                    setPadding(dp(activity, 8), dp(activity, 2), dp(activity, 8), dp(activity, 2))
                })
                sectionBox.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(activity, 4)
                    bottomMargin = dp(activity, 4)
                })

                val tileW = dp(activity, (148 * (tileScale / 100f)).toInt().coerceIn(96, 230))
                val posterH = (tileW * 1.48f).toInt()
                val tileH = posterH + dp(activity, (50 * (fontScale / 100f)).toInt().coerceAtLeast(40))

                val isWatchedRow = cat.id == "local:watched"
                val isFavRow = cat.id == "local:favorites"
                val showMoreTile = rowTotal > rowItems.size || cat.isGenre || (!isWatchedRow && !isFavRow)
                val rv = SwimlaneRecyclerView(activity).apply {
                    clipToPadding = false
                    setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 8), dp(activity, 6))
                    layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
                    isNestedScrollingEnabled = false
                    onMoveVertical = { delta, anchorCenterX ->
                        val nextRow = rowIdx + delta
                        when {
                            nextRow < 0 -> {
                                // Top row + UP -> return to toolbar (webOS parity)
                                btnMode.requestFocus()
                                true
                            }
                            nextRow >= sectionRows.size -> {
                                // Bottom row + DOWN -> stay locked on last category!
                                snapToRow(sectionRows.lastIndex, instant = false)
                                true
                            }
                            else -> focusRow(nextRow, anchorCenterX = anchorCenterX, instant = false)
                        }
                    }
                    adapter = PosterTileAdapter(
                        items = rowItems,
                        categoryLabel = cat.label,
                        rowId = cat.id,
                        isWatchedRow = isWatchedRow,
                        isFavRow = isFavRow,
                        showOpenAllTile = showMoreTile,
                        rowTotal = rowTotal,
                        tileW = tileW,
                        posterH = posterH,
                        tileH = tileH,
                        fontScale = fontScale,
                        progressMap = progMap,
                        seriesBadges = seriesBadges,
                        newEpLabels = newEpLabels,
                        cb = cb,
                        onOpenAll = {
                            if (cat.isGenre) openGenreOrPreset(cat) else cb.onOpenFeed(cat.id, cat.label)
                        },
                        onTileFocused = { idx ->
                            HomeMemory.lastRowId = cat.id
                            HomeMemory.lastItemIdx = idx
                            if (activeRowIdx != rowIdx) {
                                snapToRow(rowIdx, instant = false)
                            } else {
                                HomeMemory.lastScrollY = scroll.scrollY
                            }
                        },
                        onFavToggled = { item ->
                            cb.onToggleFavorite(item) {
                                // Re-fetch favorites so star & local:favorites row update immediately!
                                scope.launch {
                                    val favArr = CoreBridge.optDataArray(CoreBridge.call("favorites.list"))
                                    val fList = mutableListOf<UiMediaItem>()
                                    for (i in 0 until favArr.length()) {
                                        favArr.optJSONObject(i)?.optJSONObject("item")?.let { fList.add(UiMediaItem.fromJson(it).copy(isFavorite = true)) }
                                    }
                                    favItems = fList
                                    renderLanes(restoreFocus = true)
                                }
                            }
                        },
                    )
                }
                sectionRows.add(sectionBox to rv)
                if (focusTargetRv == null || cat.id == HomeMemory.lastRowId) {
                    if (cat.id == HomeMemory.lastRowId || focusTargetRv == null) {
                        focusTargetRowIdx = rowIdx
                        focusTargetRv = rv
                        val maxIdx = ((rv.adapter?.itemCount ?: 1) - 1).coerceAtLeast(0)
                        focusTargetIdx = if (cat.id == HomeMemory.lastRowId) HomeMemory.lastItemIdx.coerceIn(0, maxIdx) else 0
                    }
                }
                sectionBox.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tileH + dp(activity, 10)))
                lanesBox.addView(sectionBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(activity, 12)
                })
            }

            if (!renderedAny && lastError == null) {
                lanesBox.addView(TextView(activity).apply {
                    text = activity.getString(R.string.common_empty)
                    setTextColor(t.text3)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setPadding(dp(activity, 8), dp(activity, 24), dp(activity, 8), dp(activity, 24))
                })
            }

            if (restoreFocus) {
                if (homeView == "list") {
                    scroll.post {
                        if (HomeMemory.lastScrollY > 0) scroll.scrollTo(0, HomeMemory.lastScrollY)
                    }
                    (matchedFolder ?: firstFocusableFolder)?.let { UiIcons.focusViewWhenReady(it) }
                } else {
                    val targetRv = focusTargetRv
                    if (targetRv != null) {
                        scroll.post { snapToRow(focusTargetRowIdx, instant = true) }
                        UiIcons.focusRecyclerItemWhenReady(targetRv, focusTargetIdx)
                    }
                }
            } else if (homeView == "grid" && sectionRows.isNotEmpty()) {
                scroll.post {
                    snapToRow(activeRowIdx.coerceIn(0, sectionRows.lastIndex), instant = true)
                }
            }
        }

        loadData = { forceRefresh ->
            isLoading = true
            btnRefresh.alpha = 0.5f
            if (rawHomeRows.isEmpty()) {
                renderLanes(restoreFocus = false)
            }
            scope.launch {
                val kpPrefix = activity.getString(R.string.home_kp)
                val favArr = CoreBridge.optDataArray(CoreBridge.call("favorites.list"))
                val fList = mutableListOf<UiMediaItem>()
                for (i in 0 until favArr.length()) {
                    favArr.optJSONObject(i)?.optJSONObject("item")?.let { fList.add(UiMediaItem.fromJson(it).copy(isFavorite = true)) }
                }
                favItems = fList

                val histArr = CoreBridge.optDataArray(CoreBridge.call("history.list", JSONObject().put("limit", 80)))
                val groupedHist = groupWatchedHistory(histArr, skipShort = true)
                val hProg = groupedHist.progressByKey.toMutableMap()
                histItems = groupedHist.items.take(24)

                val spArr = CoreBridge.optDataArray(CoreBridge.call("history.listSeriesProgress"))
                val sBadges = mutableMapOf<String, String>()
                val nLabels = mutableMapOf<String, String>()
                for (i in 0 until spArr.length()) {
                    val sp = spArr.optJSONObject(i) ?: continue
                    val watchedArr = sp.optJSONArray("watchedEpisodes") ?: JSONArray()
                    val total = sp.optInt("totalEpisodes", 0)
                    val sKey = sp.optString("seriesKey", "")
                    val cid = sp.optString("cardId", "").removePrefix("novinki:")
                    val ttl = favoriteNameKey(sp.optString("title", ""))
                    if (watchedArr.length() > 0 && total > 0) {
                        val badge = activity.getString(R.string.series_ep_progress, watchedArr.length(), total)
                        val frac = (watchedArr.length().toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        if (sKey.isNotEmpty()) { sBadges[sKey] = badge; hProg[sKey] = maxOf(hProg[sKey] ?: 0f, frac) }
                        if (cid.isNotEmpty()) { sBadges[cid] = badge; hProg[cid] = maxOf(hProg[cid] ?: 0f, frac) }
                        if (ttl.isNotEmpty()) { sBadges["name:$ttl"] = badge; hProg["name:$ttl"] = maxOf(hProg["name:$ttl"] ?: 0f, frac) }
                    }
                    val newEp = sp.optString("newEpisodeLabel", "").trim()
                    if (newEp.isNotEmpty()) {
                        if (sKey.isNotEmpty()) nLabels[sKey] = newEp
                        if (cid.isNotEmpty()) nLabels[cid] = newEp
                        if (ttl.isNotEmpty()) nLabels["name:$ttl"] = newEp
                    }
                }
                histProgress = hProg
                seriesBadges = sBadges
                newEpLabels = nLabels

                val resp = CoreBridge.call("home.load", JSONObject().put("refresh", forceRefresh))
                if (resp.optBoolean("ok")) {
                    lastError = null
                    val data = CoreBridge.optDataObject(resp)
                    val rowsArr = data.optJSONArray("rows") ?: JSONArray()
                    val parsed = mutableListOf<UiHomeRow>()
                    for (i in 0 until rowsArr.length()) {
                        val r = rowsArr.optJSONObject(i) ?: continue
                        val rid = r.optString("id", "row_$i")
                        val rtitle = defaultRowTitle(activity, rid, r.optString("title", rid))
                        val rTotal = r.optInt("total", 0)
                        val itemsArr = r.optJSONArray("items") ?: JSONArray()
                        val items = mutableListOf<UiMediaItem>()
                        for (j in 0 until itemsArr.length()) {
                            val obj = itemsArr.optJSONObject(j) ?: continue
                            val ui = UiMediaItem.fromVitrineItem(rid, obj, kpPrefix)
                            // Filter low-quality CAM/TS releases out of top_rated & watching (webOS parity)
                            if ((rid == "top_rated" || rid == "watching") && isLowQualityRelease(ui)) continue
                            items.add(ui)
                        }
                        if (items.isNotEmpty()) {
                            parsed.add(UiHomeRow(rid, rtitle, items, total = if (rTotal > 0) rTotal else items.size))
                        }
                    }
                    rawHomeRows = parsed
                    if (parsed.isNotEmpty()) {
                        isLoading = false
                        renderLanes(restoreFocus = true)
                    }
                } else {
                    lastError = resp.optString("error", activity.getString(R.string.common_error))
                }

                // Load top.json pool for genre/custom swimlanes & synthesizing missing tvshows/humor rows
                val topResp = CoreBridge.call("home.top", JSONObject().put("refresh", forceRefresh))
                var needSecondRender = rawHomeRows.isEmpty()
                if (topResp.optBoolean("ok")) {
                    val topData = CoreBridge.optDataObject(topResp)
                    val arr = topData.optJSONArray("items") ?: JSONArray()
                    val pool = ArrayList<UiMediaItem>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        pool.add(UiMediaItem.fromVitrineItem("top", obj, kpPrefix))
                    }
                    topPoolItems = pool

                    // Synthesize tvshows / humor from top.json if absent in home.json
                    val existingIds = rawHomeRows.map { it.id }.toSet()
                    val extras = mutableListOf<UiHomeRow>()
                    if (!existingIds.contains("tvshows")) {
                        val shows = pool.filter { it.raw.optString("kind") == "tvshow" }
                        if (shows.isNotEmpty()) extras.add(UiHomeRow("tvshows", activity.getString(R.string.home_row_tvshows), shows.take(24), shows.size))
                    }
                    if (!existingIds.contains("humor")) {
                        val hum = pool.filter { it.raw.optString("kind") == "humor" }
                        if (hum.isNotEmpty()) extras.add(UiHomeRow("humor", activity.getString(R.string.home_row_humor), hum.take(24), hum.size))
                    }
                    if (extras.isNotEmpty()) {
                        rawHomeRows = rawHomeRows + extras
                        needSecondRender = true
                    }
                    if (resolveCategoryOrder().any { it.isGenre && it.visible }) {
                        needSecondRender = true
                    }
                }

                isLoading = false
                btnRefresh.alpha = 1f
                if (needSecondRender) {
                    renderLanes(restoreFocus = true)
                }
                if (rawHomeRows.isNotEmpty()) {
                    com.sergplayer.lite.tv.TvChannelManager.syncFromHomeRowsAsync(activity, rawHomeRows)
                }
            }
        }

        fun openCategoriesManager() {
            val order = resolveCategoryOrder().toMutableList()
            FocusTrapDialog.showCustom(activity, activity.getString(R.string.home_cat_title), 600) { dlg, body ->
                val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                lateinit var populateRows: (focusIdx: Int, focusBtn: Int) -> Unit

                val addGenre = FocusTrapDialog.makeButton(activity, "＋  ${activity.getString(R.string.home_cat_preset_genres)}", primary = true).apply {
                    setOnClickListener {
                        val opts = presetCategories(activity).map { FocusTrapDialog.Option(it.first, it.second) } +
                            FocusTrapDialog.Option("__custom__", "＋ ${activity.getString(R.string.home_cat_custom)}")
                        FocusTrapDialog.showSelect(activity, activity.getString(R.string.home_cat_preset_genres), opts) { pick ->
                            if (pick.value == "__custom__") {
                                FocusTrapDialog.showInput(activity, activity.getString(R.string.home_cat_custom), "", activity.getString(R.string.home_cat_custom_hint)) { kw ->
                                    val clean = kw.trim()
                                    if (clean.isNotEmpty()) {
                                        val gid = "genre:$clean"
                                        if (order.none { it.id.equals(gid, ignoreCase = true) }) {
                                            order.add(0, CatEntry(gid, clean, visible = true, isGenre = true))
                                            saveCatOrder(order)
                                            renderLanes(false)
                                            populateRows(0, 0)
                                        }
                                    }
                                }
                            } else {
                                if (order.none { it.id == pick.value }) {
                                    order.add(0, CatEntry(pick.value, pick.label, visible = true, isGenre = true))
                                    saveCatOrder(order)
                                    renderLanes(false)
                                    populateRows(0, 0)
                                }
                            }
                        }
                    }
                }
                val resetBtn = FocusTrapDialog.makeButton(activity, "↺  ${activity.getString(R.string.home_cat_reset)}").apply {
                    setOnClickListener {
                        categoriesJson = ""
                        persistSettings()
                        order.clear()
                        order.addAll(resolveCategoryOrder())
                        renderLanes(false)
                        populateRows(0, 0)
                    }
                }
                val topRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                topRow.addView(addGenre, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(activity, 8) })
                topRow.addView(resetBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                body.addView(topRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(activity, 10) })
                body.addView(listHost)

                populateRows = { focusIdx, focusBtn ->
                    listHost.removeAllViews()
                    var focusTarget: View? = null
                    order.forEachIndexed { idx, entry ->
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, 0, 0, dp(activity, 6))
                        }
                        val mark = if (entry.visible) "✓" else "✕"
                        val toggleBtn = FocusTrapDialog.makeButton(activity, "$mark  ${entry.label}").apply {
                            setOnClickListener {
                                order[idx] = entry.copy(visible = !entry.visible)
                                saveCatOrder(order)
                                renderLanes(false)
                                populateRows(idx, 0)
                            }
                        }
                        val upBtn = FocusTrapDialog.makeChipButton(activity, "▲").apply {
                            isEnabled = idx > 0
                            alpha = if (idx > 0) 1f else 0.35f
                            setOnClickListener {
                                if (idx > 0) {
                                    val tmp = order[idx - 1]; order[idx - 1] = order[idx]; order[idx] = tmp
                                    saveCatOrder(order)
                                    renderLanes(false)
                                    populateRows(idx - 1, 1)
                                }
                            }
                        }
                        val downBtn = FocusTrapDialog.makeChipButton(activity, "▼").apply {
                            isEnabled = idx < order.lastIndex
                            alpha = if (idx < order.lastIndex) 1f else 0.35f
                            setOnClickListener {
                                if (idx < order.lastIndex) {
                                    val tmp = order[idx + 1]; order[idx + 1] = order[idx]; order[idx] = tmp
                                    saveCatOrder(order)
                                    renderLanes(false)
                                    populateRows(idx + 1, 2)
                                }
                            }
                        }
                        row.addView(toggleBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(activity, 6) })
                        row.addView(upBtn, LinearLayout.LayoutParams(dp(activity, 44), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(activity, 4) })
                        row.addView(downBtn, LinearLayout.LayoutParams(dp(activity, 44), ViewGroup.LayoutParams.WRAP_CONTENT))
                        listHost.addView(row)
                        if (idx == focusIdx) {
                            focusTarget = when (focusBtn) {
                                1 -> if (upBtn.isEnabled) upBtn else toggleBtn
                                2 -> if (downBtn.isEnabled) downBtn else toggleBtn
                                else -> toggleBtn
                            }
                        }
                    }
                    focusTarget?.post { focusTarget?.requestFocus() }
                }

                populateRows(-1, 0)
                val closeBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_close)).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener { dlg.dismiss() }
                }
                body.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(activity, 8) })
                addGenre
            }
        }

        btnMode.setOnClickListener {
            homeView = if (homeView == "list") "grid" else "list"
            UiScaleHelper.setHomeView(activity, homeView)
            persistSettings(); renderLanes(restoreFocus = true)
        }
        btnCats.setOnClickListener { openCategoriesManager() }
        btnRefresh.setOnClickListener { loadData(true) }
        btnPosterDec.setOnClickListener { tileScale = (tileScale - 10).coerceIn(60, 150); persistSettings(); renderLanes(false) }
        btnPosterInc.setOnClickListener { tileScale = (tileScale + 10).coerceIn(60, 150); persistSettings(); renderLanes(false) }
        btnFontDec.setOnClickListener { fontScale = (fontScale - 10).coerceIn(75, 175); persistSettings(); renderLanes(false) }
        btnFontInc.setOnClickListener { fontScale = (fontScale + 10).coerceIn(75, 175); persistSettings(); renderLanes(false) }

        loadData(false)
        return root
    }

    private class PosterTileAdapter(
        private val items: List<UiMediaItem>,
        private val categoryLabel: String,
        private val rowId: String,
        private val isWatchedRow: Boolean,
        private val isFavRow: Boolean,
        private val showOpenAllTile: Boolean,
        private val rowTotal: Int,
        private val tileW: Int,
        private val posterH: Int,
        private val tileH: Int,
        private val fontScale: Int,
        private val progressMap: Map<String, Float>,
        private val seriesBadges: Map<String, String>,
        private val newEpLabels: Map<String, String>,
        private val cb: Callbacks,
        private val onOpenAll: () -> Unit,
        private val onTileFocused: (Int) -> Unit,
        private val onFavToggled: (UiMediaItem) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(position: Int): Int = if (position < items.size) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            val t = ThemeEngine.tokens
            if (viewType == 1) {
                val moreCard = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = ThemeEngine.cardSelector(ctx)
                    setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10))
                    isFocusable = true
                    isFocusableInTouchMode = false
                    layoutParams = RecyclerView.LayoutParams(tileW, tileH).apply {
                        marginEnd = dp(ctx, 10)
                    }
                }
                moreCard.addView(UiIcons.makeIconView(ctx, R.drawable.ic_ui_chevron_right, 28, t.accent))
                moreCard.addView(TextView(ctx).apply {
                    id = ID_TITLE
                    setTextColor(t.text)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * (fontScale / 100f))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(ctx, 8), 0, 0)
                })
                return object : RecyclerView.ViewHolder(moreCard) {}
            }

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = ThemeEngine.cardSelector(ctx)
                setPadding(dp(ctx, 5), dp(ctx, 5), dp(ctx, 5), dp(ctx, 6))
                isFocusable = true
                isFocusableInTouchMode = false
                layoutParams = RecyclerView.LayoutParams(tileW, tileH).apply {
                    marginEnd = dp(ctx, 10)
                }
            }
            val posterBox = FrameLayout(ctx)
            val iv = ImageView(ctx).apply {
                id = ID_IMG
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val ratingTv = TextView(ctx).apply {
                id = ID_RATING
                setTextColor(Color.WHITE)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                background = pillBg(ctx, Color.parseColor("#CC0F172A"))
                setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1))
                visibility = View.GONE
            }
            val qualTv = TextView(ctx).apply {
                id = ID_QUALITY
                setTextColor(Color.WHITE)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                background = pillBg(ctx, ThemeEngine.blendAlpha(t.accent, 0.85f))
                setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1))
                visibility = View.GONE
            }
            val badgeTv = TextView(ctx).apply {
                id = ID_BADGE
                setTextColor(Color.WHITE)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                background = pillBg(ctx, Color.parseColor("#CC0F172A"))
                setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1))
                visibility = View.GONE
            }
            val starIv = UiIcons.makeIconView(ctx, R.drawable.ic_ui_star_filled, 13, Color.parseColor("#FFFFD166")).apply {
                id = ID_STAR
                background = pillBg(ctx, Color.parseColor("#AA000000"))
                setPadding(dp(ctx, 3), dp(ctx, 3), dp(ctx, 3), dp(ctx, 3))
                visibility = View.GONE
            }
            val progTrack = FrameLayout(ctx).apply {
                id = ID_PROG_WRAP
                setBackgroundColor(ThemeEngine.progressColors().first)
                visibility = View.GONE
            }
            val progFill = View(ctx).apply {
                id = ID_PROG_FILL
                setBackgroundColor(ThemeEngine.progressColors().second)
            }
            progTrack.addView(progFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))

            posterBox.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            posterBox.addView(ratingTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                topMargin = dp(ctx, 4); marginStart = dp(ctx, 4)
            })
            posterBox.addView(starIv, FrameLayout.LayoutParams(dp(ctx, 19), dp(ctx, 19), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(ctx, 4); marginEnd = dp(ctx, 4)
            })
            posterBox.addView(qualTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                bottomMargin = dp(ctx, 6); marginStart = dp(ctx, 4)
            })
            posterBox.addView(badgeTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = dp(ctx, 6); marginEnd = dp(ctx, 4)
            })
            posterBox.addView(progTrack, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 4), Gravity.BOTTOM))

            val titleTv = TextView(ctx).apply {
                id = ID_TITLE
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * (fontScale / 100f))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(ctx, 2), dp(ctx, 4), dp(ctx, 2), 0)
            }
            val subTv = TextView(ctx).apply {
                id = ID_SUB
                setTextColor(t.text3)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * (fontScale / 100f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(ctx, 2), 0, dp(ctx, 2), 0)
            }
            card.addView(posterBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, posterH - dp(ctx, 10)))
            card.addView(titleTv)
            card.addView(subTv)
            return object : RecyclerView.ViewHolder(card) {}
        }

        override fun getItemCount(): Int = items.size + if (showOpenAllTile) 1 else 0

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (position >= items.size) {
                val tv = holder.itemView.findViewById<TextView>(ID_TITLE)
                tv.text = "$categoryLabel\n($rowTotal)"
                holder.itemView.setOnFocusChangeListener { _, has -> if (has) onTileFocused(position) }
                holder.itemView.setOnClickListener { onOpenAll() }
                return
            }
            val item = items[position]
            val card = holder.itemView
            val iv = card.findViewById<ImageView>(ID_IMG)
            val ratingTv = card.findViewById<TextView>(ID_RATING)
            val qualTv = card.findViewById<TextView>(ID_QUALITY)
            val badgeTv = card.findViewById<TextView>(ID_BADGE)
            val starIv = card.findViewById<ImageView>(ID_STAR)
            val progWrap = card.findViewById<FrameLayout>(ID_PROG_WRAP)
            val progFill = card.findViewById<View>(ID_PROG_FILL)
            val titleTv = card.findViewById<TextView>(ID_TITLE)
            val subTv = card.findViewById<TextView>(ID_SUB)

            titleTv.text = item.cleanTitle
            val subParts = mutableListOf<String>()
            if (item.year.isNotEmpty()) subParts.add(item.year)
            if (item.country.isNotEmpty()) subParts.add(item.country.substringBefore(',').trim())
            else if (item.group.isNotEmpty()) subParts.add(item.group)
            subTv.text = subParts.joinToString(" · ")

            ratingTv.text = item.rating
            ratingTv.visibility = if (item.rating.isNotEmpty()) View.VISIBLE else View.GONE

            qualTv.text = item.quality
            qualTv.visibility = if (item.quality.isNotEmpty()) View.VISIBLE else View.GONE
            if (item.quality.isNotEmpty()) {
                val isLowQ = LOW_Q_RE.containsMatchIn(item.quality)
                val qBg = if (isLowQ) ThemeEngine.blendAlpha(ThemeEngine.tokens.danger, 0.9f)
                else ThemeEngine.blendAlpha(ThemeEngine.tokens.accent, 0.85f)
                qualTv.background = pillBg(card.context, qBg)
            }

            val nk = favoriteNameKey(item.cleanTitle)
            val cidClean = item.raw.optString("cardId", "").removePrefix("novinki:")
            val newEpRaw = newEpLabels[item.id]
                ?: newEpLabels[item.url]
                ?: (if (cidClean.isNotEmpty()) newEpLabels[cidClean] else null)
                ?: (if (nk.isNotEmpty()) newEpLabels["name:$nk"] else null)
                .orEmpty()
            val seriesBadge = if (newEpRaw.isNotEmpty()) {
                card.context.getString(R.string.series_new_ep_badge_fmt, newEpRaw)
            } else {
                seriesBadges[item.id]
                    ?: seriesBadges[item.url]
                    ?: (if (cidClean.isNotEmpty()) seriesBadges[cidClean] else null)
                    ?: (if (nk.isNotEmpty()) seriesBadges["name:$nk"] else null)
                    ?: item.badge
            }
            badgeTv.text = seriesBadge
            badgeTv.background = pillBg(
                card.context,
                if (newEpRaw.isNotEmpty()) ThemeEngine.blendAlpha(ThemeEngine.tokens.accent, 0.92f)
                else Color.parseColor("#CC0F172A"),
            )
            badgeTv.visibility = if (seriesBadge.isNotEmpty()) View.VISIBLE else View.GONE
            starIv.visibility = if (item.isFavorite) View.VISIBLE else View.GONE

            val prog = progressMap[item.id]
                ?: progressMap[item.url]
                ?: progressMap[item.cardUrl]
                ?: (if (nk.isNotEmpty()) progressMap["name:$nk"] else null)
                ?: 0f
            if (prog > 0.01f) {
                progWrap.visibility = View.VISIBLE
                progWrap.post {
                    val w = progWrap.width
                    if (w > 0) {
                        progFill.layoutParams = FrameLayout.LayoutParams((w * prog.coerceIn(0f, 1f)).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
                    }
                }
            } else {
                progWrap.visibility = View.GONE
            }

            PosterLoader.load(iv, item.logo, tileW, posterH)
            card.setOnFocusChangeListener { _, has -> if (has) onTileFocused(position) }
            card.setOnClickListener {
                onTileFocused(position)
                if (isWatchedRow) {
                    cb.onOpenWatched(item)
                } else if (isFavRow && item.kind != "page") {
                    cb.onOpenItem(item, listOf(item), categoryLabel)
                } else {
                    cb.onOpenItem(item, items, categoryLabel)
                }
            }
            card.setOnLongClickListener {
                onFavToggled(item)
                true
            }
        }
    }

    private val LOW_Q_RE = Regex("""\b(TS|TC|CAM|CAMRip|TeleSync|SCR|DVDSCR|Экранка)\b""", RegexOption.IGNORE_CASE)
    private const val ID_IMG = 0x51001
    private const val ID_RATING = 0x51002
    private const val ID_QUALITY = 0x51003
    private const val ID_BADGE = 0x51004
    private const val ID_STAR = 0x51005
    private const val ID_PROG_WRAP = 0x51006
    private const val ID_PROG_FILL = 0x51007
    private const val ID_TITLE = 0x51008
    private const val ID_SUB = 0x51009

    /**
     * Vertical scroll container for Home Vitrine with webOS-parity sticky row snapping:
     * suppresses Android ScrollView's default partial child auto-scroll in Grid mode so every
     * category row snaps cleanly to the top (or bottom at the end of the page) with full header + posters.
     */
    private class StickyHomeScrollView(context: Context) : ScrollView(context) {
        var disableAutoScrollOnFocus: Boolean = false
        private var scrollAnim: ObjectAnimator? = null

        override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean {
            if (disableAutoScrollOnFocus) return false
            return super.requestChildRectangleOnScreen(child, rectangle, immediate)
        }

        fun animateScrollToY(targetY: Int, instant: Boolean) {
            scrollAnim?.cancel()
            scrollAnim = null
            if (instant || scrollY == targetY) {
                scrollTo(0, targetY)
                return
            }
            scrollAnim = ObjectAnimator.ofInt(this, "scrollY", scrollY, targetY).apply {
                duration = 190L
                interpolator = DecelerateInterpolator(1.6f)
                start()
            }
        }
    }

    /**
     * Horizontal swimlane RecyclerView that strictly locks DPAD_LEFT/DPAD_RIGHT at the first/last
     * poster (never escaping vertically to neighboring rows) and delegates DPAD_UP/DPAD_DOWN to
     * deterministic row-to-row navigation with sticky vertical snapping.
     */
    private class SwimlaneRecyclerView(context: Context) : RecyclerView(context) {
        var onMoveVertical: ((deltaRow: Int, anchorCenterX: Int) -> Boolean)? = null

        private fun isDescendant(view: View?): Boolean {
            var cur: View? = view
            while (cur != null) {
                if (cur === this) return true
                cur = cur.parent as? View
            }
            return false
        }

        private fun moveHorizontal(delta: Int): Boolean {
            val focused = findFocus() ?: return false
            val itemView = findContainingItemView(focused) ?: return false
            val pos = getChildAdapterPosition(itemView)
            val total = adapter?.itemCount ?: 0
            if (pos == NO_POSITION || total <= 0) return true
            val targetPos = pos + delta
            // Strictly lock focus at the left/right edges of the row — never jump up or down!
            if (targetPos < 0 || targetPos >= total) return true

            val existing = findViewHolderForAdapterPosition(targetPos)?.itemView
            if (existing != null) {
                existing.requestFocus()
                return true
            }
            scrollToPosition(targetPos)
            post {
                findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
            }
            return true
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> return moveHorizontal(-1)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> return moveHorizontal(+1)
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        val itemView = findFocus()?.let { findContainingItemView(it) }
                        val cx = if (itemView != null) itemView.left + itemView.width / 2 else -1
                        if (onMoveVertical?.invoke(-1, cx) == true) return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val itemView = findFocus()?.let { findContainingItemView(it) }
                        val cx = if (itemView != null) itemView.left + itemView.width / 2 else -1
                        if (onMoveVertical?.invoke(+1, cx) == true) return true
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }

        override fun focusSearch(focused: View, direction: Int): View? {
            if (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT) {
                val itemView = findContainingItemView(focused)
                val pos = if (itemView != null) getChildAdapterPosition(itemView) else NO_POSITION
                val total = adapter?.itemCount ?: 0
                if (direction == View.FOCUS_LEFT && pos <= 0) return focused
                if (direction == View.FOCUS_RIGHT && (total <= 0 || pos >= total - 1)) return focused
                val candidate = super.focusSearch(focused, direction)
                return if (candidate != null && isDescendant(candidate)) candidate else focused
            }
            if (direction == View.FOCUS_UP || direction == View.FOCUS_DOWN) {
                return focused
            }
            return super.focusSearch(focused, direction)
        }
    }

    private fun pillBg(ctx: android.content.Context, color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(ctx, 4).toFloat()
    }

    private fun dp(ctx: android.content.Context, v: Int): Int = FocusTrapDialog.dp(ctx, v)
}
