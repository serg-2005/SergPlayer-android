package com.sergplayer.lite.ui

import android.app.Activity
import android.graphics.Color
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.PosterLoader
import com.sergplayer.lite.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Dedicated 2-pane TV / IPTV screen matching webOS `aSergPlayer4/app/src/ui/screens/Tv.tsx`:
 *  - Source switcher tabs (all enabled M3U / Xtream / FXML live playlists)
 *  - Left pane (32%): All channels, ★ Favorites, and sorted groups with counts
 *  - Right pane (68%): Channel list with logos, channel numbers, ★ favorite star, live EPG now/next + progress bar
 *  - Auto-loads EPG from playlist `url-tvg` / `source.epgUrl` / Xtream `xmltv.php` when EPG DB is empty
 */
object TvScreen {

    fun build(
        activity: Activity,
        scope: CoroutineScope,
        initialFontScale: Int,
        timezoneOffset: Int,
        onPlayChannel: (UiMediaItem, List<UiMediaItem>) -> Unit,
        onToggleFavorite: (UiMediaItem, (Boolean) -> Unit) -> Unit,
        onOpenSources: () -> Unit,
    ): View {
        val t = ThemeEngine.tokens
        var fontScale = initialFontScale.coerceIn(75, 175)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 12))
        }

        // Top bar: source tabs + refresh + EPG refresh
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 8))
        }
        val tabsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
        }
        val tabsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabsScroll.addView(tabsRow)
        val btnRefresh = UiIcons.makeIconOnlyButton(
            activity,
            iconRes = R.drawable.ic_ui_refresh,
            widthDp = UiIcons.HEIGHT_ROW1_DP,
            heightDp = UiIcons.HEIGHT_ROW1_DP,
            iconSizeDp = 17,
            contentDesc = activity.getString(R.string.common_refresh),
        )
        val btnSources = UiIcons.makeToolbarButton(activity, activity.getString(R.string.rail_sources), R.drawable.ic_ui_folder, heightDp = UiIcons.HEIGHT_ROW1_DP).apply {
            setOnClickListener { onOpenSources() }
        }
        topBar.addView(tabsScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(btnRefresh, LinearLayout.LayoutParams(dp(activity, UiIcons.HEIGHT_ROW1_DP), dp(activity, UiIcons.HEIGHT_ROW1_DP)).apply { marginStart = dp(activity, 6) })
        topBar.addView(btnSources, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, UiIcons.HEIGHT_ROW1_DP)).apply { marginStart = dp(activity, 6) })
        root.addView(topBar)

        val split = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val groupsRv = RecyclerView(activity).apply { layoutManager = LinearLayoutManager(activity) }
        val channelsRv = RecyclerView(activity).apply { layoutManager = LinearLayoutManager(activity) }
        val emptyTv = TextView(activity).apply {
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        split.addView(groupsRv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.30f).apply { marginEnd = dp(activity, 10) })
        split.addView(channelsRv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.70f))
        root.addView(emptyTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(split, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        var tvSources = emptyList<JSONObject>()
        var activeSourceIdx = 0
        var folderGroups = emptyList<UiMediaItem>() // for folder-based TV plugins like FreeTV
        var allChannels = mutableListOf<UiMediaItem>()
        var activeGroup = "__all__"
        var activeSourceEpgUrl = ""
        var epgMap: Map<String, JSONArray> = emptyMap()
        var epgIconMap: Map<String, String> = emptyMap()

        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
            if (timezoneOffset != 0) {
                val sign = if (timezoneOffset >= 0) "+" else "-"
                timeZone = TimeZone.getTimeZone("GMT$sign${kotlin.math.abs(timezoneOffset)}")
            }
        }

        fun filteredChannels(): List<UiMediaItem> = when {
            folderGroups.isNotEmpty() -> allChannels
            activeGroup == "__all__" -> allChannels
            activeGroup == "__fav__" -> allChannels.filter { it.isFavorite }
            else -> allChannels.filter { it.group == activeGroup }
        }

        lateinit var renderChannels: () -> Unit
        lateinit var loadSource: (Int, Boolean) -> Unit

        fun fetchEpgForCurrentChannels(items: List<UiMediaItem>, extraEpgUrl: String) {
            if (items.isEmpty()) return
            scope.launch {
                suspend fun queryLive() {
                    val chArr = JSONArray()
                    for (ch in items.take(400)) {
                        chArr.put(JSONObject().put("key", ch.id.ifBlank { ch.url }).put("tvgId", ch.tvgId).put("name", ch.cleanTitle))
                    }
                    val epgResp = CoreBridge.call("epg.batchLive", JSONObject().put("channels", chArr))
                    if (!root.isAttachedToWindow || !epgResp.optBoolean("ok")) return
                    val d = CoreBridge.optDataObject(epgResp)
                    val pMap = mutableMapOf<String, JSONArray>()
                    val iMap = mutableMapOf<String, String>()
                    val ks = d.keys()
                    while (ks.hasNext()) {
                        val k = ks.next()
                        val entry = d.optJSONObject(k) ?: continue
                        val progs = entry.optJSONArray("programs")
                        if (progs != null && progs.length() > 0) pMap[k] = progs
                        val icon = entry.optString("icon", "").trim()
                        if (icon.isNotEmpty()) iMap[k] = icon
                    }
                    if (pMap.isNotEmpty() || iMap.isNotEmpty()) {
                        epgMap = pMap
                        epgIconMap = iMap
                        renderChannels()
                    }
                }

                queryLive()

                val p1 = JSONObject().put("stage", 1)
                if (extraEpgUrl.isNotEmpty()) p1.put("urls", extraEpgUrl)
                val r1 = CoreBridge.call("epg.ensureLoaded", p1)
                if (!root.isAttachedToWindow) return@launch
                val d1 = CoreBridge.optDataObject(r1)
                if (r1.optBoolean("ok") && !d1.optBoolean("cached", false)) {
                    queryLive()
                }
                if (d1.optBoolean("hasMore", false)) {
                    val p2 = JSONObject().put("stage", 2)
                    if (extraEpgUrl.isNotEmpty()) p2.put("urls", extraEpgUrl)
                    val r2 = CoreBridge.call("epg.ensureLoaded", p2)
                    if (root.isAttachedToWindow && r2.optBoolean("ok")) {
                        queryLive()
                    }
                }
            }
        }

        renderChannels = {
            val chs = filteredChannels()
            channelsRv.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val wrap = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = ThemeEngine.cardSelector(activity)
                        isFocusable = true
                        isFocusableInTouchMode = false
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(activity, 5)
                        }
                    }
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(activity, 10), dp(activity, 7), dp(activity, 10), dp(activity, 6))
                    }
                    val logoBox = FrameLayout(activity).apply {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(t.surface2)
                            cornerRadius = dp(activity, 4).toFloat()
                        }
                        setPadding(dp(activity, 3), dp(activity, 2), dp(activity, 3), dp(activity, 2))
                    }
                    val logoInit = TextView(activity).apply {
                        id = 0x61007
                        setTextColor(t.text2)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        gravity = Gravity.CENTER
                    }
                    val logo = ImageView(activity).apply { id = 0x61001; scaleType = ImageView.ScaleType.FIT_CENTER }
                    logoBox.addView(logoInit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    logoBox.addView(logo, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

                    val textCol = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(activity, 10), 0, dp(activity, 8), 0)
                    }
                    val nameTv = TextView(activity).apply {
                        id = 0x61002; setTextColor(t.text); typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f * (fontScale / 100f)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    }
                    val epgTv = TextView(activity).apply {
                        id = 0x61003; setTextColor(t.accent); typeface = ThemeEngine.typeface()
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * (fontScale / 100f)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    }
                    val epgNextTv = TextView(activity).apply {
                        id = 0x61008; setTextColor(t.text3); typeface = ThemeEngine.typeface()
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * (fontScale / 100f)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                        visibility = View.GONE
                    }
                    textCol.addView(nameTv); textCol.addView(epgTv); textCol.addView(epgNextTv)
                    val starIv = UiIcons.makeIconView(activity, R.drawable.ic_ui_star_filled, 15, Color.parseColor("#FFFFD166")).apply { id = 0x61004; visibility = View.GONE }
                    val progWrap = FrameLayout(activity).apply {
                        id = 0x61005; setBackgroundColor(ThemeEngine.progressColors().first); visibility = View.GONE
                    }
                    val progFill = View(activity).apply { id = 0x61006; setBackgroundColor(ThemeEngine.progressColors().second) }
                    progWrap.addView(progFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))
                    row.addView(logoBox, LinearLayout.LayoutParams(dp(activity, 46), dp(activity, 34)))
                    row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(starIv)
                    wrap.addView(row)
                    wrap.addView(progWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 3)))
                    return object : RecyclerView.ViewHolder(wrap) {}
                }

                override fun getItemCount(): Int = chs.size
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    val ch = chs[position]
                    val logo = holder.itemView.findViewById<ImageView>(0x61001)
                    val logoInit = holder.itemView.findViewById<TextView>(0x61007)
                    val nameTv = holder.itemView.findViewById<TextView>(0x61002)
                    val epgTv = holder.itemView.findViewById<TextView>(0x61003)
                    val epgNextTv = holder.itemView.findViewById<TextView>(0x61008)
                    val starIv = holder.itemView.findViewById<ImageView>(0x61004)
                    val progWrap = holder.itemView.findViewById<FrameLayout>(0x61005)
                    val progFill = holder.itemView.findViewById<View>(0x61006)

                    val chKey = ch.id.ifBlank { ch.url }
                    nameTv.text = if (ch.number > 0) "${ch.number}. ${ch.cleanTitle}" else ch.cleanTitle
                    starIv.visibility = if (ch.isFavorite) View.VISIBLE else View.GONE
                    val resolvedLogo = ch.logo.ifBlank { epgIconMap[chKey].orEmpty() }
                    val initials = ch.cleanTitle.replace(Regex("""[^\p{L}\p{N}\s]"""), "").trim()
                        .split(Regex("""\s+""")).filter { it.isNotEmpty() }.take(2)
                        .joinToString("") { it.take(1).uppercase(Locale.getDefault()) }
                        .ifBlank { ch.cleanTitle.take(2).uppercase(Locale.getDefault()) }
                    logoInit.text = initials
                    if (resolvedLogo.isNotEmpty()) {
                        logoInit.visibility = View.GONE
                        logo.visibility = View.VISIBLE
                        logo.setImageDrawable(null)
                        PosterLoader.load(logo, resolvedLogo, 112, 84, showPlaceholder = false, preserveAlpha = true) {
                            logo.visibility = View.GONE
                            logoInit.visibility = View.VISIBLE
                        }
                    } else {
                        logo.tag = ""
                        logo.setImageDrawable(null)
                        logo.visibility = View.GONE
                        logoInit.visibility = View.VISIBLE
                    }

                    val arr = epgMap[chKey]
                    val p0 = arr?.optJSONObject(0)
                    if (p0 != null) {
                        val sTs = p0.optLong("startTs", 0L)
                        val eTs = p0.optLong("stopTs", 0L)
                        val nowSec = System.currentTimeMillis() / 1000L
                        val frac = if (eTs > sTs && nowSec >= sTs) ((nowSec - sTs).toFloat() / (eTs - sTs).toFloat()).coerceIn(0f, 1f) else 0f
                        epgTv.text = "${timeFmt.format(Date(sTs * 1000L))}–${timeFmt.format(Date(eTs * 1000L))}  ${p0.optString("title")}"
                        epgTv.visibility = View.VISIBLE
                        val p1 = arr.optJSONObject(1)
                        if (p1 != null) {
                            val nStart = timeFmt.format(Date(p1.optLong("startTs", 0L) * 1000L))
                            epgNextTv.text = "${activity.getString(R.string.desc_epg_next)} $nStart  ${p1.optString("title")}"
                            epgNextTv.visibility = View.VISIBLE
                        } else {
                            epgNextTv.visibility = View.GONE
                        }
                        if (frac > 0.01f) {
                            progWrap.visibility = View.VISIBLE
                            progWrap.post {
                                if (progWrap.width > 0) {
                                    progFill.layoutParams = FrameLayout.LayoutParams((progWrap.width * frac).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
                                }
                            }
                        } else progWrap.visibility = View.GONE
                    } else {
                        epgTv.text = ch.group
                        epgTv.visibility = if (ch.group.isNotEmpty()) View.VISIBLE else View.GONE
                        epgNextTv.visibility = View.GONE
                        progWrap.visibility = View.GONE
                    }

                    holder.itemView.setOnClickListener {
                        val enrichedCh = if (ch.logo.isEmpty() && resolvedLogo.isNotEmpty()) {
                            UiMediaItem.fromJson(JSONObject(ch.raw.toString()).put("logo", resolvedLogo))
                        } else ch
                        onPlayChannel(enrichedCh, chs)
                    }
                    holder.itemView.setOnLongClickListener {
                        onToggleFavorite(ch) { added ->
                            for (i in allChannels.indices) {
                                if (allChannels[i].id == ch.id && allChannels[i].url == ch.url) {
                                    allChannels[i] = allChannels[i].copy(isFavorite = added)
                                }
                            }
                            renderChannels()
                        }
                        true
                    }
                }
            }
        }

        fun loadFolderGroup(grpItem: UiMediaItem, forceRefresh: Boolean = false) {
            activeGroup = grpItem.url
            scope.launch {
                val resp = CoreBridge.call(
                    "catalog.load",
                    JSONObject().put("url", grpItem.url).put("sourceType", "auto").put("root", false).put("refresh", forceRefresh),
                )
                if (!root.isAttachedToWindow) return@launch
                if (resp.optBoolean("ok")) {
                    val data = CoreBridge.optDataObject(resp)
                    val items = UiMediaItem.listFromJson(data.optJSONArray("items") ?: JSONArray())
                    allChannels = items.toMutableList()
                    renderChannels()
                    fetchEpgForCurrentChannels(items, activeSourceEpgUrl.ifBlank { data.optString("epgUrl", "") })
                }
            }
        }

        fun renderGroups() {
            if (folderGroups.isNotEmpty()) {
                groupsRv.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                        val btn = FocusTrapDialog.makeButton(activity, "").apply {
                            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                bottomMargin = dp(activity, 5)
                            }
                        }
                        return object : RecyclerView.ViewHolder(btn) {}
                    }
                    override fun getItemCount(): Int = folderGroups.size
                    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                        val g = folderGroups[position]
                        val btn = holder.itemView as TextView
                        btn.text = if (g.description.isNotEmpty()) "${g.cleanTitle} (${g.description})" else g.cleanTitle
                        btn.isSelected = g.url == activeGroup
                        btn.setTextColor(ThemeEngine.focusedTextColor(btn.hasFocus(), btn.isSelected))
                        btn.setOnClickListener {
                            loadFolderGroup(g)
                            notifyDataSetChanged()
                        }
                    }
                }
                return
            }
            val counts = allChannels.groupingBy { it.group }.eachCount()
            val favCount = allChannels.count { it.isFavorite }
            val grpEntries = mutableListOf(
                Triple("__all__", activity.getString(R.string.tv_all_channels), allChannels.size),
                Triple("__fav__", "★ ${activity.getString(R.string.nav_favorites)}", favCount),
            )
            counts.keys.filter { it.isNotEmpty() }.sorted().forEach { g ->
                grpEntries.add(Triple(g, g, counts[g] ?: 0))
            }
            groupsRv.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val btn = FocusTrapDialog.makeButton(activity, "").apply {
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(activity, 5)
                        }
                    }
                    return object : RecyclerView.ViewHolder(btn) {}
                }
                override fun getItemCount(): Int = grpEntries.size
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    val (gid, glbl, cnt) = grpEntries[position]
                    val btn = holder.itemView as TextView
                    btn.text = "$glbl ($cnt)"
                    btn.isSelected = gid == activeGroup
                    btn.setTextColor(ThemeEngine.focusedTextColor(btn.hasFocus(), btn.isSelected))
                    btn.setOnClickListener {
                        activeGroup = gid
                        notifyDataSetChanged()
                        renderChannels()
                    }
                }
            }
        }

        loadSource = { idx, forceRefresh ->
            activeSourceIdx = idx
            val src = tvSources.getOrNull(idx)
            if (src != null) {
                scope.launch {
                    val url = src.optString("url")
                    val stype = src.optString("type", "m3u")
                    val resp = CoreBridge.call(
                        "catalog.load",
                        JSONObject().put("url", url).put("sourceType", stype).put("root", true).put("refresh", forceRefresh),
                    )
                    if (!root.isAttachedToWindow) return@launch
                    if (resp.optBoolean("ok")) {
                        val data = CoreBridge.optDataObject(resp)
                        val items = UiMediaItem.listFromJson(data.optJSONArray("items") ?: JSONArray())
                        activeSourceEpgUrl = src.optString("epgUrl", "").ifBlank { data.optString("epgUrl", "") }
                        val isFolderSource = items.isNotEmpty() && items.all { it.kind == "page" }
                        if (isFolderSource) {
                            folderGroups = items
                            allChannels = mutableListOf()
                            activeGroup = items.first().url
                            renderGroups()
                            loadFolderGroup(items.first(), forceRefresh)
                        } else {
                            folderGroups = emptyList()
                            allChannels = items.toMutableList()
                            activeGroup = "__all__"
                            renderGroups()
                            renderChannels()
                            fetchEpgForCurrentChannels(items, activeSourceEpgUrl)
                        }
                    } else {
                        Toast.makeText(activity, resp.optString("error", activity.getString(R.string.common_error)), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnRefresh.setOnClickListener { loadSource(activeSourceIdx, true) }

        scope.launch {
            val arr = CoreBridge.optDataArray(CoreBridge.call("sources.list"))
            tvSources = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter { s ->
                s.optBoolean("enabled", true) &&
                    (s.optString("type") in listOf("m3u", "xtream", "fxml", "json") || s.optString("id") == "builtin:freetv")
            }
            if (!root.isAttachedToWindow) return@launch
            if (tvSources.isEmpty()) {
                split.visibility = View.GONE
                emptyTv.visibility = View.VISIBLE
                emptyTv.text = activity.getString(R.string.tv_no_playlists)
            } else {
                split.visibility = View.VISIBLE
                emptyTv.visibility = View.GONE
                tabsRow.removeAllViews()
                tvSources.forEachIndexed { idx, s ->
                    val chip = FocusTrapDialog.makeChipButton(activity, s.optString("name"), selected = idx == 0).apply {
                        setOnClickListener {
                            for (j in 0 until tabsRow.childCount) tabsRow.getChildAt(j).isSelected = (j == idx)
                            loadSource(idx, false)
                        }
                    }
                    tabsRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 6)
                    })
                }
                loadSource(0, false)
            }
        }

        return root
    }

    private fun dp(activity: Activity, v: Int): Int = FocusTrapDialog.dp(activity, v)
}
