package com.sergplayer.lite.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Html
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
import android.widget.ScrollView
import android.widget.TextView
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.PosterLoader
import com.sergplayer.lite.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Native Android TV port of `aSergPlayer4/app/src/ui/components/DescriptionPanel.tsx`.
 *  - Hero poster (scaled by `descriptionPosterScale`) + rating/quality/★ badges
 *  - Title + origTitle + release bar
 *  - Metadata chips (KP, IMDb, quality, badge, year)
 *  - Facts (country, genres, duration, translation, torrent stats)
 *  - Scrollable synopsis (HTML-safe, scaled by `descriptionFontScale`)
 *  - Director + clickable actor chips
 *  - IPTV EPG now/next block
 *  - Lazy debounced (250ms) `catalog.itemInfo` fetch (strictly preserving humor/TV-show torrent meta per AGENTS.md)
 */
class DescriptionPanelView(
    ctx: Context,
    private val scope: CoroutineScope,
    private val onActorClick: (name: String, slug: String) -> Unit,
) : LinearLayout(ctx) {

    companion object {
        private val itemInfoCache = LruCache<String, JSONObject>(120)
        private val itemInfoFailed = mutableSetOf<String>()
    }

    private var fontScale = 100
    private var posterScale = 100
    private var timezoneOffsetHours = 0
    private var infoJob: Job? = null
    private var epgJob: Job? = null
    private var activeKey = ""
    private var boundItem: UiMediaItem? = null

    fun setTimezoneOffset(hours: Int) { timezoneOffsetHours = hours }
    fun canScrollUp(): Boolean = scroll.canScrollVertically(-1)
    fun setFavoriteBadge(isFav: Boolean) {
        boundItem = boundItem?.copy(isFavorite = isFav)
        favBadge.visibility = if (isFav) VISIBLE else GONE
    }

    override fun onDetachedFromWindow() {
        infoJob?.cancel()
        epgJob?.cancel()
        super.onDetachedFromWindow()
    }

    private val scroll: ScrollView
    private val titleTv: TextView
    private val origTitleTv: TextView
    private val releaseBarRow: LinearLayout
    private val releaseBarTv: TextView
    private val heroRow: LinearLayout
    private val posterBox: FrameLayout
    private val posterIv: ImageView
    private val favBadge: ImageView
    private val chipsRow: LinearLayout
    private val factsBox: LinearLayout
    private val descTv: TextView
    private val creditsBox: LinearLayout
    private val epgBox: LinearLayout

    init {
        orientation = VERTICAL
        val t = ThemeEngine.tokens
        scroll = ScrollView(ctx).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isVerticalScrollBarEnabled = true
            // Block FocusFinder from skipping the synopsis and jumping straight to actors offscreen
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setPadding(dp(4), dp(2), dp(4), dp(2))
            setOnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) {
                    GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(1).coerceAtLeast(1), ThemeEngine.blendAlpha(t.accent, 0.7f))
                        cornerRadius = dp(6).toFloat()
                    }
                } else {
                    null
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            val canScroll = canScrollVertically(1)
                            val firstActor = findFirstActorCard()
                            val actorsVisible = firstActor != null &&
                                creditsBox.childCount > 0 &&
                                (creditsBox.top <= scrollY + height - dp(48) || !canScroll)
                            if (canScroll && !actorsVisible) {
                                smoothScrollBy(0, dp(96))
                                return@setOnKeyListener true
                            }
                            if (actorsVisible && firstActor != null) {
                                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                                firstActor.requestFocus()
                                return@setOnKeyListener true
                            }
                            if (canScroll) {
                                smoothScrollBy(0, dp(96))
                                return@setOnKeyListener true
                            }
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (canScrollVertically(-1)) {
                                smoothScrollBy(0, -dp(96))
                                return@setOnKeyListener true
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> return@setOnKeyListener true
                    }
                }
                false
            }
        }
        val inner = LinearLayout(ctx).apply {
            orientation = VERTICAL
            setPadding(dp(2), dp(6), dp(4), dp(12))
        }

        titleTv = TextView(ctx).apply {
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        origTitleTv = TextView(ctx).apply {
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            visibility = GONE
        }
        releaseBarRow = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(5))
            visibility = GONE
        }
        releaseBarTv = TextView(ctx).apply {
            setTextColor(t.accent)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2), 0, dp(4))
            visibility = GONE
        }

        heroRow = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(4), 0, dp(8))
        }
        posterBox = FrameLayout(ctx)
        posterIv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        favBadge = UiIcons.makeIconView(ctx, R.drawable.ic_ui_star_filled, 14, Color.parseColor("#FFFFD166")).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#AA000000"))
                cornerRadius = dp(4).toFloat()
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            visibility = GONE
        }
        posterBox.addView(posterIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        posterBox.addView(favBadge, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(4); marginEnd = dp(4)
        })

        val metaCol = LinearLayout(ctx).apply {
            orientation = VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        chipsRow = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        factsBox = LinearLayout(ctx).apply { orientation = VERTICAL }
        metaCol.addView(chipsRow)
        metaCol.addView(factsBox)

        heroRow.addView(posterBox, LayoutParams(dp(124), dp(184)))
        heroRow.addView(metaCol, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        descTv = TextView(ctx).apply {
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(2).toFloat(), 1.15f)
            setPadding(0, dp(4), 0, dp(8))
        }
        creditsBox = LinearLayout(ctx).apply { orientation = VERTICAL }
        epgBox = LinearLayout(ctx).apply {
            orientation = VERTICAL
            visibility = GONE
            setPadding(0, dp(6), 0, 0)
        }

        inner.addView(titleTv)
        inner.addView(origTitleTv)
        inner.addView(releaseBarRow)
        inner.addView(releaseBarTv)
        inner.addView(heroRow)
        inner.addView(descTv)
        inner.addView(creditsBox)
        inner.addView(epgBox)
        scroll.addView(inner)
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun applyScales(descFontScale: Int, descPosterScale: Int) {
        fontScale = descFontScale.coerceIn(75, 175)
        posterScale = descPosterScale.coerceIn(60, 160)
        val f = fontScale / 100f
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f * f)
        origTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * f)
        descTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f * f)
        val pw = dp((124 * (posterScale / 100f)).toInt().coerceIn(76, 208))
        val ph = (pw * 1.48f).toInt()
        posterBox.layoutParams = LayoutParams(pw, ph)
    }

    private fun findFirstActorCard(): View? {
        for (i in 0 until creditsBox.childCount) {
            val ch = creditsBox.getChildAt(i)
            if (ch is HorizontalScrollView && ch.childCount > 0) {
                val row = ch.getChildAt(0) as? ViewGroup ?: continue
                if (row.childCount > 0) return row.getChildAt(0)
            }
        }
        return null
    }

    fun bind(
        item: UiMediaItem?,
        fallbackTitle: String = "",
        fallbackDesc: String = "",
        fallbackPoster: String = "",
        staticMeta: Boolean = false,
        releaseInfo: UiReleaseInfo? = null,
    ) {
        infoJob?.cancel()
        epgJob?.cancel()
        scroll.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        scroll.scrollTo(0, 0)
        boundItem = item
        if (item == null) {
            activeKey = ""
            titleTv.text = fallbackTitle.ifBlank { context.getString(R.string.desc_select_hint) }
            origTitleTv.visibility = GONE
            releaseBarRow.visibility = GONE
            releaseBarTv.visibility = GONE
            favBadge.visibility = GONE
            posterBox.visibility = if (fallbackPoster.isNotEmpty()) VISIBLE else GONE
            chipsRow.removeAllViews()
            factsBox.removeAllViews()
            creditsBox.removeAllViews()
            epgBox.visibility = GONE
            setDescriptionText(fallbackDesc)
            if (fallbackPoster.isNotEmpty()) PosterLoader.load(posterIv, fallbackPoster, 240, 360)
            return
        }

        activeKey = item.id.ifBlank { item.url }
        titleTv.text = item.cleanTitle
        origTitleTv.text = item.origTitle
        origTitleTv.visibility = if (item.origTitle.isNotEmpty() && item.origTitle != item.cleanTitle) VISIBLE else GONE

        val relParts = mutableListOf<String>()
        if (item.sourceName.isNotEmpty()) relParts.add(item.sourceName)
        if (item.tag.isNotEmpty()) relParts.add(item.tag.trimStart('·', ' '))
        if (item.group.isNotEmpty()) relParts.add(item.group)
        releaseBarTv.text = relParts.joinToString("  ·  ")
        releaseBarTv.visibility = if (releaseInfo == null && relParts.isNotEmpty()) VISIBLE else GONE
        renderReleaseBar(releaseInfo)

        favBadge.visibility = if (item.isFavorite) VISIBLE else GONE
        val posterUrl = item.logo.ifBlank { fallbackPoster }
        if (item.kind == "live" && posterUrl.isEmpty()) {
            posterBox.visibility = GONE
        } else {
            posterBox.visibility = VISIBLE
            PosterLoader.load(posterIv, posterUrl, 260, 390)
        }

        renderChips(item, hideQuality = releaseInfo != null)
        renderFacts(item, overrideTranslation = releaseInfo?.translation, hideTorrent = releaseInfo != null)
        val bestDesc = when {
            item.description.length >= 40 -> item.description
            item.descriptionHtml.isNotBlank() -> item.descriptionHtml
            fallbackDesc.isNotBlank() -> fallbackDesc
            else -> item.description
        }
        setDescriptionText(bestDesc)
        renderCredits(item)
        loadEpgIfNeeded(item)
        if (!staticMeta) {
            scheduleLazyItemInfo(item, fallbackDesc, fallbackPoster)
        }
    }

    /** Updates ONLY the release bar & translation without re-decoding poster or resetting scroll position. */
    fun updateReleaseBar(releaseInfo: UiReleaseInfo?) {
        renderReleaseBar(releaseInfo)
        releaseBarTv.visibility = if (releaseInfo == null && releaseBarTv.text.isNotEmpty()) VISIBLE else GONE
        boundItem?.let {
            renderFacts(it, overrideTranslation = releaseInfo?.translation, hideTorrent = releaseInfo != null)
        }
    }

    private fun renderReleaseBar(info: UiReleaseInfo?) {
        releaseBarRow.removeAllViews()
        if (info == null) {
            releaseBarRow.visibility = GONE
            return
        }
        val t = ThemeEngine.tokens
        val chips = mutableListOf<Pair<String, Int>>()
        chips.add(context.getString(R.string.desc_releases_count, info.totalCount) to t.surface2)
        if (info.sourceGroup.isNotEmpty()) chips.add(info.sourceGroup to ThemeEngine.blendAlpha(t.accent, 0.22f))
        if (info.quality.isNotEmpty()) chips.add(info.quality to ThemeEngine.blendAlpha(t.accent, 0.34f))
        val swarm = buildString {
            if (info.size.isNotEmpty()) append(info.size)
            if (info.seeds >= 0) {
                if (isNotEmpty()) append(" · ")
                append("↑${info.seeds}")
            }
            if (info.leeches >= 0) {
                if (isNotEmpty()) append(" ")
                append("↓${info.leeches}")
            }
        }
        if (swarm.isNotEmpty()) chips.add(swarm to ThemeEngine.blendAlpha(t.ok, 0.2f))

        for ((label, bg) in chips) {
            val tv = TextView(context).apply {
                text = label
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * (fontScale / 100f))
                background = ThemeEngine.chipDrawable(context, bg, t.strokeStrong)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            releaseBarRow.addView(tv, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(5)
            })
        }
        releaseBarRow.visibility = if (chips.isEmpty()) GONE else VISIBLE
    }

    private fun renderChips(item: UiMediaItem, hideQuality: Boolean = false) {
        chipsRow.removeAllViews()
        val t = ThemeEngine.tokens
        val chips = mutableListOf<Pair<String, Int>>()
        if (item.rating.isNotEmpty()) chips.add(item.rating to ThemeEngine.blendAlpha(t.warn, 0.25f))
        if (item.ratingImdb.isNotEmpty()) chips.add(item.ratingImdb to ThemeEngine.blendAlpha(t.accent, 0.22f))
        if (!hideQuality && item.quality.isNotEmpty()) chips.add(item.quality to ThemeEngine.blendAlpha(t.accent, 0.30f))
        if (item.year.isNotEmpty()) chips.add(item.year to t.surface2)
        if (item.badge.isNotEmpty()) chips.add(item.badge to ThemeEngine.blendAlpha(t.ok, 0.22f))

        for ((label, bg) in chips) {
            val tv = TextView(context).apply {
                text = label
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * (fontScale / 100f))
                background = ThemeEngine.chipDrawable(context, bg, t.strokeStrong)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            chipsRow.addView(tv, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(5)
            })
        }
        chipsRow.visibility = if (chips.isEmpty()) GONE else VISIBLE
    }

    private fun renderFacts(item: UiMediaItem, overrideTranslation: String? = null, hideTorrent: Boolean = false) {
        factsBox.removeAllViews()
        val t = ThemeEngine.tokens
        fun addFact(label: String, value: String) {
            if (value.isBlank()) return
            val tv = TextView(context).apply {
                text = "$label: $value"
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f * (fontScale / 100f))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(1), 0, dp(2))
            }
            factsBox.addView(tv)
        }
        addFact(context.getString(R.string.desc_country), item.country)
        addFact(context.getString(R.string.desc_genre), item.genres)
        if (item.durationMin in 1..10_000) {
            val h = item.durationMin / 60
            val m = item.durationMin % 60
            val durText = if (h > 0 && m > 0) context.getString(R.string.desc_duration_hm, h, m)
            else context.getString(R.string.desc_duration_min, item.durationMin)
            addFact(context.getString(R.string.desc_duration), durText)
        }
        val trans = overrideTranslation?.takeIf { it.isNotBlank() } ?: item.translation
        addFact(context.getString(R.string.desc_translation), trans)
        if (!hideTorrent) {
            val torParts = mutableListOf<String>()
            if (item.size.isNotEmpty()) torParts.add(item.size)
            if (item.seeds >= 0) torParts.add("↑${item.seeds}")
            if (item.leeches >= 0) torParts.add("↓${item.leeches}")
            if (torParts.isNotEmpty()) addFact(context.getString(R.string.desc_torrent), torParts.joinToString("  "))
        }
    }

    private fun renderCredits(item: UiMediaItem) {
        creditsBox.removeAllViews()
        val t = ThemeEngine.tokens
        if (item.directors.isNotEmpty()) {
            creditsBox.addView(TextView(context).apply {
                text = "${context.getString(R.string.desc_director)}: ${item.directors.joinToString(", ")}"
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * (fontScale / 100f))
                setPadding(0, dp(2), 0, dp(6))
            })
        }
        val profiles: List<UiActorProfile> = if (item.actorProfiles.isNotEmpty()) {
            item.actorProfiles.take(12)
        } else {
            item.actors.take(12).map { UiActorProfile(it, "", "") }
        }
        if (profiles.isNotEmpty()) {
            creditsBox.addView(TextView(context).apply {
                text = context.getString(R.string.desc_actors)
                setTextColor(t.text3)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, 0, 0, dp(5))
            })
            val hScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                clipToPadding = false
            }
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.TOP
                setPadding(dp(1), dp(2), dp(4), dp(4))
            }
            for (actor in profiles) {
                val card = LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = ThemeEngine.cardSelector(context)
                    isFocusable = true
                    isFocusableInTouchMode = false
                    setPadding(dp(5), dp(5), dp(5), dp(6))
                    setOnClickListener {
                        val slug = actor.slug.ifBlank { slugifyPersonName(actor.name) }
                        onActorClick(actor.name, slug)
                    }
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                            scroll.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                            scroll.requestFocus()
                            if (scroll.canScrollVertically(-1)) {
                                scroll.smoothScrollBy(0, -dp(96))
                            }
                            return@setOnKeyListener true
                        }
                        false
                    }
                }
                val photoWrap = FrameLayout(context).apply {
                    background = GradientDrawable().apply {
                        setColor(t.surface2)
                        cornerRadius = dp(6).toFloat()
                    }
                    clipToOutline = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                }
                val initials = actor.name.split(Regex("""\s+"""))
                    .filter { it.isNotEmpty() }
                    .take(2)
                    .joinToString("") { it.take(1).uppercase(Locale.getDefault()) }
                    .ifBlank { "?" }
                photoWrap.addView(TextView(context).apply {
                    text = initials
                    setTextColor(t.text2)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    gravity = Gravity.CENTER
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

                val slug = actor.slug.ifBlank { slugifyPersonName(actor.name) }
                val tkFallback = if (slug.isNotEmpty()) "https://torrentkino.org/images/persons/$slug.webp" else ""
                val photoUrl = actor.photo.ifBlank { tkFallback }
                if (photoUrl.isNotEmpty()) {
                    val iv = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                    }
                    photoWrap.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    PosterLoader.load(iv, photoUrl, 140, 190, showPlaceholder = false) {
                        if (actor.photo.isNotBlank() && tkFallback.isNotEmpty() && photoUrl != tkFallback) {
                            PosterLoader.load(iv, tkFallback, 140, 190, showPlaceholder = false) {
                                iv.visibility = GONE
                            }
                        } else {
                            iv.visibility = GONE
                        }
                    }
                }
                val nameTv = TextView(context).apply {
                    text = actor.name
                    setTextColor(t.text)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f * (fontScale / 100f))
                    gravity = Gravity.CENTER_HORIZONTAL
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                }
                card.addView(photoWrap, LayoutParams(dp(68), dp(92)))
                card.addView(nameTv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                row.addView(card, LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                })
            }
            hScroll.addView(row)
            creditsBox.addView(hScroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun loadEpgIfNeeded(item: UiMediaItem) {
        epgBox.removeAllViews()
        if (item.tvgId.isEmpty() && item.kind != "live") {
            epgBox.visibility = GONE
            return
        }
        val cid = item.tvgId.ifBlank { item.name }
        val key = activeKey
        epgJob = scope.launch {
            val payload = JSONObject().put("channelId", cid).put("channelName", item.name)
            val arr = CoreBridge.optDataArray(CoreBridge.call("epg.nowNext", payload))
            if (activeKey != key || arr.length() == 0) return@launch
            val t = ThemeEngine.tokens
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
                if (timezoneOffsetHours != 0) {
                    val sign = if (timezoneOffsetHours >= 0) "+" else "-"
                    timeZone = TimeZone.getTimeZone("GMT$sign${kotlin.math.abs(timezoneOffsetHours)}")
                }
            }
            epgBox.visibility = VISIBLE
            epgBox.background = ThemeEngine.panelDrawable(context)
            epgBox.setPadding(dp(10), dp(8), dp(10), dp(8))
            for (i in 0 until arr.length().coerceAtMost(4)) {
                val p = arr.optJSONObject(i) ?: continue
                val start = fmt.format(Date(p.optLong("startTs") * 1000L))
                val stop = fmt.format(Date(p.optLong("stopTs") * 1000L))
                val tag = if (i == 0) context.getString(R.string.desc_epg_now) else context.getString(R.string.desc_epg_next)
                epgBox.addView(TextView(context).apply {
                    text = "$tag ($start–$stop): ${p.optString("title")}"
                    setTextColor(if (i == 0) t.accent else t.text2)
                    typeface = ThemeEngine.typeface(bold = i == 0)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * (fontScale / 100f))
                    setPadding(0, dp(2), 0, dp(2))
                })
                if (i == 0) {
                    val eDesc = p.optString("description", "").trim()
                    if (eDesc.isNotEmpty()) {
                        epgBox.addView(TextView(context).apply {
                            text = eDesc
                            setTextColor(t.text3)
                            typeface = ThemeEngine.typeface()
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * (fontScale / 100f))
                            maxLines = 3
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(0, 0, 0, dp(4))
                        })
                    }
                }
            }
        }
    }

    private fun applyItemInfo(item: UiMediaItem, info: JSONObject) {
        val newDescHtml = info.optString("descriptionHtml", "")
        val newDesc = info.optString("description", "")
        val newLogo = info.optString("logo", "").ifBlank { info.optString("poster", "") }
        // AGENTS.md: Humor & TV shows preserve original torrent poster and description
        val hasExistingDesc = item.description.isNotBlank() || item.descriptionHtml.isNotBlank()
        val shortStubDesc = item.description.length < 80 && item.descriptionHtml.isBlank()
        if (!item.keepTorrentMeta || !hasExistingDesc) {
            if ((newDescHtml.isNotBlank() && item.descriptionHtml.isBlank() && item.description.isBlank()) ||
                (newDescHtml.isNotBlank() && shortStubDesc)
            ) {
                setDescriptionText(newDescHtml)
            } else if (newDesc.isNotBlank() && (!hasExistingDesc || shortStubDesc)) {
                setDescriptionText(newDesc)
            }
        }
        if (!item.keepTorrentMeta || item.logo.isBlank()) {
            if (newLogo.isNotBlank() && item.logo.isBlank()) {
                PosterLoader.load(posterIv, newLogo, 260, 390)
            }
        }
        val parsedProfiles = run {
            val arr = info.optJSONArray("actorProfiles")
            if (arr != null) {
                (0 until arr.length()).mapNotNull { idx ->
                    val po = arr.optJSONObject(idx) ?: return@mapNotNull null
                    val nm = po.optString("name", "").trim()
                    if (nm.isEmpty()) null else UiActorProfile(nm, po.optString("photo", "").trim(), po.optString("slug", "").trim())
                }
            } else emptyList()
        }
        val merged = item.copy(
            quality = item.quality.ifBlank { info.optString("quality", "") },
            rating = item.rating.ifBlank { info.optString("rating", "") },
            ratingImdb = item.ratingImdb.ifBlank { info.optString("ratingImdb", "") },
            year = item.year.ifBlank { info.optString("year", "") },
            country = item.country.ifBlank { info.optString("country", "") },
            genres = item.genres.ifBlank { info.optString("genres", "") },
            durationMin = if (item.durationMin in 1..10_000) item.durationMin else info.optInt("durationMin", 0).takeIf { it in 1..10_000 } ?: 0,
            translation = item.translation.ifBlank { info.optString("translation", "") },
            actors = if (item.actors.isNotEmpty()) item.actors else run {
                val arr = info.optJSONArray("actors")
                if (arr != null) (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) } else emptyList()
            },
            actorProfiles = if (item.actorProfiles.isNotEmpty()) item.actorProfiles else parsedProfiles,
            directors = if (item.directors.isNotEmpty()) item.directors else run {
                val arr = info.optJSONArray("directors")
                if (arr != null) (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) } else emptyList()
            },
        )
        renderChips(merged)
        renderFacts(merged)
        if (merged.actors != item.actors || merged.actorProfiles != item.actorProfiles || merged.directors != item.directors) {
            renderCredits(merged)
        }
    }

    private fun scheduleLazyItemInfo(item: UiMediaItem, fallbackDesc: String, @Suppress("UNUSED_PARAMETER") fallbackPoster: String) {
        if (item.kind == "live") return
        val targetUrl = item.detailUrl.ifBlank { item.url }
        if (targetUrl.isEmpty() ||
            (item.detailUrl.isBlank() && (
                targetUrl.startsWith("magnet:", ignoreCase = true) ||
                    targetUrl.contains("TORRSERVE_IP", ignoreCase = true) ||
                    targetUrl.contains("127.0.0.1") ||
                    targetUrl.contains("/stream/")
                ))
        ) return
        val hasDesc = item.description.length >= 80 || item.descriptionHtml.isNotBlank() || fallbackDesc.length >= 40
        val needsInfo = item.logo.isBlank() || !hasDesc
        if (!needsInfo) return

        val cacheKey = "${item.parserId}:$targetUrl"
        itemInfoCache.get(cacheKey)?.let { cached ->
            applyItemInfo(item, cached)
            return
        }
        if (itemInfoFailed.contains(cacheKey)) return

        val key = activeKey
        infoJob = scope.launch {
            delay(250L)
            val payload = JSONObject().put("url", targetUrl)
            if (item.parserId.isNotEmpty()) payload.put("parserId", item.parserId)
            if (item.detailUrl.isNotEmpty()) payload.put("detailUrl", item.detailUrl)
            val resp = CoreBridge.call("catalog.itemInfo", payload)
            if (!resp.optBoolean("ok")) {
                itemInfoFailed.add(cacheKey)
                return@launch
            }
            val info = CoreBridge.optDataObject(resp)
            if (info.length() == 0) {
                itemInfoFailed.add(cacheKey)
                return@launch
            }
            itemInfoCache.put(cacheKey, info)
            if (activeKey != key) return@launch
            applyItemInfo(item, info)
        }
    }

    private fun setDescriptionText(raw: String) {
        val clean = raw.trim()
        if (clean.isEmpty()) {
            descTv.text = context.getString(R.string.portal_no_description)
            return
        }
        val spanned: CharSequence = if (clean.contains('<') && clean.contains('>')) {
            try {
                // Strip heavy/unsafe tags (scripts, styles, remote images, iframes) and cap length before Html.fromHtml
                val safeHtml = clean
                    .replace(Regex("""(?is)<(script|style|iframe|object|embed)[^>]*>.*?</\1>"""), "")
                    .replace(Regex("""(?is)<img\b[^>]*>"""), "")
                    .take(12_000)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    Html.fromHtml(safeHtml, Html.FROM_HTML_MODE_COMPACT)
                } else {
                    @Suppress("DEPRECATION")
                    Html.fromHtml(safeHtml)
                }
            } catch (_: Throwable) {
                clean.replace(Regex("""<[^>]+>"""), " ").replace(Regex("""\s+"""), " ").trim().take(6_000)
            }
        } else {
            clean.take(8_000)
        }
        descTv.text = spanned
    }

    private fun dp(v: Int): Int = FocusTrapDialog.dp(context, v)
}
