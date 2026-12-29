package com.sergplayer.lite.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.PosterLoader
import com.sergplayer.lite.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Full WebOS-parity port of `aSergPlayer4/app/src/ui/screens/Portal.tsx`:
 *  - Non-destructive in-place updates (font/poster/tile scale, sort, source filter, ★ favorite,
 *    streaming cardSearch, `/online`, and pagination append NEVER destroy toolbar focus or scroll).
 *  - Full focus & scroll restoration in BOTH Grid and List modes.
 *  - Streaming searcher-by-searcher `cardSearch` with per-card session cache (MAX 60).
 *  - In-place append pagination with infinite-scroll focus trigger (no duplicate breadcrumbs).
 *  - Rating (`КП 7.5`) + quality (`1080p`/`TS`) badges + dynamic tile scale (`-100%+`) in Grid mode.
 *  - Live batch EPG now/next + progress bar on IPTV channel rows.
 *  - Humor similar-release focus restoration + `keepTorrentMeta` per AGENTS.md.
 *  - Bottom «Найти ещё» shown ONLY when `card.canSearchMore == true`.
 *  - Strict AGENTS.md layout rules (Row 2 aligned, count strictly below Row 2, filter buttons only).
 */
object PortalScreen {

    data class Config(
        val title: String,
        val url: String,
        val sourceType: String,
        val items: List<UiMediaItem>,
        val nextPageUrl: String?,
        val forceList: Boolean,
        val pageDescription: String,
        val pagePoster: String,
        val catalogMode: String,
        val catalogFontScale: Int,
        val descriptionFontScale: Int,
        val descriptionPosterScale: Int,
        val tileScale: Int = 100,
        val timezoneOffset: Int = 0,
        val warnings: List<String> = emptyList(),
        val breadcrumbs: List<Pair<String, () -> Unit>> = emptyList(),
        val card: UiCardContext? = null,
        val watchProgressByKey: Map<String, Float> = emptyMap(),
        val sorts: List<UiSortOption> = emptyList(),
        val sort: String = "",
        val sortParam: String = "sort",
        val sortToggle: Boolean = false,
        val controls: List<UiPortalControl> = emptyList(),
        val pageEpgUrl: String = "",
        val initialGroup: String = "",
        val initialSortAsc: Boolean = true,
        val initialFocusIndex: Int = 0,
        val initialSimilarItems: List<UiMediaItem> = emptyList(),
        val allowDeleteItem: Boolean = false,
        val showTopHeader: Boolean = true,
    )

    private val posterInfoCache = LruCache<String, Pair<String, String>>(500)
    private val posterInfoFailed = mutableSetOf<String>()
    private val cardSearchSessionCache = LruCache<String, List<UiMediaItem>>(60)
    private val LOW_Q_RE = Regex("""\b(TS|TC|CAM|CAMRip|TeleSync|SCR|DVDSCR|Экранка)\b""", RegexOption.IGNORE_CASE)

    data class Callbacks(
        val onBack: () -> Unit,
        val onRefresh: () -> Unit,
        val onItemClick: (UiMediaItem, List<UiMediaItem>) -> Unit,
        val onToggleFavorite: (UiMediaItem, (Boolean) -> Unit) -> Unit,
        val onDeleteItem: ((UiMediaItem, () -> Unit) -> Unit)? = null,
        val onFindMore: (UiMediaItem?) -> Unit,
        val onSearchQuery: (String) -> Unit,
        val onModeChanged: (String) -> Unit,
        val onScalesChanged: (catFont: Int, descFont: Int, posterScale: Int, tileScale: Int) -> Unit,
        val onRequestTopMenu: () -> Unit,
        val onStateSnapshot: (
            items: List<UiMediaItem>,
            nextUrl: String?,
            group: String,
            sortAsc: Boolean,
            focusIndex: Int,
            similarItems: List<UiMediaItem>,
            cardMeta: UiMediaItem?,
        ) -> Unit = { _, _, _, _, _, _, _ -> },
        val onOpenSimilarCard: (UiMediaItem) -> Unit = {},
        val onNavigateUrl: (url: String, title: String, replace: Boolean) -> Unit = { _, _, _ -> },
        val onPlayTrailers: (List<com.sergplayer.lite.player.ResolvedTrailer>, UiMediaItem?) -> Unit = { _, _ -> },
    )

    class ExternalController {
        internal var appendFn: ((List<UiMediaItem>) -> Unit)? = null
        fun appendItems(items: List<UiMediaItem>) {
            appendFn?.invoke(items)
        }
    }

    fun build(
        activity: Activity,
        scope: CoroutineScope,
        cfg: Config,
        cb: Callbacks,
        externalController: ExternalController? = null,
    ): View {
        val t = ThemeEngine.tokens
        var mode = if (cfg.forceList) "list" else cfg.catalogMode
        var catFont = cfg.catalogFontScale.coerceIn(75, 175)
        var descFont = cfg.descriptionFontScale.coerceIn(75, 175)
        var posterScale = cfg.descriptionPosterScale.coerceIn(60, 160)
        var tileScale = cfg.tileScale.coerceIn(60, 150)

        val currentItems = cfg.items.toMutableList()
        // Hydrate any cached cardSearch items for this card URL
        if (cfg.card != null) {
            cardSearchSessionCache.get(cfg.url)?.let { cached ->
                val seen = currentItems.map { itemDedupeKey(it) }.toMutableSet()
                for (it in cached) {
                    if (it.url.isNotEmpty() && seen.add(itemDedupeKey(it))) currentItems.add(it)
                }
            }
        }

        var cardMeta: UiMediaItem? = cfg.card?.meta
        var currentNextUrl: String? = cfg.nextPageUrl
        var activeGroup = cfg.initialGroup
        var inPageFilter = ""
        var sortAsc = cfg.initialSortAsc
        var sortMode = "default"
        var lastFocusIdx = cfg.initialFocusIndex
        var bgStatusText = ""
        var searchingMore = false
        var searchingTrailer = false
        var trailerJob: kotlinx.coroutines.Job? = null
        var loadingMorePage = false
        var loadingSimilar = false
        var similarNextYear = Calendar.getInstance().get(Calendar.YEAR)
        val similarItems = cfg.initialSimilarItems.toMutableList()
        var onlineAutoLoaded = false
        var missingAutoLaunched = false
        var wasShowingSimilar = false
        val loadedNextUrls = mutableSetOf<String>()
        var epgByKey: Map<String, JSONArray> = emptyMap()
        var epgIconByKey: Map<String, String> = emptyMap()

        val isHumorCard = cfg.card != null && (
            cfg.card.query.optString("catalogKind").equals("humor", ignoreCase = true) ||
                cfg.url.startsWith("novinki://item/humor/", ignoreCase = true)
            )
        val hasStaticCard = cfg.card != null

        fun computeFiltered(): List<UiMediaItem> {
            val base = currentItems.filter { it ->
                val grpOk = activeGroup.isEmpty() || it.group == activeGroup
                val fltOk = inPageFilter.isEmpty() ||
                    it.name.contains(inPageFilter, ignoreCase = true) ||
                    it.origTitle.contains(inPageFilter, ignoreCase = true) ||
                    it.group.contains(inPageFilter, ignoreCase = true)
                grpOk && fltOk
            }
            val isDetailList = !hasStaticCard && (cfg.forceList || currentItems.any { it.kind == "live" })
            val hasServerSorts = cfg.sorts.isNotEmpty()
            return when {
                sortMode == "name_asc" || sortMode == "name" -> base.sortedWith { a, b -> naturalCompare(a.cleanTitle, b.cleanTitle) }
                sortMode == "name_desc" -> base.sortedWith { a, b -> naturalCompare(b.cleanTitle, a.cleanTitle) }
                sortMode == "seeds" -> base.sortedByDescending { it.seeds }
                sortMode == "year" -> base.sortedByDescending { it.year }
                sortMode == "natural" || (mode == "list" && isDetailList && !hasServerSorts && base.size > 1 && sortMode == "default") -> {
                    sortItemsNaturally(base, ascending = sortAsc)
                }
                else -> base
            }
        }

        var filtered = computeFiltered()
        var selectedItem: UiMediaItem? = filtered.getOrNull(lastFocusIdx) ?: filtered.firstOrNull()

        fun releaseInfoFor(row: UiMediaItem?): UiReleaseInfo? {
            if (!hasStaticCard) return null
            return UiReleaseInfo(
                totalCount = filtered.size,
                sourceGroup = row?.group.orEmpty(),
                quality = row?.quality.orEmpty(),
                size = row?.size.orEmpty(),
                seeds = row?.seeds ?: -1,
                leeches = row?.leeches ?: -1,
                translation = row?.translation.orEmpty(),
            )
        }

        fun progressOf(item: UiMediaItem): Float {
            if (item.kind == "live") return 0f
            val nk = favoriteNameKey(item.cleanTitle)
            return cfg.watchProgressByKey[item.url]
                ?: cfg.watchProgressByKey[item.id]
                ?: cfg.watchProgressByKey[item.detailUrl]
                ?: cfg.watchProgressByKey[item.cardUrl]
                ?: (if (nk.isNotEmpty()) cfg.watchProgressByKey["name:$nk"] else null)
                ?: 0f
        }

        fun pushSnapshot() {
            cb.onStateSnapshot(currentItems.toList(), currentNextUrl, activeGroup, sortAsc, lastFocusIdx, similarItems.toList(), cardMeta)
        }

        fun appendIncoming(incoming: List<UiMediaItem>, cacheForCard: Boolean = false): Int {
            val seen = currentItems.map { itemDedupeKey(it) }.toMutableSet()
            var added = 0
            for (it in incoming) {
                if (it.url.isEmpty()) continue
                val key = itemDedupeKey(it)
                if (seen.add(key)) {
                    currentItems.add(it)
                    added++
                }
            }
            if (cacheForCard && cfg.card != null && currentItems.isNotEmpty()) {
                cardSearchSessionCache.put(cfg.url, currentItems.toList())
            }
            if (added > 0) {
                filtered = computeFiltered()
                if (selectedItem == null) selectedItem = filtered.firstOrNull()
                pushSnapshot()
            }
            return added
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(activity, 16), dp(activity, if (cfg.showTopHeader) 2 else 6), dp(activity, 16), dp(activity, 8))
        }

        val upKey = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                cb.onRequestTopMenu()
                return@OnKeyListener true
            }
            false
        }

        // ── Row 1: Compact sub-header with Outlined Back + Clickable Breadcrumbs + BgChip ──
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            clipChildren = false
            clipToPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 1), 0, dp(activity, 2))
        }
        val btnBack = UiIcons.makeOutlinedBackButton(
            activity,
            label = activity.getString(R.string.common_back),
            textSizeSp = 12.5f,
        ).apply {
            setOnKeyListener(upKey)
            setOnClickListener { cb.onBack() }
        }
        topBar.addView(btnBack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_VERTICAL
        })

        val titleContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 8), 0, dp(activity, 8), 0)
        }
        if (cfg.breadcrumbs.size > 1) {
            cfg.breadcrumbs.forEachIndexed { idx, (label, onClick) ->
                val isLast = idx == cfg.breadcrumbs.lastIndex
                if (idx > 0) {
                    titleContainer.addView(TextView(activity).apply {
                        text = "›"
                        setTextColor(t.text3)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        includeFontPadding = false
                        setPadding(dp(activity, 5), 0, dp(activity, 5), 0)
                    })
                }
                if (isLast) {
                    titleContainer.addView(TextView(activity).apply {
                        text = label
                        setTextColor(t.text)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        includeFontPadding = false
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                } else {
                    titleContainer.addView(TextView(activity).apply {
                        text = label
                        setTextColor(t.text2)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        includeFontPadding = false
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        isFocusable = true
                        isFocusableInTouchMode = false
                        isClickable = true
                        setPadding(dp(activity, 2), dp(activity, 1), dp(activity, 2), dp(activity, 1))
                        setOnFocusChangeListener { v, hasFocus ->
                            val tv = v as TextView
                            tv.setTextColor(if (hasFocus) t.accent else t.text2)
                            tv.paintFlags = if (hasFocus) {
                                tv.paintFlags or Paint.UNDERLINE_TEXT_FLAG
                            } else {
                                tv.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
                            }
                        }
                        setOnKeyListener(upKey)
                        setOnClickListener { onClick() }
                    })
                }
            }
        } else {
            titleContainer.addView(TextView(activity).apply {
                text = cfg.title
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        topBar.addView(titleContainer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        })

        val bgChip = TextView(activity).apply {
            setTextColor(t.accent)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            includeFontPadding = false
            background = ThemeEngine.chipDrawable(activity, ThemeEngine.blendAlpha(t.accent, 0.16f), t.accent)
            setPadding(dp(activity, 7), dp(activity, 1), dp(activity, 7), dp(activity, 1))
            visibility = View.GONE
        }
        topBar.addView(bgChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginEnd = dp(activity, 6)
        })

        // Live mutable UI handles updated IN-PLACE without destroying focus!
        var activeCountTv: TextView? = null
        var activeDescPanel: DescriptionPanelView? = null
        var activeFavBtn: FrameLayout? = null
        var activeSourceDropBtn: View? = null
        var activeFindMoreBtn: View? = null
        var activeSimBtn: View? = null
        var activeGridAdapter: PortalGridAdapter? = null
        var activeGridRv: RecyclerView? = null
        var activeListAdapter: PortalListAdapter? = null
        var activeListRv: RecyclerView? = null
        var activeEmptyTv: TextView? = null
        var activeControlsSignature = ""

        lateinit var rebuildFullBody: (restoreFocus: Boolean) -> Unit
        lateinit var refreshDataInPlace: () -> Unit
        var gridEnrichJob: kotlinx.coroutines.Job? = null
        val posterRetryCounts = mutableMapOf<String, Int>()
        val posterInFlight = mutableSetOf<String>()
        val posterProcessed = mutableSetOf<String>()

        fun scheduleGridPosterEnrichment() {
            if (mode != "grid") return
            if (gridEnrichJob?.isActive == true) return
            val rv = activeGridRv ?: return
            gridEnrichJob = scope.launch {
                while (mode == "grid" && root.isAttachedToWindow && activeGridRv === rv) {
                    val snapshot = filtered.toList()
                    val anchor = lastFocusIdx.coerceIn(0, (snapshot.size - 1).coerceAtLeast(0))
                    val batch = snapshot.indices
                        .filter { idx ->
                            val it = snapshot[idx]
                            val target = it.detailUrl.ifBlank { it.url }
                            val cKey = "${it.parserId}:$target"
                            it.kind == "page" &&
                                it.logo.isEmpty() &&
                                !posterProcessed.contains(cKey) &&
                                !posterInfoFailed.contains(cKey) &&
                                !posterInFlight.contains(cKey) &&
                                (posterRetryCounts[cKey] ?: 0) < 2 &&
                                !it.url.startsWith("novinki://", ignoreCase = true) &&
                                !it.url.startsWith("local://", ignoreCase = true) &&
                                !it.url.startsWith("search://", ignoreCase = true) &&
                                !it.url.startsWith("magnet:", ignoreCase = true) &&
                                !it.url.startsWith("rutor://browse", ignoreCase = true) &&
                                !it.url.startsWith("torrentkino://films", ignoreCase = true) &&
                                !it.url.startsWith("torrentkino://series", ignoreCase = true) &&
                                !it.url.startsWith("torrentkino://popular", ignoreCase = true) &&
                                !it.url.startsWith("filmix://list", ignoreCase = true) &&
                                !it.url.startsWith("nnm://catalog", ignoreCase = true) &&
                                !it.url.startsWith("liftw://catalog", ignoreCase = true) &&
                                !it.url.startsWith("freetv://", ignoreCase = true)
                        }
                        .sortedBy { kotlin.math.abs(it - anchor) }
                        .take(6)
                        .map { snapshot[it] }
                    if (batch.isEmpty()) break

                    // Apply already-cached items immediately without RPC (and mark processed so we NEVER re-loop!)
                    val toFetch = mutableListOf<UiMediaItem>()
                    var anyCachedPatched = false
                    for (it in batch) {
                        val target = it.detailUrl.ifBlank { it.url }
                        val cKey = "${it.parserId}:$target"
                        val cached = posterInfoCache.get(cKey)
                        if (cached != null) {
                            posterProcessed.add(cKey)
                            if (cached.first.isEmpty()) {
                                posterInfoFailed.add(cKey)
                            }
                            if (cached.first.isNotEmpty() || cached.second.isNotEmpty()) {
                                val updated = it.copy(
                                    logo = it.logo.ifBlank { cached.first },
                                    quality = it.quality.ifBlank { cached.second },
                                )
                                val mainIdx = currentItems.indexOfFirst { c -> c.id == it.id && c.url == it.url }
                                if (mainIdx >= 0) currentItems[mainIdx] = updated
                                activeGridAdapter?.patchItemByUrl(it.url, updated)
                                anyCachedPatched = true
                            }
                        } else {
                            posterInFlight.add(cKey)
                            toFetch.add(it)
                        }
                    }
                    if (anyCachedPatched) {
                        filtered = computeFiltered()
                    }
                    if (toFetch.isEmpty()) {
                        yield()
                        continue
                    }

                    val reqArr = JSONArray()
                    for (it in toFetch) {
                        val o = JSONObject().put("url", it.url)
                        if (it.parserId.isNotEmpty()) o.put("parserId", it.parserId)
                        if (it.detailUrl.isNotEmpty()) o.put("detailUrl", it.detailUrl)
                        reqArr.put(o)
                    }
                    val resp = CoreBridge.call("catalog.batchItemInfo", JSONObject().put("items", reqArr))
                    val data = CoreBridge.optDataObject(resp)
                    if (!root.isAttachedToWindow || activeGridRv !== rv) {
                        for (it in toFetch) posterInFlight.remove("${it.parserId}:${it.detailUrl.ifBlank { it.url }}")
                        break
                    }
                    var anyPatched = false
                    for (it in toFetch) {
                        val target = it.detailUrl.ifBlank { it.url }
                        val cKey = "${it.parserId}:$target"
                        posterInFlight.remove(cKey)
                        val obj = data.optJSONObject(it.url)
                        if (obj == null) {
                            val nextRetries = (posterRetryCounts[cKey] ?: 0) + 1
                            posterRetryCounts[cKey] = nextRetries
                            if (nextRetries >= 2) posterProcessed.add(cKey)
                            continue
                        }
                        posterProcessed.add(cKey)
                        val logo = obj.optString("logo", "").ifBlank { obj.optString("poster", "") }
                        val q = obj.optString("quality", "")
                        if (logo.isEmpty()) {
                            posterInfoFailed.add(cKey)
                        } else {
                            posterInfoCache.put(cKey, logo to q)
                        }
                        if (logo.isNotEmpty() || q.isNotEmpty()) {
                            val updated = it.copy(
                                logo = it.logo.ifBlank { logo },
                                quality = it.quality.ifBlank { q },
                            )
                            val mainIdx = currentItems.indexOfFirst { c -> c.id == it.id && c.url == it.url }
                            if (mainIdx >= 0) currentItems[mainIdx] = updated
                            activeGridAdapter?.patchItemByUrl(it.url, updated)
                            anyPatched = true
                        }
                    }
                    if (anyPatched) filtered = computeFiltered()
                }
            }
        }

        fun updateBgBadge(msg: String) {
            bgStatusText = msg
            bgChip.text = msg
            bgChip.visibility = if (msg.isNotEmpty()) View.VISIBLE else View.GONE
            if (activeEmptyTv != null && filtered.isEmpty() && similarItems.isEmpty()) {
                activeEmptyTv?.text = if (msg.isNotEmpty()) msg else activity.getString(R.string.portal_no_sources_yet)
            }
        }

        val btnMode = UiIcons.makeIconOnlyButton(
            activity,
            iconRes = if (mode == "grid") R.drawable.ic_ui_list else R.drawable.ic_ui_grid,
            widthDp = UiIcons.HEIGHT_ROW2_DP,
            heightDp = UiIcons.HEIGHT_ROW2_DP,
            iconSizeDp = 16,
            contentDesc = activity.getString(if (mode == "grid") R.string.common_mode_list else R.string.common_mode_grid),
        ).apply {
            visibility = if (cfg.forceList) View.GONE else View.VISIBLE
        }

        val btnRefresh = UiIcons.makeIconOnlyButton(
            activity,
            iconRes = R.drawable.ic_ui_refresh,
            widthDp = UiIcons.HEIGHT_ROW2_DP,
            heightDp = UiIcons.HEIGHT_ROW2_DP,
            iconSizeDp = 16,
            contentDesc = activity.getString(R.string.common_refresh),
        ).apply {
            setOnClickListener { cb.onRefresh() }
        }

        if (cfg.showTopHeader) {
            root.addView(topBar)
        }

        // Optional warnings banner (matches webOS Portal.tsx)
        if (cfg.warnings.isNotEmpty()) {
            root.addView(TextView(activity).apply {
                text = cfg.warnings.joinToString(" · ")
                setTextColor(t.warn)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                background = ThemeEngine.chipDrawable(activity, ThemeEngine.blendAlpha(t.warn, 0.14f), t.warn)
                setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(activity, 6)
            })
        }

        // ── Row 2: Scrollable LEFT controls + Pinned RIGHT description/fav controls ──
        val controlsRowOuter = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 4))
        }
        val leftControlsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
        }
        val leftControlsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        leftControlsScroll.addView(leftControlsRow)
        val rightControlsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        controlsRowOuter.addView(leftControlsScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controlsRowOuter.addView(rightControlsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(activity, 8)
        })
        root.addView(controlsRowOuter)

        val chipBarHost = FrameLayout(activity)
        root.addView(chipBarHost)

        val bodyHost = FrameLayout(activity)
        root.addView(bodyHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fun applyFavoriteLocally(target: UiMediaItem, added: Boolean) {
            val nk = favoriteNameKey(target.cleanTitle)
            fun matches(it: UiMediaItem): Boolean {
                if (it.id == target.id || it.url == target.url) return true
                val ink = favoriteNameKey(it.cleanTitle)
                return nk.isNotEmpty() && ink == nk
            }
            for (i in currentItems.indices) {
                if (matches(currentItems[i])) currentItems[i] = currentItems[i].copy(isFavorite = added)
            }
            cardMeta = cardMeta?.let { m -> if (matches(m)) m.copy(isFavorite = added) else m }
            selectedItem = selectedItem?.let { s -> if (matches(s)) s.copy(isFavorite = added) else s }
            filtered = computeFiltered()
            activeGridAdapter?.updateItems(filtered)
            activeListAdapter?.updateRows(buildDisplayRows(filtered, similarItems))
            val favState = (if (hasStaticCard) cardMeta else selectedItem)?.isFavorite == true
            activeDescPanel?.setFavoriteBadge(favState)
            activeFavBtn?.let { fb ->
                UiIcons.setButtonIcon(
                    fb,
                    if (favState) R.drawable.ic_ui_star_filled else R.drawable.ic_ui_star,
                    tintOverride = if (favState) Color.parseColor("#FFFFD166") else null,
                )
            }
            pushSnapshot()
        }

        fun loadMoreNextPage(hops: Int = 0) {
            val nextUrl = currentNextUrl ?: return
            if (loadingMorePage || nextUrl.endsWith("/online", ignoreCase = true)) return
            if (!loadedNextUrls.add(nextUrl)) {
                currentNextUrl = null
                return
            }
            loadingMorePage = true
            updateBgBadge(activity.getString(R.string.common_loading))
            scope.launch {
                val resp = CoreBridge.call(
                    "catalog.load",
                    JSONObject().put("url", nextUrl).put("root", false).put("sourceType", cfg.sourceType),
                )
                loadingMorePage = false
                if (!root.isAttachedToWindow) return@launch
                updateBgBadge("")
                if (resp.optBoolean("ok")) {
                    val data = CoreBridge.optDataObject(resp)
                    val incoming = UiMediaItem.listFromJson(data.optJSONArray("items") ?: JSONArray())
                    val newNext = data.optString("nextPageUrl", "").ifBlank { null }
                    currentNextUrl = if (newNext != nextUrl && newNext !in loadedNextUrls) newNext else null
                    val added = appendIncoming(incoming)
                    pushSnapshot()
                    if (added > 0) {
                        refreshDataInPlace()
                    } else if (currentNextUrl != null && hops < 2) {
                        loadMoreNextPage(hops + 1)
                    } else {
                        currentNextUrl = null
                    }
                }
            }
        }

        // Streaming searcher-by-searcher cardSearch (matches webOS card-search-service.ts)
        fun runStreamingCardSearch(queryObj: JSONObject, resourceCodes: List<String>?, isManualMore: Boolean) {
            scope.launch {
                val listPayload = JSONObject()
                if (!resourceCodes.isNullOrEmpty()) listPayload.put("resourceCodes", JSONArray(resourceCodes))
                val sResp = CoreBridge.call("catalog.listCardSearchers", listPayload)
                val searchers = CoreBridge.optDataArray(sResp)
                var totalAdded = 0
                if (searchers.length() == 0) {
                    // Fallback to combined RPC if list empty
                    val payload = JSONObject().put("query", queryObj)
                    if (!resourceCodes.isNullOrEmpty()) payload.put("resourceCodes", JSONArray(resourceCodes))
                    val r = CoreBridge.call("catalog.cardSearch", payload)
                    if (root.isAttachedToWindow) {
                        totalAdded += appendIncoming(UiMediaItem.listFromJson(CoreBridge.optDataArray(r)), cacheForCard = true)
                        if (totalAdded > 0) refreshDataInPlace()
                    }
                } else {
                    for (i in 0 until searchers.length()) {
                        if (!root.isAttachedToWindow) return@launch
                        val s = searchers.optJSONObject(i) ?: continue
                        val sid = s.optString("id")
                        val sName = s.optString("name", sid)
                        updateBgBadge(activity.getString(R.string.portal_bg_searching, sName))
                        val oneResp = CoreBridge.call(
                            "catalog.cardSearchOne",
                            JSONObject().put("searcherId", sid).put("query", queryObj),
                        )
                        if (!root.isAttachedToWindow) return@launch
                        val incoming = UiMediaItem.listFromJson(CoreBridge.optDataArray(oneResp))
                        val added = appendIncoming(incoming, cacheForCard = true)
                        if (added > 0) {
                            totalAdded += added
                            refreshDataInPlace()
                        }
                    }
                }
                if (!root.isAttachedToWindow) return@launch
                updateBgBadge("")
                if (isManualMore) {
                    searchingMore = false
                    activeFindMoreBtn?.isEnabled = true
                    activeFindMoreBtn?.alpha = 1f
                    activeFindMoreBtn?.let {
                        UiIcons.setButtonLabelAndIcon(it, activity.getString(R.string.portal_find_more_sources), R.drawable.ic_ui_search)
                    }
                    Toast.makeText(
                        activity,
                        if (totalAdded > 0) activity.getString(R.string.portal_found_more, totalAdded)
                        else activity.getString(R.string.portal_nothing_more),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

        fun triggerSearchMore() {
            val card = cfg.card ?: return
            if (searchingMore) return
            searchingMore = true
            activeFindMoreBtn?.isEnabled = false
            activeFindMoreBtn?.alpha = 0.6f
            activeFindMoreBtn?.let {
                UiIcons.setButtonLabelAndIcon(it, activity.getString(R.string.portal_searching_more), R.drawable.ic_ui_search)
            }
            runStreamingCardSearch(card.query, null, isManualMore = true)
        }

        fun triggerLoadSimilar() {
            val card = cfg.card ?: return
            if (!isHumorCard || loadingSimilar) return
            loadingSimilar = true
            val year = similarNextYear
            updateBgBadge(activity.getString(R.string.portal_similar_year, year))
            activeSimBtn?.isEnabled = false
            activeSimBtn?.alpha = 0.6f
            scope.launch {
                val qTitle = card.query.optString("title", cfg.title)
                val exclude = card.query.optString("id", "")
                val simUrl = "novinki://similar?title=${URLEncoder.encode(qTitle, "UTF-8")}&kind=humor&year=$year" +
                    if (exclude.isNotEmpty()) "&exclude=${URLEncoder.encode(exclude, "UTF-8")}" else ""
                val resp = CoreBridge.call(
                    "catalog.load",
                    JSONObject().put("url", simUrl).put("root", false).put("refresh", true),
                )
                loadingSimilar = false
                if (!root.isAttachedToWindow) return@launch
                updateBgBadge("")
                if (resp.optBoolean("ok")) {
                    val data = CoreBridge.optDataObject(resp)
                    val arr = data.optJSONArray("items") ?: JSONArray()
                    val seen = similarItems.map { it.url }.toMutableSet()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val ui = UiMediaItem.fromJson(obj)
                        if (seen.add(ui.url)) similarItems.add(ui)
                    }
                    similarItems.sortWith { a, b ->
                        val yc = b.year.compareTo(a.year)
                        if (yc != 0) yc else naturalCompare(b.name, a.name)
                    }
                    similarNextYear = year - 1
                    pushSnapshot()
                }
                activeSimBtn?.isEnabled = true
                activeSimBtn?.alpha = 1f
                activeSimBtn?.let {
                    UiIcons.setButtonLabelAndIcon(it, activity.getString(R.string.portal_similar_year, similarNextYear), R.drawable.ic_ui_search)
                }
                refreshDataInPlace()
            }
        }

        fun loadBatchEpgForLiveItems() {
            val liveList = currentItems.filter { it.kind == "live" }.take(400)
            if (liveList.isEmpty()) return
            scope.launch {
                suspend fun queryAndApply() {
                    val arr = JSONArray()
                    for (it in liveList) {
                        val k = it.id.ifBlank { it.url }
                        arr.put(JSONObject().put("key", k).put("tvgId", it.tvgId).put("name", it.cleanTitle))
                    }
                    val r = CoreBridge.call("epg.batchLive", JSONObject().put("channels", arr))
                    if (!root.isAttachedToWindow || !r.optBoolean("ok")) return
                    val data = CoreBridge.optDataObject(r)
                    val pMap = mutableMapOf<String, JSONArray>()
                    val iMap = mutableMapOf<String, String>()
                    val keys = data.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val entry = data.optJSONObject(k) ?: continue
                        val progs = entry.optJSONArray("programs")
                        if (progs != null && progs.length() > 0) pMap[k] = progs
                        val icon = entry.optString("icon", "").trim()
                        if (icon.isNotEmpty()) iMap[k] = icon
                    }
                    if (pMap.isNotEmpty() || iMap.isNotEmpty()) {
                        epgByKey = pMap
                        epgIconByKey = iMap
                        activeListAdapter?.updateEpg(pMap, iMap)
                    }
                }

                // 1) Show cached EPG & XMLTV channel icons immediately if SQLite already has them
                queryAndApply()

                // 2) Ensure primary fast EPG feed is downloaded & indexed (webOS default: epg2.xml)
                val stats = CoreBridge.optDataObject(CoreBridge.call("epg.stats"))
                val needsFetch = stats.optInt("programs", 0) == 0
                if (needsFetch && root.isAttachedToWindow) {
                    updateBgBadge(activity.getString(R.string.epg_loading))
                }
                val ensurePayload = JSONObject().put("stage", 1)
                if (cfg.pageEpgUrl.isNotEmpty()) ensurePayload.put("urls", cfg.pageEpgUrl)
                val s1 = CoreBridge.call("epg.ensureLoaded", ensurePayload)
                if (!root.isAttachedToWindow) return@launch
                if (needsFetch) updateBgBadge("")
                val s1Data = CoreBridge.optDataObject(s1)
                if (s1.optBoolean("ok") && !s1Data.optBoolean("cached", false)) {
                    queryAndApply()
                }

                // 3) Background stage 2 for secondary EPG feeds (e.g. edem.xml.gz) to enrich remaining channels
                if (s1Data.optBoolean("hasMore", false)) {
                    val s2Payload = JSONObject().put("stage", 2)
                    if (cfg.pageEpgUrl.isNotEmpty()) s2Payload.put("urls", cfg.pageEpgUrl)
                    val s2 = CoreBridge.call("epg.ensureLoaded", s2Payload)
                    if (root.isAttachedToWindow && s2.optBoolean("ok")) {
                        queryAndApply()
                    }
                }
            }
        }

        val btnSortIcon = UiIcons.makeIconOnlyButton(
            activity,
            iconRes = R.drawable.ic_ui_sort,
            widthDp = UiIcons.HEIGHT_ROW2_DP,
            heightDp = UiIcons.HEIGHT_ROW2_DP,
            iconSizeDp = 16,
            contentDesc = activity.getString(R.string.portal_sort),
        ).apply {
            setOnClickListener {
                if (cfg.sortToggle && cfg.sorts.size == 2) {
                    val nextVal = if (cfg.sort == cfg.sorts[0].value) cfg.sorts[1].value else cfg.sorts[0].value
                    cb.onNavigateUrl(withPageParam(cfg.url, cfg.sortParam, nextVal), cfg.title, true)
                } else if (cfg.sorts.isNotEmpty()) {
                    val opts = cfg.sorts.map { FocusTrapDialog.Option(it.value, it.label) }
                    val curVal = cfg.sort.ifBlank { cfg.sorts.first().value }
                    FocusTrapDialog.showSelect(activity, activity.getString(R.string.portal_sort), opts, curVal) { p ->
                        cb.onNavigateUrl(withPageParam(cfg.url, cfg.sortParam, p.value), cfg.title, true)
                    }
                } else {
                    val opts = listOf(
                        FocusTrapDialog.Option("default", activity.getString(R.string.portal_sort_default)),
                        FocusTrapDialog.Option("name_asc", activity.getString(R.string.portal_sort_name_asc)),
                        FocusTrapDialog.Option("name_desc", activity.getString(R.string.portal_sort_name_desc)),
                        FocusTrapDialog.Option("seeds", activity.getString(R.string.portal_sort_seeds)),
                        FocusTrapDialog.Option("year", activity.getString(R.string.portal_sort_year)),
                    )
                    FocusTrapDialog.showSelect(activity, activity.getString(R.string.portal_sort), opts, sortMode) { p ->
                        sortMode = p.value
                        sortAsc = p.value != "name_desc"
                        isSelected = sortMode != "default"
                        filtered = computeFiltered()
                        pushSnapshot()
                        refreshDataInPlace()
                    }
                }
            }
        }

        btnMode.setOnClickListener {
            mode = if (mode == "grid") "list" else "grid"
            cb.onModeChanged(mode)
            rebuildFullBody(true)
        }

        fun makeScaleBar(
            prefixLabel: String,
            isFontBar: Boolean,
            getVal: () -> Int,
            minV: Int,
            maxV: Int,
            onDelta: (Int) -> Unit,
        ): LinearLayout {
            val bar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (prefixLabel.isNotEmpty()) {
                bar.addView(TextView(activity).apply {
                    text = prefixLabel
                    setTextColor(t.text3)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(0, 0, dp(activity, 4), 0)
                })
            }
            val lbl = TextView(activity).apply {
                text = "${getVal()}%"
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.CENTER
                minimumWidth = dp(activity, 38)
                setPadding(dp(activity, 3), 0, dp(activity, 3), 0)
            }
            lateinit var decBtn: View
            lateinit var incBtn: View
            fun syncBounds() {
                val cur = getVal()
                lbl.text = "$cur%"
                decBtn.alpha = if (cur <= minV) 0.45f else 1f
                incBtn.alpha = if (cur >= maxV) 0.45f else 1f
            }
            decBtn = if (isFontBar) {
                UiIcons.makeScaleStepButton(activity, label = activity.getString(R.string.common_font_dec), widthDp = 38, heightDp = UiIcons.HEIGHT_ROW2_DP, textSizeSp = 11.5f)
            } else {
                UiIcons.makeScaleStepButton(activity, iconRes = R.drawable.ic_ui_minus, widthDp = 38, heightDp = UiIcons.HEIGHT_ROW2_DP, iconSizeDp = 14, contentDesc = "-")
            }
            incBtn = if (isFontBar) {
                UiIcons.makeScaleStepButton(activity, label = activity.getString(R.string.common_font_inc), widthDp = 38, heightDp = UiIcons.HEIGHT_ROW2_DP, textSizeSp = 11.5f)
            } else {
                UiIcons.makeScaleStepButton(activity, iconRes = R.drawable.ic_ui_plus, widthDp = 38, heightDp = UiIcons.HEIGHT_ROW2_DP, iconSizeDp = 14, contentDesc = "+")
            }
            decBtn.setOnClickListener { onDelta(-10); syncBounds() }
            incBtn.setOnClickListener { onDelta(10); syncBounds() }
            syncBounds()
            bar.addView(decBtn)
            bar.addView(lbl)
            bar.addView(incBtn)
            return bar
        }

        fun makeSourceDropdown(groups: List<String>): View {
            fun labelFor(grps: List<String>): String = if (activeGroup.isEmpty()) {
                activity.getString(R.string.common_found_in_sources, grps.size)
            } else {
                "${activity.getString(R.string.common_found_in_sources, grps.size)}: $activeGroup"
            }
            return UiIcons.makeToolbarButton(
                activity,
                label = labelFor(groups),
                iconRes = R.drawable.ic_ui_filter,
                trailingIconRes = R.drawable.ic_ui_chevron_down,
                heightDp = UiIcons.HEIGHT_ROW2_DP,
                padHdp = 9,
                textSizeSp = 12f,
            ).apply {
                findViewWithTag<TextView>(UiIcons.LABEL_TAG)?.maxWidth = dp(activity, 210)
                setOnClickListener { triggerView ->
                    val latestGroups = currentItems.map { it.group }.filter { it.isNotEmpty() }.distinct()
                    val counts = currentItems.groupingBy { it.group }.eachCount()
                    val opts = mutableListOf(
                        FocusTrapDialog.Option("", "${activity.getString(R.string.common_all_sources)} (${currentItems.size})"),
                    )
                    latestGroups.forEach { g -> opts.add(FocusTrapDialog.Option(g, "$g (${counts[g] ?: 0})")) }
                    FocusTrapDialog.showSelect(
                        activity,
                        activity.getString(R.string.common_found_in_sources, latestGroups.size),
                        opts,
                        activeGroup,
                    ) { picked ->
                        activeGroup = picked.value
                        filtered = computeFiltered()
                        selectedItem = filtered.firstOrNull()
                        lastFocusIdx = 0
                        UiIcons.setButtonLabelAndIcon(triggerView, labelFor(latestGroups), R.drawable.ic_ui_filter)
                        pushSnapshot()
                        refreshDataInPlace()
                        triggerView.post { triggerView.requestFocus() }
                    }
                }
            }
        }

        fun computeGridCols(): Int {
            val dm = activity.resources.displayMetrics
            val availDp = (dm.widthPixels / dm.density - 32f).coerceAtLeast(360f)
            val targetCardDp = (148f * (tileScale / 100f)).coerceIn(96f, 230f)
            return (availDp / (targetCardDp + 8f)).toInt().coerceIn(3, 8)
        }

        fun computeIsLiveChannelList(): Boolean =
            !hasStaticCard &&
                currentItems.isNotEmpty() &&
                (currentItems.all { it.kind == "live" } || cfg.url.startsWith("freetv://group/", ignoreCase = true))

        fun computeIsPureCategoryMenu(): Boolean = !hasStaticCard &&
            cfg.pageDescription.isEmpty() &&
            cfg.pagePoster.isEmpty() &&
            currentItems.isNotEmpty() &&
            !cfg.url.startsWith("rutor://browse", ignoreCase = true) &&
            !cfg.url.startsWith("torrentkino://films", ignoreCase = true) &&
            !cfg.url.startsWith("torrentkino://series", ignoreCase = true) &&
            !cfg.url.startsWith("torrentkino://popular", ignoreCase = true) &&
            currentItems.all {
                it.kind == "page" &&
                    it.descriptionHtml.isEmpty() &&
                    it.logo.isEmpty() &&
                    it.detailUrl.isEmpty() &&
                    it.seeds < 0 &&
                    it.year.isEmpty() &&
                    it.rating.isEmpty() &&
                    it.description.length < 40
            }

        refreshDataInPlace = {
            filtered = computeFiltered()
            activeCountTv?.text = activity.getString(R.string.common_items_count, filtered.size)

            val isLiveList = computeIsLiveChannelList()
            val allowGroupFiltering = hasStaticCard || isLiveList || cfg.url.startsWith("search://", ignoreCase = true)
            val distinctGroups = if (allowGroupFiltering) {
                currentItems.map { it.group }.filter { it.isNotEmpty() }.distinct()
            } else {
                emptyList()
            }
            val showDetail = (mode == "list") && !computeIsPureCategoryMenu() && !isLiveList
            val useDropNow = allowGroupFiltering && distinctGroups.size >= 2
            val sig = "$mode|$showDetail|$isLiveList|$useDropNow"

            if (sig != activeControlsSignature) {
                rebuildFullBody(false)
            } else {
                // Update source dropdown count label in-place
                activeSourceDropBtn?.let { btn ->
                    val lbl = if (activeGroup.isEmpty()) {
                        activity.getString(R.string.common_found_in_sources, distinctGroups.size)
                    } else {
                        "${activity.getString(R.string.common_found_in_sources, distinctGroups.size)}: $activeGroup"
                    }
                    UiIcons.setButtonLabelAndIcon(btn, lbl, R.drawable.ic_ui_filter)
                }
                if (mode == "grid") {
                    activeGridAdapter?.updateItems(filtered)
                    scheduleGridPosterEnrichment()
                } else {
                    val rows = buildDisplayRows(filtered, similarItems)
                    if (activeListAdapter == null && rows.isNotEmpty()) {
                        rebuildFullBody(false)
                    } else {
                        activeListAdapter?.updateRows(rows)
                        if (hasStaticCard) {
                            activeDescPanel?.updateReleaseBar(releaseInfoFor(selectedItem ?: filtered.firstOrNull()))
                        }
                    }
                }
            }
        }

        rebuildFullBody = { restoreFocus ->
            UiIcons.setButtonIcon(btnMode, if (mode == "grid") R.drawable.ic_ui_list else R.drawable.ic_ui_grid)
            btnMode.contentDescription = activity.getString(if (mode == "grid") R.string.common_mode_list else R.string.common_mode_grid)
            btnSortIcon.isSelected = sortMode != "default" || (cfg.sort.isNotEmpty() && cfg.sorts.firstOrNull()?.value != cfg.sort)

            val isPureCategoryMenu = computeIsPureCategoryMenu()
            val isLiveList = computeIsLiveChannelList()
            val allowGroupFiltering = hasStaticCard || isLiveList || cfg.url.startsWith("search://", ignoreCase = true)
            val distinctGroups = if (allowGroupFiltering) {
                currentItems.map { it.group }.filter { it.isNotEmpty() }.distinct()
            } else {
                emptyList()
            }
            val showDetailPanel = (mode == "list") && !isPureCategoryMenu && !isLiveList
            val useSourceDropdown = allowGroupFiltering && distinctGroups.size >= 2
            activeControlsSignature = "$mode|$showDetailPanel|$isLiveList|$useSourceDropdown"

            // Build Row 2 once per layout mode (NEVER torn down on scale/sort/favorite clicks!)
            leftControlsRow.removeAllViews()
            rightControlsRow.removeAllViews()
            activeSourceDropBtn = null
            activeFavBtn = null

            if (useSourceDropdown) {
                val drop = makeSourceDropdown(distinctGroups)
                activeSourceDropBtn = drop
                leftControlsRow.addView(drop, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, UiIcons.HEIGHT_ROW2_DP)).apply {
                    marginEnd = dp(activity, 6)
                })
            }
            if (hasStaticCard && showDetailPanel) {
                val btnTrailer = UiIcons.makeToolbarButton(
                    activity,
                    label = activity.getString(if (searchingTrailer) R.string.portal_trailer_searching else R.string.portal_trailer),
                    iconRes = R.drawable.ic_ui_trailer,
                    heightDp = UiIcons.HEIGHT_ROW2_DP,
                    padHdp = 10,
                    textSizeSp = 12f,
                )
                btnTrailer.setOnClickListener {
                    if (searchingTrailer) return@setOnClickListener
                    val meta = cardMeta ?: selectedItem
                    val qTitle = meta?.cleanTitle?.ifBlank { cfg.title } ?: cfg.title
                    if (qTitle.isBlank()) {
                        Toast.makeText(activity, activity.getString(R.string.portal_trailer_not_found), Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val qOrig = meta?.origTitle?.ifBlank { cfg.card?.query?.optString("origTitle", "").orEmpty() }.orEmpty()
                    val qYear = meta?.year?.ifBlank { cfg.card?.query?.optString("year", "").orEmpty() }.orEmpty()
                    val qKind = cfg.card?.query?.optString("kind", "").orEmpty().ifBlank { meta?.kind.orEmpty() }
                    val qPoster = meta?.logo?.ifBlank { cfg.pagePoster } ?: cfg.pagePoster

                    searchingTrailer = true
                    UiIcons.setButtonLabel(btnTrailer, activity.getString(R.string.portal_trailer_searching))
                    btnTrailer.alpha = 0.72f

                    trailerJob?.cancel()
                    trailerJob = scope.launch {
                        try {
                            val trailers = com.sergplayer.lite.player.TrailerService.resolveTrailersForCard(
                                com.sergplayer.lite.player.TrailerQuery(
                                    title = qTitle,
                                    origTitle = qOrig,
                                    year = qYear,
                                    kind = qKind,
                                    poster = qPoster,
                                ),
                            )
                            if (!root.isAttachedToWindow) return@launch
                            if (trailers.isEmpty()) {
                                Toast.makeText(activity, activity.getString(R.string.portal_trailer_not_found), Toast.LENGTH_SHORT).show()
                            } else {
                                cb.onPlayTrailers(trailers, meta)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            if (root.isAttachedToWindow) {
                                Toast.makeText(activity, activity.getString(R.string.portal_trailer_not_found), Toast.LENGTH_SHORT).show()
                            }
                        } finally {
                            searchingTrailer = false
                            if (root.isAttachedToWindow) {
                                UiIcons.setButtonLabel(btnTrailer, activity.getString(R.string.portal_trailer))
                                btnTrailer.alpha = 1f
                            }
                        }
                    }
                }
                leftControlsRow.addView(btnTrailer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, UiIcons.HEIGHT_ROW2_DP)).apply {
                    marginEnd = dp(activity, 6)
                })
            }
            for (ctrl in cfg.controls.filter { it.type == "select" && it.values.isNotEmpty() }) {
                val curLbl = ctrl.values.firstOrNull { it.value == ctrl.value }?.label ?: ctrl.value
                val btnCtrl = UiIcons.makeToolbarButton(
                    activity,
                    label = if (curLbl.isNotEmpty()) "${ctrl.label}: $curLbl" else ctrl.label,
                    trailingIconRes = R.drawable.ic_ui_chevron_down,
                    heightDp = UiIcons.HEIGHT_ROW2_DP,
                    padHdp = 9,
                    textSizeSp = 12f,
                ).apply {
                    setOnClickListener {
                        val opts = ctrl.values.map { FocusTrapDialog.Option(it.value, it.label) }
                        FocusTrapDialog.showSelect(activity, ctrl.label, opts, ctrl.value) { p ->
                            cb.onNavigateUrl(withPageParam(cfg.url, ctrl.param, p.value), cfg.title, true)
                        }
                    }
                }
                leftControlsRow.addView(btnCtrl, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, UiIcons.HEIGHT_ROW2_DP)).apply {
                    marginEnd = dp(activity, 6)
                })
            }
            // Refresh -> Sort -> Grid/List Toggle (btnMode placed strictly AFTER Sort per user spec!)
            (btnRefresh.parent as? ViewGroup)?.removeView(btnRefresh)
            leftControlsRow.addView(btnRefresh, LinearLayout.LayoutParams(dp(activity, UiIcons.HEIGHT_ROW2_DP), dp(activity, UiIcons.HEIGHT_ROW2_DP)).apply {
                marginEnd = dp(activity, 5)
            })
            if (cfg.sorts.isNotEmpty() || !isPureCategoryMenu) {
                (btnSortIcon.parent as? ViewGroup)?.removeView(btnSortIcon)
                leftControlsRow.addView(btnSortIcon, LinearLayout.LayoutParams(dp(activity, UiIcons.HEIGHT_ROW2_DP), dp(activity, UiIcons.HEIGHT_ROW2_DP)).apply {
                    marginEnd = dp(activity, 5)
                })
            }
            if (!cfg.forceList) {
                (btnMode.parent as? ViewGroup)?.removeView(btnMode)
                leftControlsRow.addView(btnMode, LinearLayout.LayoutParams(dp(activity, UiIcons.HEIGHT_ROW2_DP), dp(activity, UiIcons.HEIGHT_ROW2_DP)).apply {
                    marginEnd = dp(activity, 6)
                })
            }
            leftControlsRow.addView(
                makeScaleBar(
                    prefixLabel = if (showDetailPanel) activity.getString(R.string.desc_list_label) else "",
                    isFontBar = true,
                    getVal = { catFont },
                    minV = 75,
                    maxV = 175,
                ) { delta ->
                    catFont = (catFont + delta).coerceIn(75, 175)
                    cb.onScalesChanged(catFont, descFont, posterScale, tileScale)
                    activeGridAdapter?.updateFontScale(catFont)
                    activeListAdapter?.updateFontScale(catFont)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(activity, 6)
                },
            )

            if (mode == "grid") {
                rightControlsRow.addView(
                    makeScaleBar(
                        prefixLabel = activity.getString(R.string.portal_tiles_label),
                        isFontBar = false,
                        getVal = { tileScale },
                        minV = 60,
                        maxV = 150,
                    ) { delta ->
                        tileScale = (tileScale + delta).coerceIn(60, 150)
                        cb.onScalesChanged(catFont, descFont, posterScale, tileScale)
                        val newCols = computeGridCols()
                        (activeGridRv?.layoutManager as? GridLayoutManager)?.spanCount = newCols
                        activeGridAdapter?.updateTileScale(tileScale, newCols)
                    },
                )
            } else if (showDetailPanel) {
                val favTarget = if (hasStaticCard) cardMeta else selectedItem
                val isFav = favTarget?.isFavorite == true
                rightControlsRow.addView(
                    makeScaleBar(
                        prefixLabel = activity.getString(R.string.desc_text_label),
                        isFontBar = true,
                        getVal = { descFont },
                        minV = 75,
                        maxV = 175,
                    ) { delta ->
                        descFont = (descFont + delta).coerceIn(75, 175)
                        cb.onScalesChanged(catFont, descFont, posterScale, tileScale)
                        activeDescPanel?.applyScales(descFont, posterScale)
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 6)
                    },
                )
                rightControlsRow.addView(
                    makeScaleBar(
                        prefixLabel = "",
                        isFontBar = false,
                        getVal = { posterScale },
                        minV = 60,
                        maxV = 160,
                    ) { delta ->
                        posterScale = (posterScale + delta).coerceIn(60, 160)
                        cb.onScalesChanged(catFont, descFont, posterScale, tileScale)
                        activeDescPanel?.applyScales(descFont, posterScale)
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 6)
                    },
                )
                val favBtn = UiIcons.makeIconOnlyButton(
                    activity,
                    iconRes = if (isFav) R.drawable.ic_ui_star_filled else R.drawable.ic_ui_star,
                    widthDp = UiIcons.HEIGHT_ROW2_DP,
                    heightDp = UiIcons.HEIGHT_ROW2_DP,
                    iconSizeDp = 17,
                    contentDesc = activity.getString(if (isFav) R.string.common_fav_remove else R.string.common_fav_add),
                    iconTintOverride = if (isFav) Color.parseColor("#FFFFD166") else null,
                ).apply {
                    setOnClickListener {
                        val cur = if (hasStaticCard) cardMeta else selectedItem ?: return@setOnClickListener
                        if (cur != null) cb.onToggleFavorite(cur) { added -> applyFavoriteLocally(cur, added) }
                    }
                }
                activeFavBtn = favBtn
                rightControlsRow.addView(favBtn)
            } else if (isLiveList) {
                val isFav = selectedItem?.isFavorite == true
                val favBtn = UiIcons.makeIconOnlyButton(
                    activity,
                    iconRes = if (isFav) R.drawable.ic_ui_star_filled else R.drawable.ic_ui_star,
                    widthDp = UiIcons.HEIGHT_ROW2_DP,
                    heightDp = UiIcons.HEIGHT_ROW2_DP,
                    iconSizeDp = 17,
                    contentDesc = activity.getString(if (isFav) R.string.common_fav_remove else R.string.common_fav_add),
                    iconTintOverride = if (isFav) Color.parseColor("#FFFFD166") else null,
                ).apply {
                    setOnClickListener {
                        val cur = selectedItem ?: return@setOnClickListener
                        cb.onToggleFavorite(cur) { added -> applyFavoriteLocally(cur, added) }
                    }
                }
                activeFavBtn = favBtn
                rightControlsRow.addView(favBtn)
            }

            // No extra secondary chip rows (e.g. Все / Сериалы / Российские) in any category
            chipBarHost.removeAllViews()

            bodyHost.removeAllViews()
            activeGridAdapter = null
            activeGridRv = null
            activeListAdapter = null
            activeListRv = null
            activeDescPanel = null
            activeEmptyTv = null
            activeFindMoreBtn = null
            activeSimBtn = null

            fun lockHeadersForContentFocus() {
                topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                controlsRowOuter.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                chipBarHost.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }

            fun unlockHeaders() {
                topBar.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                controlsRowOuter.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                chipBarHost.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            }

            if (mode == "grid") {
                val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                // Count strictly BELOW Row 2 controls (AGENTS.md)
                val countTv = TextView(activity).apply {
                    text = activity.getString(R.string.common_items_count, filtered.size)
                    setTextColor(t.text3)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(activity, 2), dp(activity, 2), 0, dp(activity, 6))
                }
                activeCountTv = countTv
                col.addView(countTv)

                val gridCols = computeGridCols()
                val gridAdapter = PortalGridAdapter(
                    items = filtered.toMutableList(),
                    fontScale = catFont,
                    tileScale = tileScale,
                    spanCount = gridCols,
                    progressOf = ::progressOf,
                    onFocus = { idx ->
                        lastFocusIdx = idx
                        selectedItem = filtered.getOrNull(idx)
                        if (selectedItem?.logo?.isEmpty() == true) {
                            scheduleGridPosterEnrichment()
                        }
                        val threshold = (computeGridCols() * 2).coerceAtLeast(6)
                        if (currentNextUrl != null && idx >= filtered.size - threshold) {
                            loadMoreNextPage()
                        }
                    },
                    onClick = { item, allItems ->
                        pushSnapshot()
                        cb.onItemClick(item, allItems)
                    },
                    onLongClick = { item ->
                        if (cfg.allowDeleteItem && cb.onDeleteItem != null) {
                            FocusTrapDialog.showSelect(
                                activity,
                                item.cleanTitle,
                                listOf(
                                    FocusTrapDialog.Option("fav", activity.getString(if (item.isFavorite) R.string.common_fav_remove else R.string.common_fav_add)),
                                    FocusTrapDialog.Option("del", activity.getString(R.string.history_delete_item)),
                                ),
                            ) { pick ->
                                if (pick.value == "fav") cb.onToggleFavorite(item) { added -> applyFavoriteLocally(item, added) }
                                else cb.onDeleteItem.invoke(item) {
                                    currentItems.removeAll { it.id == item.id && it.url == item.url }
                                    refreshDataInPlace()
                                }
                            }
                        } else {
                            cb.onToggleFavorite(item) { added -> applyFavoriteLocally(item, added) }
                        }
                    },
                )
                activeGridAdapter = gridAdapter
                val gridLm = GridLayoutManager(activity, gridCols)
                val rv = RecyclerView(activity).apply {
                    itemAnimator = null
                    layoutManager = gridLm
                    adapter = gridAdapter
                    addOnScrollListener(object : RecyclerView.OnScrollListener() {
                        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                            if (currentNextUrl == null || loadingMorePage) return
                            val total = gridLm.itemCount
                            val lastVis = gridLm.findLastVisibleItemPosition()
                            val threshold = (gridLm.spanCount * 2).coerceAtLeast(6)
                            if (total > 0 && (lastVis >= total - threshold || !recyclerView.canScrollVertically(1))) {
                                loadMoreNextPage()
                            }
                        }
                    })
                }
                activeGridRv = rv
                col.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

                if (restoreFocus && filtered.isNotEmpty()) {
                    lockHeadersForContentFocus()
                    val targetIdx = lastFocusIdx.coerceIn(0, filtered.lastIndex)
                    UiIcons.focusRecyclerItemWhenReady(rv, targetIdx) {
                        unlockHeaders()
                    }
                    root.postDelayed({ unlockHeaders() }, 250L)
                } else {
                    unlockHeaders()
                }

                // Dynamic parallel batch poster resolver (prioritized around current focus & auto-runs for page 2+)
                gridEnrichJob?.cancel()
                gridEnrichJob = null
                rv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {}
                    override fun onViewDetachedFromWindow(v: View) {
                        gridEnrichJob?.cancel()
                    }
                })
                scheduleGridPosterEnrichment()

                bodyHost.addView(col)
            } else {
                // Split LIST view: Left releases/items list + Right clean DescriptionPanelView
                val split = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val leftCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

                // Count strictly BELOW Row 2 controls (AGENTS.md)
                val countTv = TextView(activity).apply {
                    text = activity.getString(R.string.common_items_count, filtered.size)
                    setTextColor(t.text3)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(activity, 2), dp(activity, 2), 0, dp(activity, 6))
                }
                activeCountTv = countTv
                leftCol.addView(countTv)

                val rightCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ThemeEngine.panelDrawable(activity, elevated = true)
                    setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 12))
                }

                val descPanel = if (showDetailPanel) {
                    DescriptionPanelView(activity, scope) { actorName, slug ->
                        scope.launch {
                            val ppResp = CoreBridge.call("catalog.findPersonParser")
                            val hasPersonParser = CoreBridge.optDataObject(ppResp).optString("parserId", "").isNotEmpty()
                            if (hasPersonParser && slug.isNotEmpty()) {
                                cb.onNavigateUrl(
                                    "torrentkino://person/${URLEncoder.encode(slug, "UTF-8")}?name=${URLEncoder.encode(actorName, "UTF-8")}",
                                    actorName,
                                    false,
                                )
                            } else {
                                cb.onSearchQuery(actorName)
                            }
                        }
                    }.also { dp ->
                        dp.setTimezoneOffset(cfg.timezoneOffset)
                        dp.applyScales(descFont, posterScale)
                        if (hasStaticCard) {
                            val initUseReleaseMeta = selectedItem?.let { it.keepTorrentMeta && (it.logo.isNotEmpty() || it.description.length >= 40) } == true
                            if (initUseReleaseMeta && selectedItem != null) {
                                wasShowingSimilar = true
                                dp.bind(
                                    selectedItem,
                                    selectedItem!!.cleanTitle,
                                    selectedItem!!.description,
                                    selectedItem!!.logo,
                                    staticMeta = false,
                                    releaseInfo = releaseInfoFor(selectedItem),
                                )
                            } else {
                                dp.bind(
                                    cardMeta,
                                    cfg.title,
                                    cfg.pageDescription,
                                    cfg.pagePoster,
                                    staticMeta = true,
                                    releaseInfo = releaseInfoFor(selectedItem),
                                )
                            }
                        } else {
                            dp.bind(selectedItem, cfg.title, cfg.pageDescription, cfg.pagePoster)
                        }
                        rightCol.addView(dp, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                    }
                } else null
                activeDescPanel = descPanel

                val displayRows = buildDisplayRows(filtered, similarItems)
                if (displayRows.isEmpty()) {
                    val emptyTv = TextView(activity).apply {
                        text = if (bgStatusText.isNotEmpty()) bgStatusText
                        else activity.getString(R.string.portal_no_sources_yet)
                        setTextColor(t.text3)
                        typeface = ThemeEngine.typeface()
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        setPadding(dp(activity, 8), dp(activity, 20), dp(activity, 8), dp(activity, 20))
                    }
                    activeEmptyTv = emptyTv
                    leftCol.addView(emptyTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                } else {
                    val listAdapter = PortalListAdapter(
                        rows = displayRows.toMutableList(),
                        fontScale = catFont,
                        timezoneOffset = cfg.timezoneOffset,
                        epgMap = epgByKey,
                        epgIconMap = epgIconByKey,
                        progressOf = ::progressOf,
                        onFocus = { item, isSim, idx ->
                            lastFocusIdx = idx
                            if (currentNextUrl != null && !isSim && idx >= filtered.size - 5) {
                                loadMoreNextPage()
                            }
                            if (isSim) {
                                wasShowingSimilar = true
                                descPanel?.bind(item, item.cleanTitle, item.description, item.logo)
                            } else {
                                selectedItem = item
                                if (hasStaticCard) {
                                    // AGENTS.md: Humor & TV shows preserve torrent poster/desc when release carries its own
                                    val useReleaseTorrentMeta = item.keepTorrentMeta && (item.logo.isNotEmpty() || item.description.length >= 40)
                                    if (useReleaseTorrentMeta) {
                                        wasShowingSimilar = true
                                        descPanel?.bind(item, item.cleanTitle, item.description, item.logo, staticMeta = false, releaseInfo = releaseInfoFor(item))
                                    } else if (wasShowingSimilar) {
                                        wasShowingSimilar = false
                                        descPanel?.bind(cardMeta, cfg.title, cfg.pageDescription, cfg.pagePoster, staticMeta = true, releaseInfo = releaseInfoFor(item))
                                    } else {
                                        descPanel?.updateReleaseBar(releaseInfoFor(item))
                                    }
                                } else {
                                    descPanel?.bind(item, cfg.title, cfg.pageDescription, cfg.pagePoster)
                                    activeFavBtn?.let { fb ->
                                        UiIcons.setButtonIcon(
                                            fb,
                                            if (item.isFavorite) R.drawable.ic_ui_star_filled else R.drawable.ic_ui_star,
                                            tintOverride = if (item.isFavorite) Color.parseColor("#FFFFD166") else null,
                                        )
                                    }
                                }
                            }
                        },
                        onClick = { item, isSim ->
                            pushSnapshot()
                            if (isSim) cb.onOpenSimilarCard(item)
                            else {
                                val k = item.id.ifBlank { item.url }
                                val epgIcon = if (item.kind == "live" && item.logo.isEmpty()) epgIconByKey[k].orEmpty() else ""
                                val clicked = if (epgIcon.isNotEmpty()) {
                                    val r = JSONObject(item.raw.toString()).put("logo", epgIcon)
                                    UiMediaItem.fromJson(r)
                                } else item
                                val siblings = if (isLiveList && epgIconByKey.isNotEmpty()) {
                                    filtered.map { s ->
                                        val sk = s.id.ifBlank { s.url }
                                        val si = if (s.logo.isEmpty()) epgIconByKey[sk].orEmpty() else ""
                                        if (si.isNotEmpty()) UiMediaItem.fromJson(JSONObject(s.raw.toString()).put("logo", si)) else s
                                    }
                                } else filtered
                                cb.onItemClick(clicked, siblings)
                            }
                        },
                        onLongClick = { item ->
                            if (cfg.allowDeleteItem && cb.onDeleteItem != null) {
                                FocusTrapDialog.showSelect(
                                    activity,
                                    item.cleanTitle,
                                    listOf(
                                        FocusTrapDialog.Option("fav", activity.getString(if (item.isFavorite) R.string.common_fav_remove else R.string.common_fav_add)),
                                        FocusTrapDialog.Option("del", activity.getString(R.string.history_delete_item)),
                                    ),
                                ) { pick ->
                                    if (pick.value == "fav") cb.onToggleFavorite(item) { added -> applyFavoriteLocally(item, added) }
                                    else cb.onDeleteItem.invoke(item) {
                                        currentItems.removeAll { it.id == item.id && it.url == item.url }
                                        refreshDataInPlace()
                                    }
                                }
                            } else {
                                cb.onToggleFavorite(item) { added -> applyFavoriteLocally(item, added) }
                            }
                        },
                    )
                    activeListAdapter = listAdapter
                    val listLm = LinearLayoutManager(activity)
                    val rv = RecyclerView(activity).apply {
                        itemAnimator = null
                        layoutManager = listLm
                        adapter = listAdapter
                        addOnScrollListener(object : RecyclerView.OnScrollListener() {
                            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                                if (currentNextUrl == null || loadingMorePage) return
                                val total = filtered.size
                                val lastVis = listLm.findLastVisibleItemPosition()
                                if (total > 0 && (lastVis >= total - 5 || !recyclerView.canScrollVertically(1))) {
                                    loadMoreNextPage()
                                }
                            }
                        })
                    }
                    activeListRv = rv
                    leftCol.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                    if (restoreFocus && displayRows.isNotEmpty()) {
                        lockHeadersForContentFocus()
                        val targetIdx = lastFocusIdx.coerceIn(0, displayRows.lastIndex)
                        UiIcons.focusRecyclerItemWhenReady(rv, targetIdx) {
                            unlockHeaders()
                        }
                        root.postDelayed({ unlockHeaders() }, 250L)
                    } else {
                        unlockHeaders()
                    }
                }

                // Left-column footer: ONLY show «Найти ещё» when `card.canSearchMore == true` (webOS parity!)
                val showFindMore = cfg.card?.canSearchMore == true
                val hasSimilar = isHumorCard
                if (showFindMore || hasSimilar) {
                    val leftFooter = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(activity, 8), 0, 0)
                    }
                    if (showFindMore) {
                        val findMoreBottom = UiIcons.makeToolbarButton(
                            activity,
                            label = if (searchingMore) activity.getString(R.string.portal_searching_more)
                            else activity.getString(R.string.portal_find_more_sources),
                            iconRes = R.drawable.ic_ui_search,
                            heightDp = 36,
                            padHdp = 12,
                        ).apply {
                            isEnabled = !searchingMore
                            alpha = if (searchingMore) 0.6f else 1f
                            setOnClickListener { triggerSearchMore() }
                        }
                        activeFindMoreBtn = findMoreBottom
                        leftFooter.addView(findMoreBottom, LinearLayout.LayoutParams(0, dp(activity, 36), 1f).apply {
                            if (hasSimilar) marginEnd = dp(activity, 6)
                        })
                    }
                    if (hasSimilar) {
                        val simBtn = UiIcons.makeToolbarButton(
                            activity,
                            label = if (loadingSimilar) activity.getString(R.string.portal_searching_more)
                            else if (similarItems.isEmpty()) activity.getString(R.string.portal_similar_releases)
                            else activity.getString(R.string.portal_similar_year, similarNextYear),
                            iconRes = R.drawable.ic_ui_search,
                            heightDp = 36,
                            padHdp = 10,
                        ).apply {
                            isEnabled = !loadingSimilar
                            alpha = if (loadingSimilar) 0.6f else 1f
                            setOnClickListener { triggerLoadSimilar() }
                        }
                        activeSimBtn = simBtn
                        leftFooter.addView(simBtn, LinearLayout.LayoutParams(0, dp(activity, 36), 1f))
                    }
                    leftCol.addView(leftFooter)
                }

                if (showDetailPanel) {
                    split.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.54f).apply {
                        marginEnd = dp(activity, 12)
                    })
                    split.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.46f))
                } else {
                    split.addView(leftCol, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
                bodyHost.addView(split)
            }
        }

        rebuildFullBody(true)
        loadBatchEpgForLiveItems()

        // ── Automatic Background Streaming Missing-Resources Search (with session cache) ──
        if (!missingAutoLaunched && cfg.card != null && cfg.card.missingResources.isNotEmpty() && cardSearchSessionCache.get(cfg.url) == null) {
            missingAutoLaunched = true
            runStreamingCardSearch(cfg.card.query, cfg.card.missingResources, isManualMore = false)
        }

        // Auto-load TorrentKino `/online` continuation and append `· live` streams in-place
        if (!onlineAutoLoaded && currentNextUrl?.endsWith("/online", ignoreCase = true) == true) {
            onlineAutoLoaded = true
            val onlineUrl = currentNextUrl!!
            currentNextUrl = null
            pushSnapshot()
            scope.launch {
                val resp = CoreBridge.call(
                    "catalog.load",
                    JSONObject().put("url", onlineUrl).put("root", false).put("sourceType", "auto"),
                )
                if (!root.isAttachedToWindow) return@launch
                if (resp.optBoolean("ok")) {
                    val data = CoreBridge.optDataObject(resp)
                    val incoming = UiMediaItem.listFromJson(data.optJSONArray("items") ?: JSONArray())
                    if (appendIncoming(incoming) > 0) {
                        refreshDataInPlace()
                    }
                }
            }
        }

        externalController?.appendFn = { incoming ->
            if (root.isAttachedToWindow && appendIncoming(incoming) > 0) {
                refreshDataInPlace()
            }
        }

        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                trailerJob?.cancel()
                trailerJob = null
                searchingTrailer = false
            }
        })

        return root
    }

    private fun buildDisplayRows(filtered: List<UiMediaItem>, similar: List<UiMediaItem>): List<Pair<UiMediaItem, Boolean>> =
        filtered.map { it to false } + similar.map { it to true }

    private class FilterChipAdapter(
        private val labels: List<String>,
        initialSelected: Int,
        private val onClick: (Int) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var selectedIdx = initialSelected
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val btn = FocusTrapDialog.makeChipButton(parent.context, "").apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(parent.context, 6)
                }
            }
            return object : RecyclerView.ViewHolder(btn) {}
        }

        override fun getItemCount(): Int = labels.size
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val btn = holder.itemView as TextView
            btn.text = labels[position]
            btn.isSelected = (position == selectedIdx)
            btn.setTextColor(ThemeEngine.focusedTextColor(btn.hasFocus(), btn.isSelected))
            btn.setOnClickListener {
                val prev = selectedIdx
                selectedIdx = position
                notifyItemChanged(prev)
                notifyItemChanged(position)
                onClick(position)
            }
        }
    }

    private class PortalGridAdapter(
        private val items: MutableList<UiMediaItem>,
        private var fontScale: Int,
        private var tileScale: Int,
        private var spanCount: Int,
        private val progressOf: (UiMediaItem) -> Float,
        private val onFocus: (Int) -> Unit,
        private val onClick: (UiMediaItem, List<UiMediaItem>) -> Unit,
        private val onLongClick: (UiMediaItem) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var lastMeasuredParentW = 0

        fun updateItems(newList: List<UiMediaItem>) {
            items.clear()
            items.addAll(newList)
            notifyDataSetChanged()
        }

        fun patchItemAt(idx: Int, updated: UiMediaItem) {
            if (idx in items.indices) {
                items[idx] = updated
                notifyItemChanged(idx)
            }
        }

        companion object {
            private const val PAYLOAD_ENRICH = "enrich"
        }

        fun patchItemByUrl(url: String, updated: UiMediaItem) {
            val idx = items.indexOfFirst { it.url == url }
            if (idx >= 0) {
                items[idx] = updated
                notifyItemChanged(idx, PAYLOAD_ENRICH)
            }
        }

        fun updateFontScale(newScale: Int) {
            fontScale = newScale
            notifyDataSetChanged()
        }

        fun updateTileScale(newScale: Int, newSpanCount: Int) {
            tileScale = newScale
            spanCount = newSpanCount.coerceAtLeast(1)
            notifyDataSetChanged()
        }

        /** Computes strict 2:3 vertical portrait poster height matching Home vitrine proportions. */
        private fun computePosterHeightPx(ctx: android.content.Context, parentW: Int, isLive: Boolean): Int {
            val totalW = if (parentW > 0) parentW else (ctx.resources.displayMetrics.widthPixels - dp(ctx, 32))
            val cols = spanCount.coerceAtLeast(1)
            val colW = (totalW / cols).coerceAtLeast(dp(ctx, 96))
            val innerW = (colW - dp(ctx, 18)).coerceAtLeast(dp(ctx, 84))
            return if (isLive) {
                (innerW * 0.62f).toInt().coerceIn(dp(ctx, 72), dp(ctx, 200))
            } else {
                (innerW * 1.48f).toInt().coerceIn(dp(ctx, 130), dp(ctx, 380))
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            val t = ThemeEngine.tokens
            if (parent.width > 0) lastMeasuredParentW = parent.width
            val posterH = computePosterHeightPx(ctx, lastMeasuredParentW, isLive = false)
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = ThemeEngine.cardSelector(ctx)
                setPadding(dp(ctx, 5), dp(ctx, 5), dp(ctx, 5), dp(ctx, 7))
                isFocusable = true
                isFocusableInTouchMode = false
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 6))
                }
            }
            val box = FrameLayout(ctx).apply { id = 0x52000 }
            val iv = ImageView(ctx).apply { id = 0x52001; scaleType = ImageView.ScaleType.CENTER_CROP }
            val ratingTv = TextView(ctx).apply {
                id = 0x52007
                setTextColor(Color.WHITE)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                background = pillBg(ctx, Color.parseColor("#CC0F172A"))
                setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1))
                visibility = View.GONE
            }
            val qualTv = TextView(ctx).apply {
                id = 0x52008
                setTextColor(Color.WHITE)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                background = pillBg(ctx, ThemeEngine.blendAlpha(t.accent, 0.85f))
                setPadding(dp(ctx, 5), dp(ctx, 1), dp(ctx, 5), dp(ctx, 1))
                visibility = View.GONE
            }
            val star = UiIcons.makeIconView(ctx, R.drawable.ic_ui_star_filled, 13, Color.parseColor("#FFFFD166")).apply {
                id = 0x52002
                background = pillBg(ctx, Color.parseColor("#AA000000"))
                setPadding(dp(ctx, 3), dp(ctx, 3), dp(ctx, 3), dp(ctx, 3))
            }
            val progWrap = FrameLayout(ctx).apply {
                id = 0x52005
                setBackgroundColor(ThemeEngine.progressColors().first)
                visibility = View.GONE
            }
            val progFill = View(ctx).apply {
                id = 0x52006
                setBackgroundColor(ThemeEngine.progressColors().second)
            }
            progWrap.addView(progFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))
            box.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            box.addView(ratingTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                topMargin = dp(ctx, 4); marginStart = dp(ctx, 4)
            })
            box.addView(star, FrameLayout.LayoutParams(dp(ctx, 19), dp(ctx, 19), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(ctx, 4); marginEnd = dp(ctx, 4)
            })
            box.addView(qualTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                bottomMargin = dp(ctx, 6); marginStart = dp(ctx, 4)
            })
            box.addView(progWrap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 4), Gravity.BOTTOM))
            val title = TextView(ctx).apply {
                id = 0x52003; setTextColor(t.text); typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * (fontScale / 100f))
                minLines = 2; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(ctx, 2), dp(ctx, 4), dp(ctx, 2), 0)
            }
            val meta = TextView(ctx).apply {
                id = 0x52004; setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * (fontScale / 100f)); maxLines = 1
                ellipsize = TextUtils.TruncateAt.END; setPadding(dp(ctx, 2), 0, dp(ctx, 2), 0)
            }
            card.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, posterH))
            card.addView(title)
            card.addView(meta)
            return object : RecyclerView.ViewHolder(card) {}
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.contains(PAYLOAD_ENRICH)) {
                val item = items.getOrNull(position) ?: return
                val ctx = holder.itemView.context
                val t = ThemeEngine.tokens
                val iv = holder.itemView.findViewById<ImageView>(0x52001)
                val qualTv = holder.itemView.findViewById<TextView>(0x52008)
                val isLive = item.kind == "live"
                val targetPosterH = computePosterHeightPx(ctx, lastMeasuredParentW, isLive)
                val reqW = (targetPosterH / 1.48f).toInt().coerceIn(140, 280)
                if (item.logo.isNotEmpty()) {
                    PosterLoader.load(iv, item.logo, reqW, targetPosterH.coerceIn(180, 400), preserveAlpha = isLive)
                }
                qualTv.text = item.quality
                qualTv.visibility = if (item.quality.isNotEmpty()) View.VISIBLE else View.GONE
                if (item.quality.isNotEmpty()) {
                    val isLow = LOW_Q_RE.containsMatchIn(item.quality)
                    qualTv.background = pillBg(ctx, if (isLow) ThemeEngine.blendAlpha(t.danger, 0.9f) else ThemeEngine.blendAlpha(t.accent, 0.85f))
                }
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = items[position]
            val ctx = holder.itemView.context
            val t = ThemeEngine.tokens
            val box = holder.itemView.findViewById<FrameLayout>(0x52000)
            val iv = holder.itemView.findViewById<ImageView>(0x52001)
            val star = holder.itemView.findViewById<ImageView>(0x52002)
            val title = holder.itemView.findViewById<TextView>(0x52003)
            val meta = holder.itemView.findViewById<TextView>(0x52004)
            val progWrap = holder.itemView.findViewById<FrameLayout>(0x52005)
            val progFill = holder.itemView.findViewById<View>(0x52006)
            val ratingTv = holder.itemView.findViewById<TextView>(0x52007)
            val qualTv = holder.itemView.findViewById<TextView>(0x52008)

            val isLive = item.kind == "live"
            val targetPosterH = computePosterHeightPx(ctx, lastMeasuredParentW, isLive)
            if (box.layoutParams.height != targetPosterH) {
                box.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, targetPosterH)
            }
            iv.scaleType = if (isLive) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP

            title.text = item.displayTitle
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * (fontScale / 100f))
            meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * (fontScale / 100f))
            star.visibility = if (item.isFavorite) View.VISIBLE else View.GONE

            ratingTv.text = item.rating
            ratingTv.visibility = if (item.rating.isNotEmpty()) View.VISIBLE else View.GONE
            qualTv.text = item.quality
            qualTv.visibility = if (item.quality.isNotEmpty()) View.VISIBLE else View.GONE
            if (item.quality.isNotEmpty()) {
                val isLow = LOW_Q_RE.containsMatchIn(item.quality)
                qualTv.background = pillBg(ctx, if (isLow) ThemeEngine.blendAlpha(t.danger, 0.9f) else ThemeEngine.blendAlpha(t.accent, 0.85f))
            }

            val parts = mutableListOf<String>()
            if (item.year.isNotEmpty()) parts.add(item.year)
            if (item.size.isNotEmpty()) parts.add(item.size)
            if (item.seeds >= 0) parts.add("↑${item.seeds}")
            if (item.leeches >= 0) parts.add("↓${item.leeches}")
            meta.text = parts.joinToString(" · ")
            meta.setTextColor(if (item.seeds > 0) t.ok else t.text3)

            val prog = progressOf(item)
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
            val reqW = (targetPosterH / 1.48f).toInt().coerceIn(140, 280)
            PosterLoader.load(iv, item.logo, reqW, targetPosterH.coerceIn(180, 400), preserveAlpha = isLive)
            holder.itemView.setOnFocusChangeListener { _, has -> if (has) onFocus(position) }
            holder.itemView.setOnClickListener { onClick(item, items) }
            holder.itemView.setOnLongClickListener { onLongClick(item); true }
        }
    }

    private class PortalListAdapter(
        private val rows: MutableList<Pair<UiMediaItem, Boolean>>,
        private var fontScale: Int,
        private val timezoneOffset: Int,
        private var epgMap: Map<String, JSONArray>,
        private var epgIconMap: Map<String, String>,
        private val progressOf: (UiMediaItem) -> Float,
        private val onFocus: (UiMediaItem, Boolean, Int) -> Unit,
        private val onClick: (UiMediaItem, Boolean) -> Unit,
        private val onLongClick: (UiMediaItem) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val timeFmt = SimpleDateFormat("HH:mm", LanguageManager.activeLocale(com.sergplayer.lite.SergApp.instance)).apply {
            timeZone = UiScaleHelper.resolveTimeZone(com.sergplayer.lite.SergApp.instance, timezoneOffset)
        }

        fun updateRows(newRows: List<Pair<UiMediaItem, Boolean>>) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        }

        fun updateFontScale(newScale: Int) {
            fontScale = newScale
            notifyDataSetChanged()
        }

        fun updateEpg(newMap: Map<String, JSONArray>, newIcons: Map<String, String>) {
            epgMap = newMap
            epgIconMap = newIcons
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            val t = ThemeEngine.tokens
            val wrap = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = ThemeEngine.cardSelector(ctx)
                isFocusable = true
                isFocusableInTouchMode = false
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(ctx, 5)
                }
            }
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 8), dp(ctx, 7), dp(ctx, 10), dp(ctx, 6))
            }
            val logoBox = FrameLayout(ctx).apply { id = 0x53010 }
            val logoInitTv = TextView(ctx).apply {
                id = 0x53011
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                visibility = View.GONE
            }
            val iv = ImageView(ctx).apply { id = 0x53001; scaleType = ImageView.ScaleType.CENTER_CROP }
            logoBox.addView(logoInitTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            logoBox.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 10), 0, dp(ctx, 8), 0)
            }
            val title = TextView(ctx).apply {
                id = 0x53002; setTextColor(t.text); typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f * (fontScale / 100f))
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            }
            val meta = TextView(ctx).apply {
                id = 0x53003; setTextColor(t.text3); typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * (fontScale / 100f))
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(title)
            textCol.addView(meta)

            // Dedicated right-side EPG schedule column for TV (`live`) rows (matches webOS `.row-epg`)
            val epgCol = LinearLayout(ctx).apply {
                id = 0x53012
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 10), 0, dp(ctx, 4), 0)
                visibility = View.GONE
            }
            val epgNowTv = TextView(ctx).apply {
                id = 0x53013
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * (fontScale / 100f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val epgNextTv = TextView(ctx).apply {
                id = 0x53014
                setTextColor(t.text3)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * (fontScale / 100f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
            }
            val epgBarTrack = FrameLayout(ctx).apply {
                id = 0x53015
                setBackgroundColor(ThemeEngine.progressColors().first)
                visibility = View.GONE
            }
            val epgBarFill = View(ctx).apply {
                id = 0x53016
                setBackgroundColor(ThemeEngine.progressColors().second)
            }
            epgBarTrack.addView(epgBarFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))
            epgCol.addView(epgNowTv)
            epgCol.addView(epgBarTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 3)).apply {
                topMargin = dp(ctx, 3); bottomMargin = dp(ctx, 2)
            })
            epgCol.addView(epgNextTv)

            val watchBadge = TextView(ctx).apply {
                id = 0x53005
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                background = ThemeEngine.chipDrawable(ctx, ThemeEngine.blendAlpha(t.accent, 0.28f), t.accent)
                setPadding(dp(ctx, 6), dp(ctx, 1), dp(ctx, 6), dp(ctx, 1))
                visibility = View.GONE
            }
            val chevron = UiIcons.makeIconView(ctx, R.drawable.ic_ui_chevron_right, 16, t.text3).apply {
                id = 0x53004
            }
            val progWrap = FrameLayout(ctx).apply {
                id = 0x53006
                setBackgroundColor(ThemeEngine.progressColors().first)
                visibility = View.GONE
            }
            val progFill = View(ctx).apply {
                id = 0x53007
                setBackgroundColor(ThemeEngine.progressColors().second)
            }
            progWrap.addView(progFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))

            row.addView(logoBox, LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 50)))
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(epgCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f))
            row.addView(watchBadge)
            row.addView(chevron, LinearLayout.LayoutParams(dp(ctx, 16), dp(ctx, 16)).apply { marginStart = dp(ctx, 6) })
            wrap.addView(row)
            wrap.addView(progWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 3)))
            return object : RecyclerView.ViewHolder(wrap) {}
        }

        override fun getItemCount(): Int = rows.size
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val (item, isSim) = rows[position]
            val ctx = holder.itemView.context
            val t = ThemeEngine.tokens
            val logoBox = holder.itemView.findViewById<FrameLayout>(0x53010)
            val logoInitTv = holder.itemView.findViewById<TextView>(0x53011)
            val iv = holder.itemView.findViewById<ImageView>(0x53001)
            val title = holder.itemView.findViewById<TextView>(0x53002)
            val meta = holder.itemView.findViewById<TextView>(0x53003)
            val chev = holder.itemView.findViewById<ImageView>(0x53004)
            val watchBadge = holder.itemView.findViewById<TextView>(0x53005)
            val progWrap = holder.itemView.findViewById<FrameLayout>(0x53006)
            val progFill = holder.itemView.findViewById<View>(0x53007)
            val epgCol = holder.itemView.findViewById<LinearLayout>(0x53012)
            val epgNowTv = holder.itemView.findViewById<TextView>(0x53013)
            val epgNextTv = holder.itemView.findViewById<TextView>(0x53014)
            val epgBarTrack = holder.itemView.findViewById<FrameLayout>(0x53015)
            val epgBarFill = holder.itemView.findViewById<View>(0x53016)

            val isLive = item.kind == "live"
            title.text = if (item.number > 0 && isLive) "${item.number}. ${item.displayTitle}" else item.displayTitle
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f * (fontScale / 100f))
            meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * (fontScale / 100f))
            epgNowTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * (fontScale / 100f))
            epgNextTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * (fontScale / 100f))

            if (item.isFavorite) {
                val starDrawable = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_ui_star_filled)?.mutate()
                val sz = dp(ctx, 13)
                starDrawable?.setBounds(0, 0, sz, sz)
                val starColor = Color.parseColor("#FFFFD166")
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    starDrawable?.colorFilter = android.graphics.BlendModeColorFilter(starColor, android.graphics.BlendMode.SRC_IN)
                } else {
                    @Suppress("DEPRECATION")
                    starDrawable?.setColorFilter(starColor, android.graphics.PorterDuff.Mode.SRC_IN)
                }
                title.setCompoundDrawables(starDrawable, null, null, null)
                title.compoundDrawablePadding = dp(ctx, 5)
            } else {
                title.setCompoundDrawables(null, null, null, null)
            }

            val epgKey = item.id.ifBlank { item.url }
            val resolvedLogo = item.logo.ifBlank { if (isLive) epgIconMap[epgKey].orEmpty() else "" }

            if (isLive) {
                // WebOS `.portal-row.live-row`: landscape logo box with XMLTV icon fallback & 2-letter initials
                val lw = dp(ctx, 48)
                val lh = dp(ctx, 36)
                if (logoBox.layoutParams.width != lw || logoBox.layoutParams.height != lh) {
                    logoBox.layoutParams = LinearLayout.LayoutParams(lw, lh)
                }
                logoBox.visibility = View.VISIBLE
                logoBox.background = pillBg(ctx, t.surface2)
                logoBox.setPadding(dp(ctx, 3), dp(ctx, 2), dp(ctx, 3), dp(ctx, 2))
                iv.scaleType = ImageView.ScaleType.FIT_CENTER
                val initials = item.cleanTitle.replace(Regex("""[^\p{L}\p{N}\s]"""), "").trim()
                    .split(Regex("""\s+""")).filter { it.isNotEmpty() }.take(2)
                    .joinToString("") { it.take(1).uppercase(Locale.getDefault()) }
                    .ifBlank { item.cleanTitle.take(2).uppercase(Locale.getDefault()) }
                logoInitTv.text = initials
                if (resolvedLogo.isNotEmpty()) {
                    logoInitTv.visibility = View.GONE
                    iv.visibility = View.VISIBLE
                    iv.setImageDrawable(null)
                    PosterLoader.load(iv, resolvedLogo, 112, 84, showPlaceholder = false, preserveAlpha = true) {
                        iv.visibility = View.GONE
                        logoInitTv.visibility = View.VISIBLE
                    }
                } else {
                    iv.tag = ""
                    iv.setImageDrawable(null)
                    iv.visibility = View.GONE
                    logoInitTv.visibility = View.VISIBLE
                }

                // Inline right-side EPG (Now + progress bar + Next)
                meta.text = item.group
                meta.setTextColor(t.text3)
                meta.visibility = if (item.group.isNotEmpty()) View.VISIBLE else View.GONE

                val epgArr = epgMap[epgKey]
                val p0 = epgArr?.optJSONObject(0)
                if (p0 != null) {
                    epgCol.visibility = View.VISIBLE
                    val sTs = p0.optLong("startTs", 0L)
                    val eTs = p0.optLong("stopTs", 0L)
                    val nowSec = System.currentTimeMillis() / 1000L
                    val epgProg = if (eTs > sTs && nowSec >= sTs) {
                        ((nowSec - sTs).toFloat() / (eTs - sTs).toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    val tStr = "${timeFmt.format(Date(sTs * 1000L))}–${timeFmt.format(Date(eTs * 1000L))}"
                    epgNowTv.text = "$tStr  ${p0.optString("title")}"
                    epgNowTv.setTextColor(t.accent)
                    if (epgProg > 0.01f) {
                        epgBarTrack.visibility = View.VISIBLE
                        epgBarTrack.post {
                            val w = epgBarTrack.width
                            if (w > 0) {
                                epgBarFill.layoutParams = FrameLayout.LayoutParams((w * epgProg).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
                            }
                        }
                    } else {
                        epgBarTrack.visibility = View.GONE
                    }
                    val p1 = epgArr.optJSONObject(1)
                    if (p1 != null) {
                        val nStart = timeFmt.format(Date(p1.optLong("startTs", 0L) * 1000L))
                        epgNextTv.text = "${ctx.getString(R.string.desc_epg_next)} $nStart  ${p1.optString("title")}"
                        epgNextTv.visibility = View.VISIBLE
                    } else {
                        epgNextTv.visibility = View.GONE
                    }
                } else {
                    epgCol.visibility = View.GONE
                }
                chev.visibility = View.GONE
                progWrap.visibility = View.GONE
                watchBadge.visibility = View.GONE
            } else {
                // Non-live row (catalog / releases / episodes)
                epgCol.visibility = View.GONE
                logoInitTv.visibility = View.GONE
                logoBox.background = null
                logoBox.setPadding(0, 0, 0, 0)
                val pw = dp(ctx, 36)
                val ph = dp(ctx, 50)
                if (logoBox.layoutParams.width != pw || logoBox.layoutParams.height != ph) {
                    logoBox.layoutParams = LinearLayout.LayoutParams(pw, ph)
                }
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                if (resolvedLogo.isNotEmpty()) {
                    logoBox.visibility = View.VISIBLE
                    iv.visibility = View.VISIBLE
                    PosterLoader.load(iv, resolvedLogo, 96, 140)
                } else {
                    logoBox.visibility = View.GONE
                }

                meta.visibility = View.VISIBLE
                val parts = mutableListOf<String>()
                if (isSim) {
                    parts.add(ctx.getString(R.string.portal_similar_releases))
                    if (item.year.isNotEmpty()) parts.add(item.year)
                }
                if (item.group.isNotEmpty() && !isSim) parts.add(item.group)
                if (item.quality.isNotEmpty()) parts.add(item.quality)
                if (item.size.isNotEmpty()) parts.add(item.size)
                if (item.seeds >= 0) parts.add("↑${item.seeds}")
                if (item.leeches >= 0) parts.add("↓${item.leeches}")
                if (item.translation.isNotEmpty()) parts.add(item.translation)
                meta.text = parts.joinToString("  ·  ")
                meta.setTextColor(if (item.seeds > 0) t.ok else t.text3)

                chev.visibility = if (item.kind == "page" || isSim) View.VISIBLE else View.GONE

                val prog = progressOf(item)
                if (prog > 0.01f) {
                    progWrap.visibility = View.VISIBLE
                    progWrap.post {
                        val w = progWrap.width
                        if (w > 0) {
                            progFill.layoutParams = FrameLayout.LayoutParams((w * prog.coerceIn(0f, 1f)).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
                        }
                    }
                    watchBadge.text = if (prog >= 0.90f) "✓" else "${(prog * 100).toInt()}%"
                    watchBadge.visibility = View.VISIBLE
                } else {
                    progWrap.visibility = View.GONE
                    watchBadge.visibility = View.GONE
                }
            }

            holder.itemView.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onFocus(item, isSim, position)
            }
            holder.itemView.setOnClickListener { onClick(item, isSim) }
            holder.itemView.setOnLongClickListener { onLongClick(item); true }
        }
    }

    private fun pillBg(ctx: android.content.Context, color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(ctx, 4).toFloat()
    }

    private fun dp(ctx: android.content.Context, v: Int): Int = FocusTrapDialog.dp(ctx, v)
}
