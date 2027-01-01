package com.sergplayer.lite.player

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.PosterLoader
import com.sergplayer.lite.R
import com.sergplayer.lite.SeedpipeService
import com.sergplayer.lite.SergApp
import com.sergplayer.lite.ui.FocusTrapDialog
import com.sergplayer.lite.ui.ThemeEngine
import com.sergplayer.lite.ui.UiIcons
import com.sergplayer.lite.ui.cleanReleaseTitle
import com.sergplayer.lite.ui.extractEpisodeTag
import com.sergplayer.lite.ui.favoriteNameKey
import com.sergplayer.lite.ui.normalizeSeriesKey
import com.sergplayer.lite.ui.stripEpisodeSuffix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Full WebOS-ported PlayerActivity (`aSergPlayer4/app/src/ui/components/PlayerLayer.tsx`):
 *  - Top overlay (`player-top`): brand/poster logo, title, dynamic chips (LIVE, source, Media3, WxH, codec, HW/FFmpeg), EPG now/next, ★ Fav, ✕ Close
 *  - Bottom overlay (`player-bottom`): TWO-MODE D-pad:
 *      • Seek Mode (default): skin-colored progress bar + knob + live time + seek hint
 *      • Buttons Mode (DPAD_DOWN): all 12 WebOS player buttons:
 *        Prev, Play/Pause, Next, Channel/Episode Drawer, Info Panel, Audio, Subtitles, Quality, Speed, Aspect, Favorite, External Player
 *  - Center action pulse HUD (700ms)
 *  - Live Seedpipe `stream-stat` torrent buffering card
 *  - Focus-trapped error card (Retry / External / Close)
 *  - Right-side Channel/Episode Drawer + Info Panel (with live PSS/JVM RAM & Seedpipe stats)
 *  - Inline WebOS Subtitle Settings Panel with live preview
 *  - Focus-trapped Resume modal
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.sergplayer.lite.ui.UiScaleHelper.wrapContext(newBase))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var root: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var customSubtitleView: SubtitleView
    private lateinit var topOverlay: LinearLayout
    private lateinit var bottomOverlay: LinearLayout
    private lateinit var titleTv: TextView
    private lateinit var chipsRow: LinearLayout
    private lateinit var epgBannerTv: TextView
    private lateinit var closeTopBtn: FrameLayout

    private lateinit var seekWrap: FrameLayout
    private lateinit var seekTrack: View
    private lateinit var seekFill: View
    private lateinit var chapterTicksContainer: FrameLayout
    private lateinit var seekKnob: View
    private lateinit var chapterPillTv: TextView
    private lateinit var timeCurTv: TextView
    private lateinit var timeDurTv: TextView
    private lateinit var seekHintTv: TextView
    private lateinit var btnScroll: android.widget.HorizontalScrollView
    private lateinit var buttonsRow: LinearLayout
    private lateinit var btnPrev: FrameLayout
    private lateinit var btnPlayPause: FrameLayout
    private lateinit var btnNext: FrameLayout
    private lateinit var btnList: FrameLayout
    private lateinit var btnChapters: FrameLayout
    private lateinit var btnIntroSkip: FrameLayout
    private lateinit var btnInfo: FrameLayout
    private lateinit var btnAudio: FrameLayout
    private lateinit var btnSubs: FrameLayout
    private lateinit var btnQuality: FrameLayout
    private lateinit var speedPill: LinearLayout
    private lateinit var btnFavBottom: FrameLayout
    private lateinit var bSpeedDown: FrameLayout
    private lateinit var bSpeedUp: FrameLayout
    private lateinit var speedValueTv: TextView
    private lateinit var btnAspect: FrameLayout
    private lateinit var btnExt: FrameLayout
    private var playerButtons: List<View> = emptyList()

    // Chapters drawer & Smart Skip / Next Episode overlay
    private lateinit var chaptersDrawerOverlay: LinearLayout
    private lateinit var chaptersDrawerTitleTv: TextView
    private lateinit var chaptersDrawerScroll: ScrollView
    private lateinit var chaptersDrawerList: LinearLayout
    private lateinit var skipOverlayCard: LinearLayout
    private lateinit var skipTitleTv: TextView
    private lateinit var skipTimerTv: TextView
    private lateinit var skipSubtitleTv: TextView
    private lateinit var skipCancelBtn: FrameLayout
    private lateinit var skipCancelFill: View

    private lateinit var pulseTv: TextView
    private lateinit var streamStatCard: LinearLayout
    private lateinit var streamStatTitleTv: TextView
    private lateinit var streamStatNameTv: TextView
    private lateinit var streamStatBarTrack: FrameLayout
    private lateinit var streamStatBarFill: View
    private lateinit var streamStatDetailTv: TextView
    private lateinit var streamStatPeersTv: TextView
    private lateinit var subPreviewTv: TextView
    private lateinit var subSettingsOverlay: FrameLayout
    private lateinit var subSettingsPanel: LinearLayout
    private val subSettingsRows = mutableListOf<List<View>>()
    private lateinit var subFontValTv: TextView
    private lateinit var subLineHeightValTv: TextView
    private lateinit var subBottomValTv: TextView
    private lateinit var subDelayValTv: TextView
    private lateinit var subBgValTv: TextView
    private val subColorButtons = mutableMapOf<String, View>()

    // Translucent Series Intro/Preview Editor Overlay (tab switcher, start/end capture, ±1s hold-repeat, live nav & test)
    private lateinit var introEditorOverlay: FrameLayout
    private lateinit var introEditorPanel: LinearLayout
    private lateinit var introEditorTabIntroBtn: TextView
    private lateinit var introEditorTabPreviewBtn: TextView
    private lateinit var introEditorExplainTv: TextView
    private lateinit var introStartHeaderTv: TextView
    private lateinit var introEndHeaderTv: TextView
    private lateinit var introEditorPosTv: TextView
    private lateinit var introEditorSummaryTv: TextView
    private lateinit var introStartValTv: TextView
    private lateinit var introEndValTv: TextView
    private lateinit var introNavPlayPauseBtn: TextView
    private val introEditorRows = mutableListOf<List<View>>()
    private val introHoldStepHandlers = mutableMapOf<View, (Int) -> Unit>()
    private val introNavSeekButtons = mutableSetOf<View>()
    private var introEditorIsPreviewTab: Boolean = false
    private var introDraftIntroStartSec: Int = 0
    private var introDraftIntroEndSec: Int = 0
    private var introDraftPreviewStartSec: Int = 0
    private var introDraftPreviewEndSec: Int = 0
    private var introHoldRunnable: Runnable? = null
    private var introHoldStartRealMs: Long = 0L
    private var introHoldActiveView: View? = null
    private var tracksRestoredForEpisode: Boolean = false
    private var lastSavedAudioPref: JSONObject? = null
    private var lastSavedSubPref: JSONObject? = null
    private var preloadedTrackPrefKey: String = ""
    private var preloadedTrackPref: JSONObject? = null

    private lateinit var drawerOverlay: LinearLayout
    private lateinit var drawerList: LinearLayout
    private lateinit var infoPanel: LinearLayout
    private lateinit var infoScroll: ScrollView
    private lateinit var infoRowsBox: LinearLayout
    private lateinit var errorCard: LinearLayout
    private lateinit var errorMsgTv: TextView

    private var player: ExoPlayer? = null
    private var itemJson: String = "{}"
    private var streamUrl: String = ""
    private var title: String = ""
    private var sourceName: String = ""
    private var headersJson: String = "{}"
    private var subtitlesJson: String = "[]"
    private var torrentHash: String = ""
    private var keepTorrentAlive: Boolean = false
    private var isTorrent: Boolean = false
    private var isLive: Boolean = false
    private var noHistory: Boolean = false
    private var isFavorite: Boolean = false
    private var startPosMs: Long = 0L
    private var resumePrompted = false

    // Chapters + Smart Skip / Next Episode state
    private data class ActiveSkipOffer(
        val key: String,
        val title: String,
        val subtitle: String,
        val isNextEpisode: Boolean,
        val windowStartSec: Double,
        val windowEndSec: Double,
        val targetNextIdx: Int = -1,
    )

    private var segmentsLoadJob: Job? = null
    private var loadedMetaUrl: String = ""
    private var mkvProbeFinishedEmpty: Boolean = false
    private var mkvRetryAfterReadyDone: Boolean = false
    private var mkvChapters: List<MkvChapterInfo> = emptyList()
    private var mkvSkipSegments: List<SkipSegment> = emptyList()
    private var remoteSkipSegments: List<SkipSegment> = emptyList()
    private var mergedSkipSegments: List<SkipSegment> = emptyList()
    private var lastChapterTicksTrackW: Int = -1
    private var lastChapterTicksDurMs: Long = -1L
    private var lastChapterTicksCount: Int = -1
    private var activeSkipOffer: ActiveSkipOffer? = null
    private var skipElapsedMs: Long = 0L
    private var skipTotalMs: Long = 6000L
    private var skipLastTickRealMs: Long = 0L
    private val handledOrDismissedSkipKeys = mutableMapOf<String, Double>()
    private var nextEpisodeDismissed: Boolean = false
    private var openingAutoSkipExecutedInEpisode: Boolean = false
    private var openingAutoSkipSuppressedByRewind: Boolean = false
    private var currentSeriesSkipKey: String = ""
    private var currentSeasonNum: Int = 0
    private var currentEpisodeNum: Int = 0
    private var previewTestOverride: Boolean = false
    private var manualSeriesSkipRanges: ManualSeriesSkipRanges = ManualSeriesSkipRanges()
    private var seekTouchStartPosMs: Long = -1L
    private var activeDialogCount: Int = 0

    private var queueItems: List<JSONObject> = emptyList()
    private var queueIndex: Int = 0
    @Volatile
    private var cachedSmartNextIdx: Int? = null
    @Volatile
    private var smartNextLoadedForIdx: Int = -1
    private var fallbackRetryCount: Int = 0

    // Two-mode OSD state
    private var osdVisible = false
    private var osdButtonsMode = false
    private var lastSavedAtMs = 0L
    private var currentVideoSize = ""
    private var currentVideoCodec = ""
    private var currentAudioCodec = ""
    private var currentVideoDecoderName = ""
    private var currentAudioDecoderName = ""
    private var currentVideoFps = 0f
    private var currentVideoBitrateKbps = 0
    private var currentVideoHdr = ""
    private var currentAudioChannels = 0
    private var currentAudioSampleRateKhz = 0
    private var currentAudioBitrateKbps = 0
    private var currentDecoderMode = "unknown" // "hw" | "sw_ffmpeg" | "sw_mc" | "unknown"
    private var droppedFrames = 0
    private var totalRenderedFrames = 0
    private var preferSoftwareDecoder = false
    private var swFallbackTried = false
    private var ffmpegAudioRetryTried = false
    private var disableFfmpegAudio = false
    private var audioTrackFallbackTried = false
    private var muteAudioFallbackTried = false
    private var lastTorrentStat: JSONObject? = null

    // Settings
    private var playbackRate = 1.0f
    private var aspectMode = "fit"
    private var subFontScale = 100
    private var subLineHeight = 130
    private var subBottomPct = 4
    private var subDelaySec = 0f
    private var subBgOpacity = 60
    private var subColor = "white"

    private val okHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectionPool(ConnectionPool(2, 10, TimeUnit.SECONDS))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val hideOsdRunnable = Runnable { setOsdVisible(false) }
    private val hidePulseRunnable = Runnable { pulseTv.visibility = View.GONE }
    private val skipTickRunnable = object : Runnable {
        override fun run() {
            tickSkipOffer()
        }
    }
    private val tickerRunnable = object : Runnable {
        override fun run() {
            updateProgressAndStats()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        PosterLoader.evictAll()
        CoreBridge.trimMemory(SergApp.TRIM_PLAYBACK)

        val launchId = intent.getIntExtra(EXTRA_LAUNCH_ID, -1)
        val pending = takePendingLaunch(launchId)
        streamUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
        itemJson = (pending?.itemJson ?: intent.getStringExtra(EXTRA_ITEM_JSON)).orEmpty().ifBlank { "{}" }
        headersJson = (pending?.headersJson ?: intent.getStringExtra(EXTRA_HEADERS_JSON)).orEmpty().ifBlank { "{}" }
        subtitlesJson = (pending?.subsJson ?: intent.getStringExtra(EXTRA_SUBS_JSON)).orEmpty().ifBlank { "[]" }
        torrentHash = intent.getStringExtra(EXTRA_TORRENT_HASH).orEmpty()
        keepTorrentAlive = intent.getBooleanExtra(EXTRA_KEEP_TORRENT, false)
        isTorrent = torrentHash.isNotEmpty() || (streamUrl.contains("127.0.0.1") && streamUrl.contains("/stream/"))
        startPosMs = intent.getLongExtra(EXTRA_START_POS_MS, 0L)
        queueIndex = intent.getIntExtra(EXTRA_QUEUE_INDEX, 0)
        queueItems = parseQueue(pending?.queueJson ?: intent.getStringExtra(EXTRA_QUEUE_JSON))

        val itemObj = try { JSONObject(itemJson) } catch (_: Throwable) { JSONObject() }
        noHistory = intent.getBooleanExtra(EXTRA_NO_HISTORY, false) || itemObj.optBoolean("noHistory", false)
        val itemKind = itemObj.optString("kind")
        isLive = !noHistory && (itemKind == "live" || (streamUrl.contains(".m3u8") && itemKind.isBlank()))
        isFavorite = itemObj.optBoolean("isFavorite", false)

        if (isTorrent) SeedpipeService.start(this)

        buildUi()
        loadSettingsAndStart()
    }

    private fun parseQueue(raw: String?): List<JSONObject> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun buildUi() {
        val t = ThemeEngine.tokens
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        playerView = PlayerView(this).apply {
            useController = false
            isFocusable = false
            isClickable = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            setShutterBackgroundColor(Color.BLACK)
            subtitleView?.visibility = View.GONE
            setOnClickListener {
                if (errorCard.visibility == View.VISIBLE || drawerOverlay.visibility == View.VISIBLE || chaptersDrawerOverlay.visibility == View.VISIBLE || subSettingsOverlay.visibility == View.VISIBLE) return@setOnClickListener
                if (osdVisible) setOsdVisible(false) else showOsd(buttonsMode = true)
            }
        }
        root.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Dedicated SubtitleView fed with normalized cues (strips Subrip/WebVTT default 0.92f / -1 line offset)
        // so real subtitles sit pixel-aligned with "Subtitle preview" (`subPreviewTv`).
        customSubtitleView = SubtitleView(this).apply {
            isFocusable = false
            isClickable = false
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setBottomPaddingFraction(0f)
        }
        root.addView(customSubtitleView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ── Subtitle live preview (bottom edge matches SubtitleView 1:1) ──
        subPreviewTv = TextView(this).apply {
            text = getString(R.string.sub_preview)
            gravity = Gravity.CENTER
            visibility = View.GONE
            includeFontPadding = false
            setPadding(dp(12), dp(3), dp(12), dp(3))
        }
        root.addView(subPreviewTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(24)
        })

        // ── Center Action Pulse HUD (700ms) ──
        pulseTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC0B111C"))
                setStroke(dp(1).coerceAtLeast(1), t.accent)
                cornerRadius = dp(24).toFloat()
            }
            setPadding(dp(24), dp(12), dp(24), dp(12))
            visibility = View.GONE
        }
        root.addView(pulseTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // ── Seedpipe / Buffering stream-stat card (exact webOS .stream-stat) ──
        streamStatCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F00C121D"))
                setStroke(dp(1).coerceAtLeast(1), ThemeEngine.blendAlpha(t.accent, 0.45f))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(24), dp(20), dp(24), dp(20))
            visibility = View.GONE
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                indeterminateTintList = ColorStateList.valueOf(t.accent)
            }
        }
        streamStatTitleTv = TextView(this).apply {
            text = getString(if (isTorrent) R.string.player_torrent_buffering else R.string.player_loading)
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        streamStatNameTv = TextView(this).apply {
            text = title
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        streamStatBarTrack = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#24FFFFFF"))
                cornerRadius = dp(4).toFloat()
            }
            visibility = if (isTorrent) View.VISIBLE else View.GONE
        }
        streamStatBarFill = View(this).apply {
            background = GradientDrawable().apply {
                setColor(t.accent)
                cornerRadius = dp(4).toFloat()
            }
        }
        streamStatBarTrack.addView(streamStatBarFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))

        streamStatDetailTv = TextView(this).apply {
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        streamStatPeersTv = TextView(this).apply {
            text = if (isTorrent) getString(R.string.player_torrent_connecting) else ""
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
            visibility = if (isTorrent) View.VISIBLE else View.GONE
        }
        streamStatCard.addView(spinner, LinearLayout.LayoutParams(dp(36), dp(36)))
        streamStatCard.addView(streamStatTitleTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        streamStatCard.addView(streamStatNameTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        streamStatCard.addView(streamStatBarTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)).apply {
            topMargin = dp(12)
            bottomMargin = dp(6)
        })
        streamStatCard.addView(streamStatDetailTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        streamStatCard.addView(streamStatPeersTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(streamStatCard, FrameLayout.LayoutParams(dp(380), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // ── Top Overlay (`player-top`) ──
        topOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#E6000000"), Color.TRANSPARENT),
            )
            setPadding(dp(24), dp(18), dp(24), dp(24))
            visibility = View.GONE
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logoIv = ImageView(this).apply {
            setImageResource(R.drawable.ic_brand_mark)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
        }
        titleTv = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        epgBannerTv = TextView(this).apply {
            setTextColor(t.accent)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
            visibility = View.GONE
        }
        titleCol.addView(titleTv)
        titleCol.addView(chipsRow)
        titleCol.addView(epgBannerTv)

        closeTopBtn = UiIcons.makeIconOnlyButton(
            this,
            iconRes = R.drawable.ic_ui_close,
            widthDp = 42,
            heightDp = 42,
            iconSizeDp = 20,
            contentDesc = getString(R.string.common_close),
            iconTintOverride = Color.WHITE,
        ).apply {
            setOnClickListener { saveProgress(); finish() }
        }
        topRow.addView(logoIv, LinearLayout.LayoutParams(dp(30), dp(30)))
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(closeTopBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        topOverlay.addView(topRow)
        root.addView(topOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // ── Bottom Two-Mode Overlay (`player-bottom`) ──
        bottomOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.parseColor("#F0000000"), Color.parseColor("#B0000000"), Color.TRANSPARENT),
            )
            setPadding(dp(24), dp(22), dp(24), dp(18))
            visibility = View.GONE
        }

        // Timeline row: current time | expandable seek bar | duration (matching webOS PlayerLayer.tsx)
        val (trackCol, fillCol) = ThemeEngine.progressColors()
        timeCurTv = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, 0, dp(12), 0)
        }
        timeDurTv = TextView(this).apply {
            text = if (isLive) getString(R.string.player_live) else "00:00"
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(dp(12), 0, 0, 0)
        }
        seekWrap = FrameLayout(this).apply {
            setPadding(dp(4), dp(10), dp(4), dp(10))
            isClickable = true
            setOnTouchListener { _, ev ->
                val exo = player ?: return@setOnTouchListener false
                val dur = exo.duration.coerceAtLeast(0L)
                val tw = seekTrack.width
                if (dur <= 0L || tw <= 0 || isLive) return@setOnTouchListener false
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_MOVE,
                    android.view.MotionEvent.ACTION_UP -> {
                        val prevPos = exo.currentPosition.coerceAtLeast(0L)
                        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                            seekTouchStartPosMs = prevPos
                        }
                        val ratio = ((ev.x - seekTrack.left) / tw.toFloat()).coerceIn(0f, 1f)
                        val target = (ratio * dur).toLong()
                        val refPos = if (seekTouchStartPosMs >= 0L) seekTouchStartPosMs else prevPos
                        onUserSeek(refPos, target)
                        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) {
                            seekTouchStartPosMs = -1L
                        }
                        exo.seekTo(target)
                        updateChapterUi(target, dur)
                        updateProgressAndStats()
                        handler.removeCallbacks(hideOsdRunnable)
                        if (exo.playWhenReady) handler.postDelayed(hideOsdRunnable, 6500L)
                        true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        seekTouchStartPosMs = -1L
                        false
                    }
                    else -> false
                }
            }
        }
        seekTrack = View(this).apply {
            background = GradientDrawable().apply { setColor(trackCol); cornerRadius = dp(4).toFloat() }
        }
        seekFill = View(this).apply {
            background = GradientDrawable().apply { setColor(fillCol); cornerRadius = dp(4).toFloat() }
        }
        chapterTicksContainer = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        seekKnob = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(2), fillCol)
            }
        }
        seekWrap.addView(seekTrack, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6), Gravity.CENTER_VERTICAL))
        seekWrap.addView(seekFill, FrameLayout.LayoutParams(0, dp(6), Gravity.CENTER_VERTICAL))
        seekWrap.addView(chapterTicksContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8), Gravity.CENTER_VERTICAL))
        seekWrap.addView(seekKnob, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER_VERTICAL))

        chapterPillTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#BA0B111C"))
                setStroke(dp(1).coerceAtLeast(1), t.strokeStrong)
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(11), dp(4), dp(11), dp(4))
            visibility = View.GONE
        }

        val timelineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(2))
        }
        timelineRow.addView(timeCurTv)
        timelineRow.addView(seekWrap, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timelineRow.addView(timeDurTv)

        seekHintTv = TextView(this).apply {
            text = getString(R.string.player_seek_hint)
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.END
            setPadding(0, 0, 0, dp(8))
        }

        // Player navigation bar with compact condensed labels below icons (ReshalaTV style) + < 1.0 > speed control
        buttonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val condensedTypeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
        btnPrev = makePlayerIconBtn(R.drawable.ic_player_prev, getString(R.string.player_btn_prev)) { switchQueue(-1) }
        btnPlayPause = makePlayerIconBtn(
            R.drawable.ic_player_pause,
            getString(R.string.player_btn_pause),
            widthDp = 54,
            iconSizeDp = 20,
            primary = false,
        ) { togglePause(); showOsd(buttonsMode = true) }
        btnNext = makePlayerIconBtn(R.drawable.ic_player_next, getString(R.string.player_btn_next)) { switchQueue(1) }
        btnList = makePlayerIconBtn(R.drawable.ic_player_channels, getString(R.string.player_btn_channels)) { openChannelDrawer() }
        btnChapters = makePlayerIconBtn(R.drawable.ic_player_chapters, getString(R.string.player_btn_chapters)) { openChaptersDrawer() }.apply {
            visibility = View.GONE
        }
        btnIntroSkip = makePlayerIconBtn(R.drawable.ic_player_skip_intro, getString(R.string.player_btn_intro), widthDp = 56) { openManualIntroDialog() }.apply {
            visibility = if (isLive || noHistory) View.GONE else View.VISIBLE
        }
        btnInfo = makePlayerIconBtn(R.drawable.ic_player_info, getString(R.string.player_btn_info)) { toggleInfoPanel() }
        btnAudio = makePlayerIconBtn(R.drawable.ic_player_audio, getString(R.string.player_btn_audio)) { showTrackPicker(C.TRACK_TYPE_AUDIO) }
        btnSubs = makePlayerIconBtn(R.drawable.ic_player_subs, getString(R.string.player_btn_subs)) { openSubtitlesDialog() }
        btnQuality = makePlayerIconBtn(R.drawable.ic_player_quality, getString(R.string.player_btn_quality)) { showQualityPicker() }

        speedPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#660F172A"))
                setStroke(dp(1).coerceAtLeast(1), t.strokeStrong)
                cornerRadius = dp(10).toFloat()
            }
        }
        bSpeedDown = makePlayerIconBtn(
            R.drawable.ic_ui_chevron_left,
            getString(R.string.player_btn_speed),
            widthDp = 32,
            heightDp = 52,
            iconSizeDp = 16,
            showLabel = false,
        ) { stepSpeed(-1) }
        val speedCenterCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(2), dp(2), dp(2), dp(2))
            isFocusable = false
        }
        speedValueTv = TextView(this).apply {
            text = formatSpeed(playbackRate)
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            minimumWidth = dp(40)
            isFocusable = false
        }
        val speedCaptionTv = TextView(this).apply {
            text = getString(R.string.player_btn_speed)
            setTextColor(Color.parseColor("#CCFFFFFF"))
            typeface = condensedTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            letterSpacing = -0.02f
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            isFocusable = false
            setPadding(0, dp(2), 0, 0)
        }
        speedCenterCol.addView(speedValueTv)
        speedCenterCol.addView(speedCaptionTv)
        bSpeedUp = makePlayerIconBtn(
            R.drawable.ic_ui_chevron_right,
            getString(R.string.player_btn_speed),
            widthDp = 32,
            heightDp = 52,
            iconSizeDp = 16,
            showLabel = false,
        ) { stepSpeed(1) }
        speedPill.addView(bSpeedDown, LinearLayout.LayoutParams(dp(32), dp(52)))
        speedPill.addView(speedCenterCol, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)))
        speedPill.addView(bSpeedUp, LinearLayout.LayoutParams(dp(32), dp(52)))

        btnAspect = makePlayerIconBtn(R.drawable.ic_player_aspect, getString(R.string.player_btn_aspect)) { cycleAspect() }
        btnFavBottom = makePlayerIconBtn(
            if (isFavorite) R.drawable.ic_ui_star_filled else R.drawable.ic_ui_star,
            getString(R.string.player_btn_fav),
            iconTintOverride = if (isFavorite) Color.parseColor("#FFFFD166") else null,
        ) { toggleFavorite() }
        btnExt = makePlayerIconBtn(R.drawable.ic_player_external, getString(R.string.player_btn_external)) { launchExternalSystemChooser() }

        playerButtons = listOf(btnPrev, btnPlayPause, btnNext, btnList, btnChapters, btnIntroSkip, btnInfo, btnAudio, btnSubs, btnQuality, bSpeedDown, bSpeedUp, btnAspect, btnFavBottom, btnExt)
        val rowItems: List<Pair<View, Int>> = listOf(
            btnPrev to 54,
            btnPlayPause to 54,
            btnNext to 54,
            btnList to 54,
            btnChapters to 54,
            btnIntroSkip to 56,
            btnInfo to 54,
            btnAudio to 54,
            btnSubs to 54,
            btnQuality to 58,
            speedPill to ViewGroup.LayoutParams.WRAP_CONTENT,
            btnAspect to 56,
            btnFavBottom to 54,
            btnExt to 58,
        )
        for ((v, wDp) in rowItems) {
            val wPx = if (wDp == ViewGroup.LayoutParams.WRAP_CONTENT) ViewGroup.LayoutParams.WRAP_CONTENT else dp(wDp)
            buttonsRow.addView(v, LinearLayout.LayoutParams(wPx, dp(52)).apply {
                marginEnd = dp(5)
            })
        }
        updatePlayerButtonsVisibility(null)
        btnScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(buttonsRow)
        }

        bottomOverlay.addView(chapterPillTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        bottomOverlay.addView(timelineRow)
        bottomOverlay.addView(seekHintTv)
        bottomOverlay.addView(btnScroll)
        root.addView(bottomOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // ── Right Info Panel (full-content adaptive height up to 94% screen + D-pad scroll fallback) ──
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val infoMaxH = (screenH - dp(24)).coerceAtLeast(dp(220))
        val infoWidthPx = dp(430).coerceAtMost((screenW * 0.48f).toInt().coerceAtLeast(dp(300)))
        infoPanel = object : LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedHeightSpec = MeasureSpec.makeMeasureSpec(infoMaxH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedHeightSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeEngine.dialogBgDrawable(this@PlayerActivity)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
        }
        infoPanel.addView(TextView(this).apply {
            text = getString(R.string.player_info_title).uppercase(Locale.getDefault())
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.08f
            setPadding(0, 0, 0, dp(6))
        })
        infoRowsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        infoScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isFocusable = false
            addView(infoRowsBox)
        }
        infoPanel.addView(infoScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        infoPanel.addView(TextView(this).apply {
            text = getString(R.string.player_info_hints)
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(0, dp(6), 0, 0)
        })
        val infoLp = FrameLayout.LayoutParams(infoWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END).apply {
            topMargin = dp(12); bottomMargin = dp(12); marginEnd = dp(18)
        }
        root.addView(infoPanel, infoLp)

        // ── Inline WebOS Subtitle Settings Panel (.sub-settings-panel) ──
        buildSubSettingsOverlay()

        // ── Translucent Series Intro Editor Panel ──
        buildIntroEditorOverlay()

        // ── Right Channel/Episode Drawer ──
        drawerOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeEngine.dialogBgDrawable(this@PlayerActivity)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
        }
        drawerOverlay.addView(TextView(this).apply {
            text = getString(R.string.player_drawer_title)
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, 0, 0, dp(10))
        })
        drawerList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val drawerScroll = ScrollView(this).apply { addView(drawerList) }
        drawerOverlay.addView(drawerScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(drawerOverlay, FrameLayout.LayoutParams(dp(370), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))

        // ── Right MKV Chapters Drawer ──
        chaptersDrawerOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeEngine.dialogBgDrawable(this@PlayerActivity)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
            isClickable = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        chaptersDrawerTitleTv = TextView(this).apply {
            text = getString(R.string.player_btn_chapters)
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, 0, 0, dp(10))
        }
        chaptersDrawerOverlay.addView(chaptersDrawerTitleTv)
        chaptersDrawerList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chaptersDrawerScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isFocusable = false
            addView(chaptersDrawerList)
        }
        chaptersDrawerOverlay.addView(chaptersDrawerScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(chaptersDrawerOverlay, FrameLayout.LayoutParams(dp(370), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))

        // ── Unified Smart Skip / Next Episode Countdown Overlay (bottom-right) ──
        skipOverlayCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB0B111C"))
                setStroke(dp(1).coerceAtLeast(1), t.strokeStrong)
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(16), dp(13), dp(16), dp(13))
            visibility = View.GONE
            isClickable = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val skipHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        skipTitleTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        skipTimerTv = TextView(this).apply {
            setTextColor(t.accent)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(dp(10), 0, 0, 0)
        }
        skipHeaderRow.addView(skipTitleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        skipHeaderRow.addView(skipTimerTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        skipSubtitleTv = TextView(this).apply {
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
            visibility = View.GONE
        }
        skipCancelBtn = FrameLayout(this).apply {
            isFocusable = true
            isClickable = true
            background = ThemeEngine.buttonSelector(this@PlayerActivity, primary = false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                clipToOutline = true
            }
            setOnClickListener { cancelActiveSkipOffer() }
        }
        skipCancelFill = View(this).apply {
            background = GradientDrawable().apply {
                setColor(ThemeEngine.blendAlpha(t.accent, 0.55f))
                cornerRadius = dp(9).toFloat()
            }
            isClickable = false
            isFocusable = false
        }
        val skipCancelLbl = TextView(this).apply {
            text = getString(R.string.common_cancel)
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            isClickable = false
            isFocusable = false
        }
        skipCancelBtn.addView(skipCancelFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START))
        skipCancelBtn.addView(skipCancelLbl, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        skipOverlayCard.addView(skipHeaderRow)
        skipOverlayCard.addView(skipSubtitleTv)
        skipOverlayCard.addView(skipCancelBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
            topMargin = dp(10)
        })
        root.addView(
            skipOverlayCard,
            FrameLayout.LayoutParams(dp(300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(24)
                bottomMargin = dp(28)
            },
        )

        // ── Focus-Trapped Error Card ──
        errorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeEngine.dialogBgDrawable(this@PlayerActivity)
            setPadding(dp(24), dp(20), dp(24), dp(20))
            visibility = View.GONE
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        errorCard.addView(TextView(this).apply {
            text = getString(R.string.player_error_title)
            setTextColor(t.danger)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(0, 0, 0, dp(8))
        })
        errorMsgTv = TextView(this).apply {
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(14))
        }
        val errRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val retryBtn = FocusTrapDialog.makeButton(this, getString(R.string.player_error_retry), primary = true).apply {
            setOnClickListener { errorCard.visibility = View.GONE; startExoPlayer(player?.currentPosition ?: startPosMs) }
        }
        val errExtBtn = FocusTrapDialog.makeButton(this, getString(R.string.player_error_external)).apply {
            setOnClickListener { launchExternalSystemChooser() }
        }
        val errCloseBtn = FocusTrapDialog.makeButton(this, getString(R.string.common_close)).apply {
            setOnClickListener { finish() }
        }
        errRow.addView(retryBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        errRow.addView(errExtBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        errRow.addView(errCloseBtn)
        errorCard.addView(errorMsgTv)
        errorCard.addView(errRow)
        root.addView(errorCard, FrameLayout.LayoutParams(dp(500), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        refreshTopChips()
        setContentView(root)
        root.post { applySubtitleStyle() }
    }

    private fun makePlayerIconBtn(
        iconRes: Int,
        contentDesc: String,
        widthDp: Int = 54,
        heightDp: Int = 52,
        iconSizeDp: Int = 20,
        primary: Boolean = false,
        iconTintOverride: Int? = null,
        showLabel: Boolean = true,
        onClick: () -> Unit,
    ): FrameLayout {
        val w = dp(widthDp)
        val h = dp(heightDp)
        val iconPx = dp(iconSizeDp)
        val iconFg = iconTintOverride ?: ThemeEngine.focusedTextColor(false, false)
        val labelDefaultColor = Color.parseColor("#CCFFFFFF")
        val condensedTypeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)

        return FrameLayout(this).apply {
            background = ThemeEngine.buttonSelector(this@PlayerActivity, primary = primary)
            isFocusable = true
            isFocusableInTouchMode = false
            minimumWidth = w
            minimumHeight = h
            if (contentDesc.isNotEmpty()) contentDescription = contentDesc
            layoutParams = LinearLayout.LayoutParams(w, h)

            val inner = LinearLayout(this@PlayerActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(3), dp(3), dp(3), dp(3))
                isClickable = false
                isFocusable = false
            }
            val iv = UiIcons.makeIconView(this@PlayerActivity, iconRes, iconSizeDp, iconFg).apply {
                tag = UiIcons.ICON_TAG
            }
            inner.addView(iv, LinearLayout.LayoutParams(iconPx, iconPx))

            if (showLabel && contentDesc.isNotEmpty()) {
                val lbl = TextView(this@PlayerActivity).apply {
                    tag = UiIcons.LABEL_TAG
                    text = contentDesc
                    setTextColor(labelDefaultColor)
                    typeface = condensedTypeface
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    letterSpacing = -0.02f
                    includeFontPadding = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    isClickable = false
                    isFocusable = false
                }
                inner.addView(
                    lbl,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(2)
                    },
                )
            }
            addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

            setOnFocusChangeListener { v, hasFocus ->
                val iconCol = if (iconTintOverride != null && !hasFocus) iconTintOverride
                else ThemeEngine.focusedTextColor(hasFocus, v.isSelected)
                UiIcons.tintIcon(v.findViewWithTag(UiIcons.ICON_TAG), iconCol)
                val lblCol = if (hasFocus) ThemeEngine.focusedTextColor(true, v.isSelected) else labelDefaultColor
                v.findViewWithTag<TextView>(UiIcons.LABEL_TAG)?.setTextColor(lblCol)
            }
            setOnClickListener {
                onClick()
                handler.removeCallbacks(hideOsdRunnable)
                if (player?.playWhenReady != false) {
                    handler.postDelayed(hideOsdRunnable, 6500L)
                }
            }
        }
    }

    private fun decoderShortLabel(): String = when (currentDecoderMode) {
        "hw" -> getString(R.string.player_decoder_hw)
        "sw_ffmpeg" -> getString(R.string.player_decoder_sw)
        "sw_mc" -> getString(R.string.player_decoder_sw_mc)
        else -> ""
    }

    private fun refreshTopChips() {
        chipsRow.removeAllViews()
        val t = ThemeEngine.tokens
        val chips = mutableListOf<Pair<String, Int>>()
        if (isLive) chips.add(getString(R.string.player_live) to t.danger)
        if (sourceName.isNotEmpty()) chips.add(sourceName to t.surface2)
        chips.add("Media3" to t.surface2)
        if (currentVideoSize.isNotEmpty()) chips.add(currentVideoSize to t.surface2)
        val codecsChip = listOf(
            currentVideoCodec.substringBefore(" · ").trim(),
            currentAudioCodec.substringBefore(" · ").trim(),
        ).filter { it.isNotEmpty() }.joinToString(" · ")
        if (codecsChip.isNotEmpty()) chips.add(codecsChip to t.surface2)
        val decChip = decoderShortLabel()
        if (decChip.isNotEmpty()) chips.add(decChip to ThemeEngine.blendAlpha(t.accent, 0.35f))

        for ((label, bg) in chips) {
            val tv = TextView(this).apply {
                text = label
                setTextColor(Color.WHITE)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                background = ThemeEngine.chipDrawable(this@PlayerActivity, bg, t.strokeStrong)
                setPadding(dp(7), dp(2), dp(7), dp(2))
            }
            chipsRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(5)
            })
        }
    }

    private fun loadSettingsAndStart() {
        scope.launch {
            val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            ThemeEngine.applyFromSettings(s.optString("skin", "default"), s.optString("customSkinsJson", "[]"))
            subFontScale = s.optInt("subtitleFontScale", 100)
            subLineHeight = s.optInt("subtitleLineHeight", 130)
            subBottomPct = s.optInt("subtitleBottomPct", 4).coerceIn(0, 40)
            subDelaySec = s.optDouble("subtitleDelaySec", 0.0).toFloat()
            subBgOpacity = s.optInt("subtitleBgOpacity", 60)
            subColor = s.optString("subtitleColor", "white")
            playbackRate = 1.0f
            aspectMode = s.optString("aspectMode", "fit")
            speedValueTv.text = formatSpeed(playbackRate)
            btnAspect.contentDescription = aspectLabel()
            applySubtitleStyle()
            applyAspectMode()
            loadEpgBanner()
            preloadSeriesPrefsAsync()

            if (!noHistory && startPosMs > 30_000L && !resumePrompted) {
                resumePrompted = true
                val dlg = FocusTrapDialog.showConfirm(
                    this@PlayerActivity,
                    getString(R.string.player_continue_title),
                    "",
                    getString(R.string.player_continue_from, formatMs(startPosMs)),
                    getString(R.string.player_start_over),
                    onPositive = { startExoPlayer(startPosMs) },
                    onNegative = { startExoPlayer(0L) },
                )
                dlg.setCancelable(false)
                dlg.setCanceledOnTouchOutside(false)
                trackDialog(dlg)
            } else {
                startExoPlayer(if (noHistory) 0L else startPosMs)
            }
        }
    }

    private fun loadEpgBanner() {
        if (!isLive) return
        val itemObj = try { JSONObject(itemJson) } catch (_: Throwable) { JSONObject() }
        val cid = itemObj.optString("tvgId").ifBlank { title }
        scope.launch {
            val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            val tzOff = s.optInt("timezoneOffset", 0)
            val arr = CoreBridge.optDataArray(
                CoreBridge.call("epg.nowNext", JSONObject().put("channelId", cid).put("channelName", title)),
            )
            if (arr.length() == 0) {
                epgBannerTv.visibility = View.GONE
                return@launch
            }
            val fmt = SimpleDateFormat("HH:mm", com.sergplayer.lite.ui.LanguageManager.activeLocale(this@PlayerActivity)).apply {
                timeZone = com.sergplayer.lite.ui.UiScaleHelper.resolveTimeZone(this@PlayerActivity, tzOff)
            }
            val p0 = arr.optJSONObject(0) ?: return@launch
            val nowStr = "${fmt.format(Date(p0.optLong("startTs") * 1000L))} ${p0.optString("title")}"
            val nextStr = arr.optJSONObject(1)?.let { "  ·  ${getString(R.string.desc_epg_next)}: ${it.optString("title")}" }.orEmpty()
            epgBannerTv.text = "$nowStr$nextStr"
            epgBannerTv.visibility = View.VISIBLE
        }
    }

    private fun startExoPlayer(seekMs: Long) {
        releasePlayer()
        errorCard.visibility = View.GONE
        val isLowRam = SergApp.instance.isLowRam
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(if (isLowRam) 8_000 else 15_000, if (isLowRam) 15_000 else 30_000, 1_500, 3_000)
            .setTargetBufferBytes(if (isLowRam) 12 * 1024 * 1024 else 28 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        // Decoupled Hardware-Video + FFmpeg-Audio RenderersFactory:
        //  1) VIDEO: Hardware MediaCodecVideoRenderer ALWAYS runs FIRST (unless preferSoftwareDecoder
        //     was explicitly triggered by an actual VIDEO decoder failure), with FfmpegVideoRenderer
        //     using 16 input / 16 output buffers so frame-level multithreading never stalls on 4 buffers.
        //  2) AUDIO: FfmpegAudioRenderer runs FIRST (unless disableFfmpegAudio) ahead of buggy/silent
        //     vendor AC-3/E-AC-3 MediaCodecs, feeding a strict 16-bit Stereo PCM DefaultAudioSink
        //     (no HDMI raw bitstream passthrough + automatic 5.1/7.1 -> 2.0 ITU downmix with center dialogue).
        val renderersFactory = object : DefaultRenderersFactory(this@PlayerActivity) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = buildCleanStereoPcmAudioSink()

            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: java.util.ArrayList<Renderer>,
            ) {
                super.buildVideoRenderers(
                    context,
                    EXTENSION_RENDERER_MODE_OFF,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    allowedVideoJoiningTimeMs,
                    out,
                )
                try {
                    val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
                    val ffVideo = FfmpegVideoRenderer(
                        allowedVideoJoiningTimeMs,
                        eventHandler,
                        eventListener,
                        MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                        threads,
                        16,
                        16,
                    )
                    if (preferSoftwareDecoder) {
                        out.add(0, ffVideo)
                    } else {
                        out.add(ffVideo)
                    }
                } catch (_: Throwable) {
                }
            }

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: java.util.ArrayList<Renderer>,
            ) {
                if (!disableFfmpegAudio) {
                    try {
                        // Dedicated AudioSink + mixer instance so MediaCodecAudioRenderer never
                        // overwrites FfmpegAudioRenderer's AudioSink.Listener or shares processor buffers
                        val ffAudio = FfmpegAudioRenderer(
                            eventHandler,
                            eventListener,
                            buildCleanStereoPcmAudioSink(),
                        )
                        out.add(ffAudio)
                    } catch (_: Throwable) {
                    }
                }
                super.buildAudioRenderers(
                    context,
                    EXTENSION_RENDERER_MODE_OFF,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    audioSink,
                    eventHandler,
                    eventListener,
                    out,
                )
            }
        }.apply {
            setEnableDecoderFallback(true)
        }

        val trackSelector = DefaultTrackSelector(this).apply {
            val b = buildUponParameters()
                .setExceedVideoConstraintsIfNecessary(true)
                .setExceedAudioConstraintsIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(true)
            val savedAudioLang = preloadedTrackPref?.optJSONObject("audio")?.optString("lang", "").orEmpty().trim()
            val appLang = Locale.getDefault().language.lowercase(Locale.US)
            if (savedAudioLang.isNotEmpty()) {
                b.setPreferredAudioLanguages(savedAudioLang)
            } else if (appLang == "ru" || appLang == "be" || appLang == "kk") {
                b.setPreferredAudioLanguages("rus", "ru")
            } else if (appLang.isNotEmpty()) {
                b.setPreferredAudioLanguages(appLang)
            }
            if (preloadedTrackPref?.optJSONObject("subtitle")?.optBoolean("off", false) == true) {
                b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            }
            setParameters(b)
        }

        val baseExtractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setTsExtractorFlags(
                DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                    DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS,
            )
        val extractorsFactory = AviAc3SafeExtractorsFactory(baseExtractors)

        val dsFactory = OkHttpDataSource.Factory(okHttpClient)
        var customUa: String? = null
        try {
            val hObj = JSONObject(headersJson)
            val map = mutableMapOf<String, String>()
            val it = hObj.keys()
            while (it.hasNext()) {
                val k = it.next(); val v = hObj.optString(k, "")
                if (v.isNotEmpty()) {
                    if (k.equals("User-Agent", ignoreCase = true)) {
                        customUa = v
                    } else {
                        map[k] = v
                    }
                }
            }
            if (map.isNotEmpty()) dsFactory.setDefaultRequestProperties(map)
        } catch (_: Throwable) {}
        // Match Chrome UA used by balancers (VK/OK CDNVideoHub signs HLS links to `srcAg=CHROME` and rejects okhttp/ExoPlayer UA with HTTP 400)
        dsFactory.setUserAgent(
            customUa ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        )

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory, extractorsFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,
            )
            .build()

        // Reset codec stats for the new stream
        currentVideoSize = ""
        currentVideoCodec = ""
        currentAudioCodec = ""
        currentVideoDecoderName = ""
        currentAudioDecoderName = ""
        currentVideoFps = 0f
        currentVideoBitrateKbps = 0
        currentVideoHdr = ""
        currentAudioChannels = 0
        currentAudioSampleRateKhz = 0
        currentAudioBitrateKbps = 0
        currentDecoderMode = "unknown"
        droppedFrames = 0
        totalRenderedFrames = 0
        refreshTopChips()

        // Show buffering card immediately while preparing
        streamStatTitleTv.text = getString(if (isTorrent) R.string.player_torrent_buffering else R.string.player_loading)
        streamStatNameTv.text = title
        streamStatBarTrack.visibility = if (isTorrent) View.VISIBLE else View.GONE
        streamStatPeersTv.visibility = if (isTorrent) View.VISIBLE else View.GONE
        if (isTorrent) streamStatPeersTv.text = getString(R.string.player_torrent_connecting)
        streamStatDetailTv.visibility = View.GONE
        streamStatCard.visibility = View.VISIBLE

        val mediaBuilder = MediaItem.Builder().setUri(Uri.parse(streamUrl))
        val subConfigs = mutableListOf<MediaItem.SubtitleConfiguration>()
        try {
            val arr = JSONArray(subtitlesJson)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val u = obj.optString("url", "")
                if (u.startsWith("http")) {
                    val mime = if (u.lowercase(Locale.US).contains(".vtt")) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP
                    subConfigs.add(
                        MediaItem.SubtitleConfiguration.Builder(Uri.parse(u))
                            .setMimeType(mime)
                            .setLanguage(obj.optString("lang", "ru"))
                            .setLabel(obj.optString("label", "Sub ${i + 1}"))
                            .build(),
                    )
                }
            }
        } catch (_: Throwable) {}
        if (subConfigs.isNotEmpty()) mediaBuilder.setSubtitleConfigurations(subConfigs)

        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                currentVideoDecoderName = decoderName
                currentDecoderMode = classifyDecoder(decoderName)
                refreshTopChips()
                if (infoPanel.visibility == View.VISIBLE) refreshInfoPanel(lastTorrentStat)
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                currentAudioDecoderName = decoderName
                if (infoPanel.visibility == View.VISIBLE) refreshInfoPanel(lastTorrentStat)
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?,
            ) {
                currentVideoCodec = formatVideoCodec(format)
                if (format.width > 0 && format.height > 0) {
                    currentVideoSize = "${format.width}×${format.height}"
                }
                if (format.frameRate > 0f) currentVideoFps = format.frameRate
                if (format.bitrate > 0) currentVideoBitrateKbps = format.bitrate / 1000
                refreshTopChips()
                if (infoPanel.visibility == View.VISIBLE) refreshInfoPanel(lastTorrentStat)
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?,
            ) {
                currentAudioCodec = formatAudioCodec(format)
                if (format.channelCount > 0) currentAudioChannels = format.channelCount
                if (format.sampleRate > 0) currentAudioSampleRateKhz = format.sampleRate / 1000
                if (format.bitrate > 0) currentAudioBitrateKbps = format.bitrate / 1000
                refreshTopChips()
                if (infoPanel.visibility == View.VISIBLE) refreshInfoPanel(lastTorrentStat)
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFramesCount: Int,
                elapsedMs: Long,
            ) {
                droppedFrames += droppedFramesCount
                if (infoPanel.visibility == View.VISIBLE) refreshInfoPanel(lastTorrentStat)
            }

            override fun onVideoDisabled(
                eventTime: AnalyticsListener.EventTime,
                decoderCounters: DecoderCounters,
            ) {
                totalRenderedFrames += decoderCounters.renderedOutputBufferCount
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onCues(cueGroup: CueGroup) {
                val normalized = cueGroup.cues.map { cue ->
                    val isTopCue = (cue.lineType == Cue.LINE_TYPE_FRACTION && cue.line != Cue.DIMEN_UNSET && cue.line < 0.35f) ||
                        (cue.lineType == Cue.LINE_TYPE_NUMBER && cue.line != Cue.DIMEN_UNSET && cue.line >= 0f && cue.line <= 3f)
                    if (isTopCue) {
                        cue
                    } else {
                        // Strip Subrip/WebVTT/SSA default bottom fraction (e.g. 0.92f or line=-1) that pushed
                        // subtitles one full line higher than "Subtitle preview".
                        cue.buildUpon()
                            .setLine(Cue.DIMEN_UNSET, Cue.TYPE_UNSET)
                            .setLineAnchor(Cue.TYPE_UNSET)
                            .build()
                    }
                }
                customSubtitleView.setCues(normalized)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val showBuf = playbackState == Player.STATE_BUFFERING || (isTorrent && playbackState == Player.STATE_IDLE)
                streamStatCard.visibility = if (showBuf && errorCard.visibility != View.VISIBLE) View.VISIBLE else View.GONE
                if (showBuf) {
                    streamStatTitleTv.text = getString(
                        if (isTorrent) R.string.player_torrent_buffering
                        else if (playbackState == Player.STATE_BUFFERING) R.string.player_buffering
                        else R.string.player_loading,
                    )
                    streamStatNameTv.text = title
                }
                if (playbackState == Player.STATE_READY) {
                    val durMs = exo.duration.coerceAtLeast(0L)
                    if (durMs > 0L && mkvChapters.isNotEmpty()) {
                        mkvSkipSegments = SkipSegmentsEngine.extractSkipSegmentsFromChapters(mkvChapters, durMs / 1000.0)
                        recomputeMergedSkipSegments()
                        updateChapterUi(exo.currentPosition.coerceAtLeast(0L), durMs)
                    } else if (mkvChapters.isEmpty() && !mkvRetryAfterReadyDone && !isLive && !noHistory && (isTorrent || mkvProbeFinishedEmpty)) {
                        // Probe MKV chapters once AFTER stream is READY (avoids competing with ExoPlayer's initial torrent buffering)
                        mkvRetryAfterReadyDone = true
                        retryMkvChaptersAfterReady()
                    }
                }
                if (playbackState == Player.STATE_ENDED) {
                    saveProgress()
                    hideSkipOffer()
                    if (queueItems.size > 1 && !isLive) {
                        if (nextEpisodeDismissed) {
                            showOsd(buttonsMode = true)
                        } else {
                            val nextIdx = getCachedSmartNextIndex()
                            if (nextIdx != null && nextIdx != queueIndex) {
                                switchQueue(nextIdx - queueIndex)
                            } else {
                                finish()
                            }
                        }
                    } else finish()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                UiIcons.setButtonLabelAndIcon(
                    btnPlayPause,
                    getString(if (isPlaying) R.string.player_btn_pause else R.string.player_btn_play),
                    if (isPlaying) R.drawable.ic_player_pause else R.drawable.ic_player_play,
                )
                if (::introNavPlayPauseBtn.isInitialized) {
                    updateIntroNavPlayPauseLabel(isPlaying)
                }
                if (!isPlaying) {
                    handler.removeCallbacks(hideOsdRunnable)
                } else if (osdVisible) {
                    handler.removeCallbacks(hideOsdRunnable)
                    handler.postDelayed(hideOsdRunnable, 6500L)
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    currentVideoSize = "${videoSize.width}×${videoSize.height}"
                    refreshTopChips()
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                exo.videoFormat?.let { currentVideoCodec = formatVideoCodec(it) }
                exo.audioFormat?.let { currentAudioCodec = formatAudioCodec(it) }
                exo.videoDecoderCounters?.let {
                    totalRenderedFrames = it.renderedOutputBufferCount
                    if (it.droppedBufferCount > droppedFrames) droppedFrames = it.droppedBufferCount
                }
                updatePlayerButtonsVisibility(tracks)
                restoreSeriesTrackPrefsIfNeeded(tracks)
                refreshTopChips()
                if (infoPanel.visibility == View.VISIBLE) refreshInfoPanel(lastTorrentStat)
            }

            override fun onPlayerError(error: PlaybackException) {
                val msg = error.message.orEmpty()
                val exoErr = error as? ExoPlaybackException
                val rendererName = exoErr?.rendererName.orEmpty()
                val errMime = exoErr?.rendererFormat?.sampleMimeType.orEmpty()
                val isAudioErr = errMime.startsWith("audio/", ignoreCase = true) ||
                    rendererName.contains("Audio", ignoreCase = true) ||
                    msg.contains("AudioRenderer", ignoreCase = true) ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
                val isDecoderCode = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> true
                    else -> false
                }
                val isVideoErr = !isAudioErr && (
                    errMime.startsWith("video/", ignoreCase = true) ||
                        rendererName.contains("Video", ignoreCase = true) ||
                        msg.contains("VideoRenderer", ignoreCase = true) ||
                        isDecoderCode
                    )

                // 1) If FFmpeg audio hit a corrupt leading packet, retry the SAME audio track once skipping +350ms
                if (isAudioErr && !disableFfmpegAudio && !ffmpegAudioRetryTried && fallbackRetryCount < 4) {
                    ffmpegAudioRetryTried = true
                    fallbackRetryCount++
                    val resumeAt = ((player?.currentPosition ?: startPosMs).coerceAtLeast(0L)) + 350L
                    handler.post { startExoPlayer(resumeAt) }
                    return
                }

                // 2) If platform actually has a MediaCodec for this audio MIME, try platform audio renderer (keeping HW video!)
                if (isAudioErr && !disableFfmpegAudio && fallbackRetryCount < 4 && hasPlatformAudioDecoder(errMime)) {
                    disableFfmpegAudio = true
                    fallbackRetryCount++
                    val resumeAt = (player?.currentPosition ?: startPosMs).coerceAtLeast(0L)
                    pulse("System audio fallback")
                    handler.post { startExoPlayer(resumeAt) }
                    return
                }

                // 3) Try another supported audio track if the container offers one
                if (isAudioErr && !audioTrackFallbackTried) {
                    val curTracks = player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO } ?: emptyList()
                    val altGroup = curTracks.firstOrNull { !it.isSelected && it.isSupported }
                    if (altGroup != null) {
                        audioTrackFallbackTried = true
                        disableFfmpegAudio = false
                        val resumeAt = (player?.currentPosition ?: startPosMs).coerceAtLeast(0L)
                        player?.let { p ->
                            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                                .setOverrideForType(TrackSelectionOverride(altGroup.mediaTrackGroup, 0))
                                .build()
                            p.seekTo(resumeAt)
                            p.prepare()
                            p.playWhenReady = true
                        }
                        pulse("Audio track fallback")
                        return
                    }
                }

                // 4) Last-resort audio safety net: keep video playing muted rather than blocking on a fatal modal
                if (isAudioErr && !muteAudioFallbackTried) {
                    muteAudioFallbackTried = true
                    val resumeAt = (player?.currentPosition ?: startPosMs).coerceAtLeast(0L)
                    player?.let { p ->
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                            .build()
                        p.seekTo(resumeAt)
                        p.prepare()
                        p.playWhenReady = true
                    }
                    Toast.makeText(this@PlayerActivity, R.string.player_audio_muted_fallback, Toast.LENGTH_LONG).show()
                    return
                }

                // 3) ONLY for actual VIDEO decoder errors, fall back to FFmpeg SW video (never triggered by audio!)
                if (isVideoErr && !swFallbackTried && fallbackRetryCount < 4) {
                    swFallbackTried = true
                    fallbackRetryCount++
                    preferSoftwareDecoder = true
                    val resumeAt = (player?.currentPosition ?: startPosMs).coerceAtLeast(0L)
                    pulse("FFmpeg SW")
                    Toast.makeText(this@PlayerActivity, "FFmpeg SW fallback", Toast.LENGTH_SHORT).show()
                    handler.post { startExoPlayer(resumeAt) }
                    return
                }

                streamStatCard.visibility = View.GONE
                val causeDetail = generateSequence(error.cause) { it.cause }
                    .take(3)
                    .mapNotNull { c -> c.message?.takeIf { it.isNotBlank() }?.let { "${c.javaClass.simpleName}: $it" } }
                    .joinToString(" ← ")
                errorMsgTv.text = if (causeDetail.isNotEmpty()) {
                    "${error.message ?: error.errorCodeName}\n$causeDetail"
                } else {
                    error.message ?: error.errorCodeName
                }
                errorCard.visibility = View.VISIBLE
                errorCard.post { FocusTrapDialog.collectFocusables(errorCard).firstOrNull()?.requestFocus() }
            }
        })

        playerView.player = exo
        exo.playbackParameters = PlaybackParameters(playbackRate)
        exo.setMediaItem(mediaBuilder.build(), seekMs.coerceAtLeast(0L))
        exo.prepare()
        exo.playWhenReady = true
        player = exo
        applySubtitleStyle()
        applyAspectMode()
        handler.removeCallbacks(tickerRunnable)
        handler.post(tickerRunnable)
        showOsd(buttonsMode = false)
        prefetchSmartNextIndex()
        loadChaptersAndSkipSegments()
    }

    private fun hasPlatformAudioDecoder(mime: String): Boolean {
        if (mime.isBlank()) return false
        return try {
            MediaCodecUtil.getDecoderInfos(mime, false, false).isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildCleanStereoPcmAudioSink(): AudioSink =
        DefaultAudioSink.Builder()
            .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
            .setAudioProcessors(arrayOf(buildStereoDownmixProcessor()))
            .setEnableFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(false)
            .build()

    private fun buildStereoDownmixProcessor(): ChannelMixingAudioProcessor {
        val p = ChannelMixingAudioProcessor()
        // 1ch Mono -> 2ch Stereo
        p.putChannelMixingMatrix(ChannelMixingMatrix.create(1, 2))
        // 2ch Stereo -> 2ch Stereo (Identity: ChannelMixingAudioProcessor returns NOT_SET = zero-cost bypass!)
        p.putChannelMixingMatrix(ChannelMixingMatrix.create(2, 2))
        // 3.0 (FL, FR, FC)
        p.putChannelMixingMatrix(ChannelMixingMatrix(3, 2, floatArrayOf(
            0.7071f, 0f,
            0f, 0.7071f,
            0.7071f, 0.7071f,
        )))
        // 4.0 Quad (FL, FR, BL, BR)
        p.putChannelMixingMatrix(ChannelMixingMatrix(4, 2, floatArrayOf(
            0.7071f, 0f,
            0f, 0.7071f,
            0.5f, 0f,
            0f, 0.5f,
        )))
        // 5.0 (FL, FR, FC, BL, BR)
        p.putChannelMixingMatrix(ChannelMixingMatrix(5, 2, floatArrayOf(
            0.7071f, 0f,
            0f, 0.7071f,
            0.7071f, 0.7071f,
            0.5f, 0f,
            0f, 0.5f,
        )))
        // 5.1 (FL, FR, FC, LFE, BL, BR) — crisp center dialogue + zero 16-bit clipping
        p.putChannelMixingMatrix(ChannelMixingMatrix(6, 2, floatArrayOf(
            0.7071f, 0f,
            0f, 0.7071f,
            0.7071f, 0.7071f,
            0.35f, 0.35f,
            0.5f, 0f,
            0f, 0.5f,
        )))
        // 6.1 (FL, FR, FC, LFE, BC, SL, SR)
        p.putChannelMixingMatrix(ChannelMixingMatrix(7, 2, floatArrayOf(
            0.7071f, 0f,
            0f, 0.7071f,
            0.7071f, 0.7071f,
            0.35f, 0.35f,
            0.45f, 0.45f,
            0.5f, 0f,
            0f, 0.5f,
        )))
        // 7.1 (FL, FR, FC, LFE, BL, BR, SL, SR)
        p.putChannelMixingMatrix(ChannelMixingMatrix(8, 2, floatArrayOf(
            0.7071f, 0f,
            0f, 0.7071f,
            0.7071f, 0.7071f,
            0.35f, 0.35f,
            0.45f, 0f,
            0f, 0.45f,
            0.45f, 0f,
            0f, 0.45f,
        )))
        // Safe fallback matrices for 9..16 channels so onConfigure never throws UnhandledAudioFormatException
        for (ch in 9..16) {
            val coeffs = FloatArray(ch * 2)
            coeffs[0] = 0.7071f // FL -> L
            coeffs[3] = 0.7071f // FR -> R
            coeffs[4] = 0.7071f; coeffs[5] = 0.7071f // FC -> L+R
            coeffs[6] = 0.3f; coeffs[7] = 0.3f // LFE
            for (c in 4 until ch) {
                if (c % 2 == 0) coeffs[c * 2] = 0.35f else coeffs[c * 2 + 1] = 0.35f
            }
            p.putChannelMixingMatrix(ChannelMixingMatrix(ch, 2, coeffs))
        }
        return p
    }

    private fun prefetchSmartNextIndex() {
        if (queueItems.size <= 1) {
            cachedSmartNextIdx = null
            smartNextLoadedForIdx = queueIndex
            return
        }
        val targetIdx = queueIndex
        if (smartNextLoadedForIdx == targetIdx) return
        cachedSmartNextIdx = if (targetIdx + 1 < queueItems.size) targetIdx + 1 else null
        smartNextLoadedForIdx = targetIdx
        val snapshot = queueItems.toList()
        scope.launch(Dispatchers.IO) {
            val resolved = try {
                val arr = JSONArray()
                for (q in snapshot) {
                    arr.put(JSONObject().put("id", q.optString("url")).put("name", q.optString("name")).put("url", q.optString("url")))
                }
                val r = CoreBridge.callSync("episode.resolveNext", JSONObject().put("items", arr).put("currentIdx", targetIdx))
                val d = CoreBridge.optDataObject(r)
                if (d.has("nextIdx") && !d.isNull("nextIdx")) d.optInt("nextIdx", -1).takeIf { it in snapshot.indices }
                else null
            } catch (_: Throwable) {
                if (targetIdx + 1 < snapshot.size) targetIdx + 1 else null
            }
            if (queueIndex == targetIdx) {
                cachedSmartNextIdx = resolved
            }
        }
    }

    private fun getCachedSmartNextIndex(): Int? {
        if (queueItems.size <= 1) return null
        if (smartNextLoadedForIdx != queueIndex) {
            prefetchSmartNextIndex()
        }
        return cachedSmartNextIdx
    }

    private fun switchQueue(delta: Int) {
        if (queueItems.isEmpty()) return
        val nextIdx = (queueIndex + delta).coerceIn(0, queueItems.lastIndex)
        if (nextIdx == queueIndex) return
        saveProgress()
        queueIndex = nextIdx
        val q = queueItems[queueIndex]
        streamUrl = q.optString("url")
        title = q.optString("name", title)
        sourceName = q.optString("sourceName", sourceName)
        itemJson = q.optString("itemJson", itemJson)
        // Update external subtitles for the newly selected episode!
        subtitlesJson = try {
            val obj = JSONObject(itemJson)
            obj.optJSONArray("subtitles")?.toString() ?: "[]"
        } catch (_: Throwable) { "[]" }
        noHistory = noHistory || q.optBoolean("noHistory", false)
        val qKind = q.optString("kind")
        isLive = !noHistory && (qKind == "live" || (streamUrl.contains(".m3u8") && qKind.isBlank()))
        titleTv.text = title
        startPosMs = 0L
        preferSoftwareDecoder = false
        swFallbackTried = false
        ffmpegAudioRetryTried = false
        disableFfmpegAudio = false
        audioTrackFallbackTried = false
        muteAudioFallbackTried = false
        fallbackRetryCount = 0
        smartNextLoadedForIdx = -1
        cachedSmartNextIdx = null
        muteAudioFallbackTried = false
        resetChaptersAndSkipState()
        updatePlayerButtonsVisibility(null)
        refreshTopChips()
        loadEpgBanner()
        pulse(title)
        startExoPlayer(0L)
    }

    private fun openChannelDrawer() {
        if (drawerOverlay.visibility == View.VISIBLE) {
            drawerOverlay.visibility = View.GONE
            return
        }
        chaptersDrawerOverlay.visibility = View.GONE
        infoPanel.visibility = View.GONE
        drawerList.removeAllViews()
        if (queueItems.isEmpty()) {
            drawerList.addView(TextView(this).apply {
                text = getString(R.string.common_empty)
                setTextColor(ThemeEngine.tokens.text3)
                setPadding(0, 0, 0, dp(10))
            })
            val closeBtn = FocusTrapDialog.makeButton(this, getString(R.string.common_close)).apply {
                setOnClickListener { drawerOverlay.visibility = View.GONE }
            }
            drawerList.addView(closeBtn)
            drawerOverlay.visibility = View.VISIBLE
            closeBtn.requestFocus()
            return
        } else {
            var selBtn: View? = null
            queueItems.forEachIndexed { idx, q ->
                val isCur = idx == queueIndex
                val btn = FocusTrapDialog.makeButton(this, (if (isCur) "▶  " else "") + q.optString("name"), primary = isCur).apply {
                    isSelected = isCur
                    setOnClickListener {
                        drawerOverlay.visibility = View.GONE
                        val delta = idx - queueIndex
                        if (delta != 0) switchQueue(delta)
                    }
                }
                drawerList.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
                if (isCur) selBtn = btn
            }
            drawerOverlay.visibility = View.VISIBLE
            (selBtn ?: FocusTrapDialog.collectFocusables(drawerList).firstOrNull())?.requestFocus()
            return
        }
    }

    private fun toggleInfoPanel() {
        drawerOverlay.visibility = View.GONE
        chaptersDrawerOverlay.visibility = View.GONE
        subSettingsOverlay.visibility = View.GONE
        subPreviewTv.visibility = View.GONE
        infoPanel.visibility = if (infoPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (infoPanel.visibility == View.VISIBLE) refreshInfoPanel(lastTorrentStat)
    }

    private fun classifyDecoder(decoderName: String): String {
        val low = decoderName.lowercase(Locale.US)
        return when {
            low.isEmpty() -> "unknown"
            low.contains("ffmpeg") -> "sw_ffmpeg"
            low.contains("c2.android.") || low.contains("omx.google.") || low.contains(".sw.") -> "sw_mc"
            else -> "hw"
        }
    }

    private fun shortDecoderName(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        return if (clean.length > 28) clean.take(26) + "…" else clean
    }

    private fun formatVideoCodec(fmt: Format): String {
        val mime = fmt.sampleMimeType.orEmpty().lowercase(Locale.US)
        val base = when {
            mime.contains("hevc") || mime.contains("h265") -> "H.265 (HEVC)"
            mime.contains("avc") || mime.contains("h264") -> "H.264 (AVC)"
            mime.contains("av01") || mime.contains("av1") -> "AV1"
            mime.contains("vp9") || mime.contains("x-vnd.on2.vp9") -> "VP9"
            mime.contains("vp8") || mime.contains("x-vnd.on2.vp8") -> "VP8"
            mime.contains("mp4v") -> "MPEG-4 (XviD/DivX)"
            mime.contains("mpeg2") -> "MPEG-2"
            mime.contains("mpeg") -> "MPEG-1/2"
            mime.contains("wmv") || mime.contains("vc1") -> "VC-1 / WMV"
            mime.contains("dolby-vision") -> "Dolby Vision"
            mime.contains("divx") || mime.contains("xvid") -> "XviD / DivX"
            else -> fmt.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US).orEmpty()
        }
        val extras = mutableListOf<String>()
        val colorInfo = fmt.colorInfo
        if (colorInfo != null) {
            if (colorInfo.colorTransfer == C.COLOR_TRANSFER_ST2084) {
                extras.add("HDR10")
            } else if (colorInfo.colorTransfer == C.COLOR_TRANSFER_HLG) {
                extras.add("HLG")
            }
            if (colorInfo.lumaBitdepth == 10) {
                extras.add("10-bit")
            }
        }
        if (fmt.bitrate > 0) {
            extras.add(String.format(Locale.US, "%.1f Mbps", fmt.bitrate / 1_000_000.0))
        }
        return if (extras.isEmpty()) base else "$base · ${extras.joinToString(" · ")}"
    }

    private fun formatAudioCodec(fmt: Format): String {
        val mime = fmt.sampleMimeType.orEmpty().lowercase(Locale.US)
        val base = when {
            mime.contains("eac3-joc") -> "E-AC-3 Atmos"
            mime.contains("eac3") -> "E-AC-3"
            mime.contains("ac3") -> "AC-3"
            mime.contains("true-hd") || mime.contains("truehd") -> "TrueHD"
            mime.contains("vnd.dts.hd") -> "DTS-HD"
            mime.contains("dts") -> "DTS"
            mime.contains("opus") -> "Opus"
            mime.contains("flac") -> "FLAC"
            mime.contains("vorbis") -> "Vorbis"
            mime.contains("mp4a") -> "AAC"
            mime.contains("mpeg-l2") -> "MP2"
            mime.contains("mpeg") -> "MP3"
            mime.contains("alac") -> "ALAC"
            mime.contains("raw") -> "PCM"
            mime.contains("wma") -> "WMA"
            else -> fmt.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US).orEmpty()
        }
        val extras = mutableListOf<String>()
        when (fmt.channelCount) {
            1 -> extras.add("1.0")
            2 -> extras.add("2.0")
            6 -> extras.add("5.1")
            8 -> extras.add("7.1")
            else -> if (fmt.channelCount > 0) extras.add("${fmt.channelCount} ch")
        }
        if (fmt.sampleRate > 0) {
            extras.add("${fmt.sampleRate / 1000} kHz")
        }
        if (fmt.bitrate > 0) {
            extras.add("${fmt.bitrate / 1000} kbps")
        }
        return if (extras.isEmpty()) base else "$base · ${extras.joinToString(" · ")}"
    }

    private fun readCpuLoad1m(): String = try {
        val text = java.io.File("/proc/loadavg").readText().trim()
        text.split(Regex("\\s+")).firstOrNull()?.toDoubleOrNull()?.let {
            String.format(Locale.US, "%.2f", it)
        } ?: "—"
    } catch (_: Throwable) { "—" }

    private fun readCpuTempC(): String = try {
        var found: String? = null
        val dir = java.io.File("/sys/class/thermal")
        val zones = dir.listFiles { f -> f.name.startsWith("thermal_zone") } ?: emptyArray()
        for (z in zones.sortedBy { it.name }) {
            val tFile = java.io.File(z, "temp")
            if (!tFile.canRead()) continue
            val raw = tFile.readText().trim().toDoubleOrNull() ?: continue
            val c = if (raw > 200.0) raw / 1000.0 else raw
            if (c in 10.0..120.0) {
                found = "${c.toInt()} °C"
                break
            }
        }
        found ?: "—"
    } catch (_: Throwable) { "—" }

    private fun maskUrl(raw: String): String {
        val clean = raw.trim()
        return if (clean.length > 48) clean.take(45) + "…" else clean
    }

    private fun selectedTrackLabel(trackType: Int): String? {
        val exo = player ?: return null
        for (g in exo.currentTracks.groups) {
            if (g.type != trackType) continue
            for (i in 0 until g.length) {
                if (g.isTrackSelected(i)) {
                    val fmt = g.getTrackFormat(i)
                    return listOfNotNull(
                        fmt.label,
                        fmt.language?.uppercase(Locale.US),
                        fmt.sampleMimeType?.substringAfter('/'),
                    ).joinToString(" · ").ifBlank { null }
                }
            }
        }
        return null
    }

    private fun refreshInfoPanel(torrentObj: JSONObject?) {
        val t = ThemeEngine.tokens
        val mb = getString(R.string.player_info_mb)
        val rows = mutableListOf<Pair<String, String>>()

        rows.add(getString(R.string.player_info_engine) to "Media3 + NextLib FFmpeg")
        val resVal = if (currentVideoSize.isNotEmpty()) {
            if (currentVideoFps > 0f) String.format(Locale.US, "%s · %.2f fps", currentVideoSize, currentVideoFps)
            else currentVideoSize
        } else "—"
        rows.add(getString(R.string.player_info_resolution) to resVal)
        rows.add(getString(R.string.player_info_video_codec) to currentVideoCodec.ifBlank { "—" })
        rows.add(getString(R.string.player_info_audio_codec) to currentAudioCodec.ifBlank { "—" })

        val decBase = when (currentDecoderMode) {
            "hw" -> getString(R.string.player_decoder_hw)
            "sw_ffmpeg" -> getString(R.string.player_decoder_sw)
            "sw_mc" -> getString(R.string.player_decoder_sw_mc)
            else -> getString(R.string.player_decoder_unknown)
        }
        val decFull = if (currentVideoDecoderName.isNotEmpty()) "$decBase (${shortDecoderName(currentVideoDecoderName)})" else decBase
        rows.add(getString(R.string.player_info_decoder) to decFull)

        if (currentAudioDecoderName.isNotEmpty()) {
            rows.add(getString(R.string.player_info_audio_decoder) to shortDecoderName(currentAudioDecoderName))
        }

        val counters = player?.videoDecoderCounters
        val totalF = counters?.renderedOutputBufferCount ?: totalRenderedFrames
        val droppedF = maxOf(droppedFrames, counters?.droppedBufferCount ?: 0)
        if (totalF > 0) {
            rows.add(getString(R.string.player_info_dropped) to "$droppedF / $totalF")
        }

        rows.add(getString(R.string.player_info_cpu_load) to readCpuLoad1m())
        rows.add(getString(R.string.player_info_cpu_temp) to readCpuTempC())

        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val sysMi = ActivityManager.MemoryInfo()
        if (am != null) {
            am.getMemoryInfo(sysMi)
            val totalMb = sysMi.totalMem / (1024 * 1024)
            val freeMb = sysMi.availMem / (1024 * 1024)
            val usedMb = (totalMb - freeMb).coerceAtLeast(0L)
            rows.add(getString(R.string.player_info_mem_used) to "$usedMb / $totalMb $mb")
            rows.add(getString(R.string.player_info_mem_free) to "$freeMb $mb")
        }

        val rt = Runtime.getRuntime()
        val jvmMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val mi = Debug.MemoryInfo()
        Debug.getMemoryInfo(mi)
        val pssMb = mi.totalPss / 1024
        rows.add(getString(R.string.player_info_mem_process) to "$pssMb / $jvmMb $mb")

        val qualityLabel = if (player?.trackSelectionParameters?.overrides?.values?.any { it.type == C.TRACK_TYPE_VIDEO } == true) {
            currentVideoSize.ifBlank { getString(R.string.player_quality_auto) }
        } else {
            getString(R.string.player_quality_auto)
        }
        rows.add(getString(R.string.player_info_quality) to qualityLabel)
        rows.add(getString(R.string.player_info_audio_track) to (selectedTrackLabel(C.TRACK_TYPE_AUDIO) ?: "—"))
        val subDisabled = player?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true
        val subLabel = if (subDisabled) getString(R.string.player_sub_off) else (selectedTrackLabel(C.TRACK_TYPE_TEXT) ?: getString(R.string.player_sub_off))
        rows.add(getString(R.string.player_info_subtitles) to subLabel)

        val exo = player
        val bufSec = if (exo != null) ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L) / 1000.0) else 0.0
        rows.add(getString(R.string.player_info_buffer) to String.format(Locale.US, "%.1f s", bufSec))

        if (torrentObj != null) {
            val spdBps = torrentObj.optLong("downloadSpeedBps", 0L)
            val spdLabel = formatSpeedUnit(spdBps)
            val cacheMb = torrentObj.optLong("cacheUsedBytes", 0L) / (1024.0 * 1024.0)
            val capMb = torrentObj.optLong("cacheCapBytes", 0L) / (1024.0 * 1024.0)
            rows.add(
                getString(R.string.player_info_torrent) to String.format(
                    Locale.US,
                    "↓ %s/s · S:%d/P:%d · %.0f/%.0f %s",
                    spdLabel, torrentObj.optInt("seeds"), torrentObj.optInt("peersConnected"), cacheMb, capMb, mb,
                ),
            )
        }
        rows.add(getString(R.string.player_info_url) to maskUrl(streamUrl))

        infoRowsBox.removeAllViews()
        rows.forEachIndexed { idx, (label, value) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, dp(3))
            }
            val lblTv = TextView(this).apply {
                text = label
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val valTv = TextView(this).apply {
                text = value
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.END
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), 0, 0, 0)
            }
            row.addView(lblTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(valTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            infoRowsBox.addView(row)
            if (idx < rows.lastIndex) {
                infoRowsBox.addView(View(this).apply {
                    setBackgroundColor(Color.parseColor("#12FFFFFF"))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
            }
        }
    }

    private val SPEED_STEPS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    private fun formatSpeed(rate: Float): String {
        return if (rate == 1.0f || rate == 2.0f) String.format(Locale.US, "%.1f", rate)
        else String.format(Locale.US, "%.2f", rate).trimEnd('0').trimEnd('.')
    }

    private fun stepSpeed(delta: Int) {
        val idx = SPEED_STEPS.indexOfFirst { kotlin.math.abs(it - playbackRate) < 0.05f }.let { if (it < 0) 2 else it }
        val nextIdx = (idx + delta).coerceIn(0, SPEED_STEPS.lastIndex)
        playbackRate = SPEED_STEPS[nextIdx]
        player?.playbackParameters = PlaybackParameters(playbackRate)
        val lbl = formatSpeed(playbackRate)
        speedValueTv.text = lbl
        pulse("${lbl}×")
    }

    private fun aspectLabel(): String = when (aspectMode) {
        "fill" -> getString(R.string.player_aspect_fill)
        "zoom" -> getString(R.string.player_aspect_zoom)
        "16:9" -> getString(R.string.player_aspect_16_9)
        "4:3" -> getString(R.string.player_aspect_4_3)
        else -> getString(R.string.player_aspect_fit)
    }

    private fun cycleAspect() {
        val modes = listOf("fit", "fill", "zoom", "16:9", "4:3")
        aspectMode = modes[(modes.indexOf(aspectMode) + 1) % modes.size]
        applyAspectMode()
        btnAspect.contentDescription = aspectLabel()
        pulse(aspectLabel())
        persistPlayerPref("aspectMode", aspectMode)
    }

    private fun applyAspectMode() {
        playerView.resizeMode = when (aspectMode) {
            "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            "16:9" -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
            "4:3" -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    private fun persistPlayerPref(key: String, value: Any) {
        scope.launch {
            val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            s.put(key, value)
            CoreBridge.call("settings.save", s)
        }
    }

    private fun showQualityPicker() {
        val exo = player ?: return
        val opts = mutableListOf(FocusTrapDialog.Option("__auto__", getString(R.string.player_quality_auto)))
        val refs = mutableListOf<Pair<Tracks.Group, Int>>()
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                val label = "${fmt.width}×${fmt.height}" + if (fmt.bitrate > 0) " (${fmt.bitrate / 1000} kbps)" else ""
                opts.add(FocusTrapDialog.Option(refs.size.toString(), (if (g.isTrackSelected(i)) "✓ " else "") + label))
                refs.add(g to i)
            }
        }
        val dlg = FocusTrapDialog.showSelect(this, getString(R.string.player_btn_quality), opts) { p ->
            if (p.value == "__auto__") {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
            } else {
                val (g, idx) = refs.getOrNull(p.value.toIntOrNull() ?: -1) ?: return@showSelect
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, idx)).build()
            }
        }
        trackDialog(dlg)
    }

    private fun openSubtitlesDialog() {
        val exo = player ?: return
        val options = mutableListOf(FocusTrapDialog.Option("__off__", getString(R.string.player_sub_off)))
        val trackRefs = mutableListOf<Pair<Tracks.Group, Int>>()
        var selectedVal = "__off__"
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                val label = listOfNotNull(
                    fmt.label,
                    fmt.language?.uppercase(Locale.US),
                    fmt.sampleMimeType?.substringAfter('/'),
                ).joinToString(" · ").ifBlank { "Sub ${trackRefs.size + 1}" }
                val idxStr = trackRefs.size.toString()
                if (g.isTrackSelected(i)) selectedVal = idxStr
                options.add(FocusTrapDialog.Option(idxStr, label))
                trackRefs.add(g to i)
            }
        }
        options.add(FocusTrapDialog.Option("__sub_settings__", getString(R.string.settings_subtitles)))
        var openingSubSettings = false
        val dlg = FocusTrapDialog.showSelect(this, getString(R.string.player_sub_tracks), options, selectedVal) { picked ->
            when (picked.value) {
                "__off__" -> {
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                    saveSeriesSubtitlePref(off = true, name = null, lang = null, index = null)
                }
                "__sub_settings__" -> {
                    openingSubSettings = true
                    openSubSettingsPanel()
                }
                else -> {
                    val (group, trackIdx) = trackRefs.getOrNull(picked.value.toIntOrNull() ?: -1) ?: return@showSelect
                    val fmt = group.getTrackFormat(trackIdx)
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIdx))
                        .build()
                    saveSeriesSubtitlePref(off = false, name = fmt.label, lang = fmt.language, index = trackIdx)
                }
            }
        }
        trackDialog(dlg) {
            if (!openingSubSettings && osdVisible && osdButtonsMode) {
                bottomOverlay.postDelayed({
                    if (osdVisible && osdButtonsMode && subSettingsOverlay.visibility != View.VISIBLE) {
                        focusControl(btnSubs)
                    }
                }, 40L)
            }
        }
    }

    private fun launchExternalSystemChooser() {
        val pos = player?.currentPosition?.coerceAtLeast(0L) ?: startPosMs
        player?.pause()
        saveProgress()
        ExternalPlayerLauncher.launch(this, "system", streamUrl, title, pos, headersJson, subtitlesJson)
    }

    private fun toggleFavorite() {
        scope.launch {
            val itemObj = try { JSONObject(itemJson) } catch (_: Throwable) { JSONObject().put("id", streamUrl).put("name", title).put("url", streamUrl) }
            val r = CoreBridge.call("favorites.toggle", itemObj)
            isFavorite = CoreBridge.optDataObject(r).optBoolean("isFavorite", !isFavorite)
            val starRes = if (isFavorite) R.drawable.ic_ui_star_filled else R.drawable.ic_ui_star
            val starTint = if (isFavorite) Color.parseColor("#FFFFD166") else null
            UiIcons.setButtonIcon(btnFavBottom, starRes, tintOverride = starTint)
            pulse(if (isFavorite) getString(R.string.common_fav_add) else getString(R.string.common_fav_remove))
        }
    }

    private fun subtitleColorForKey(key: String): Int = when (key) {
        "yellow" -> Color.YELLOW
        "cyan" -> Color.CYAN
        "green" -> Color.GREEN
        else -> Color.WHITE
    }

    private fun applySubtitleStyle() {
        val textColor = subtitleColorForKey(subColor)
        val bgAlpha = ((subBgOpacity.coerceIn(0, 90) / 100f) * 255f).toInt()
        val bgColor = Color.argb(bgAlpha, 0, 0, 0)
        val style = CaptionStyleCompat(textColor, bgColor, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, ThemeEngine.typeface())
        val containerH = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val bottomPx = ((subBottomPct.coerceIn(0, 40) / 100f) * containerH).toInt().coerceAtLeast(0)
        val textSp = 18f * (subFontScale / 100f)

        // Position both our normalized SubtitleView and "Subtitle preview" using the exact same bottomPx
        // with bottomPaddingFraction = 0f and stripped cue.line so they align 1:1 without the +1 line jump.
        customSubtitleView.apply {
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setStyle(style)
            setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            setBottomPaddingFraction(0f)
            setPadding(0, 0, 0, bottomPx)
            requestLayout()
        }
        playerView.subtitleView?.visibility = View.GONE
        subPreviewTv.setTextColor(textColor)
        subPreviewTv.setBackgroundColor(bgColor)
        subPreviewTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        subPreviewTv.setLineSpacing(0f, subLineHeight / 100f)
        val lp = subPreviewTv.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && containerH > 0) {
            lp.bottomMargin = bottomPx
            subPreviewTv.layoutParams = lp
        }
    }

    private fun formatAudioCodecBadge(mime: String?): String {
        val m = mime?.lowercase(Locale.US).orEmpty()
        return when {
            m.contains("eac3-joc") -> "Dolby Digital+ Atmos"
            m.contains("eac3") -> "Dolby Digital+"
            m.contains("ac3") -> "Dolby Digital"
            m.contains("truehd") -> "TrueHD"
            m.contains("dts-hd") || m.contains("dtshd") -> "DTS-HD"
            m.contains("dts") -> "DTS"
            m.contains("mp4a") || m.contains("aac") -> "AAC"
            m.contains("opus") -> "Opus"
            m.contains("flac") -> "FLAC"
            m.contains("vorbis") -> "Vorbis"
            m.contains("mpeg") -> "MP3"
            m.contains("raw") || m.contains("pcm") -> "PCM"
            m.isNotEmpty() -> m.substringAfter('/').uppercase(Locale.US)
            else -> ""
        }
    }

    private fun iso2LangBadge(lang: String?): String {
        val base = lang?.trim()?.lowercase(Locale.US)?.substringBefore('-')?.substringBefore('_').orEmpty()
        if (base.isEmpty() || base == "und" || base == "unk") return ""
        return when (base) {
            "rus", "ru" -> "RU"
            "eng", "en" -> "EN"
            "ukr", "uk" -> "UK"
            "bel", "be" -> "BE"
            "kaz", "kk" -> "KK"
            "deu", "ger", "de" -> "DE"
            "fra", "fre", "fr" -> "FR"
            "spa", "es" -> "ES"
            "ita", "it" -> "IT"
            "por", "pt" -> "PT"
            "jpn", "ja" -> "JA"
            "kor", "ko" -> "KO"
            "zho", "chi", "zh" -> "ZH"
            "pol", "pl" -> "PL"
            "tur", "tr" -> "TR"
            else -> base.take(2).uppercase(Locale.US)
        }
    }

    private fun showTrackPicker(trackType: Int) {
        val exo = player ?: return
        val options = mutableListOf<FocusTrapDialog.Option>()
        val trackRefs = mutableListOf<Pair<Tracks.Group, Int>>()
        var selectedVal: String? = null
        if (trackType == C.TRACK_TYPE_TEXT) options.add(FocusTrapDialog.Option("__off__", getString(R.string.player_sub_off)))
        for (g in exo.currentTracks.groups) {
            if (g.type != trackType) continue
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                val idxStr = trackRefs.size.toString()
                if (g.isTrackSelected(i)) selectedVal = idxStr
                if (trackType == C.TRACK_TYPE_AUDIO) {
                    val langCode = iso2LangBadge(fmt.language)
                    val langTitle = fmt.language?.let {
                        val loc = Locale(it)
                        loc.getDisplayLanguage(Locale.getDefault()).replaceFirstChar { c -> c.titlecase(Locale.getDefault()) }
                    }.orEmpty()
                    val title = fmt.label?.trim()?.takeIf { it.isNotEmpty() }
                        ?: langTitle.takeIf { it.isNotEmpty() }
                        ?: "Track ${trackRefs.size + 1}"
                    val ch = fmt.channelCount
                    val chDesc = when {
                        ch >= 6 -> getString(R.string.player_audio_surround)
                        ch == 2 -> getString(R.string.player_audio_stereo)
                        ch == 1 -> getString(R.string.player_audio_mono)
                        ch > 0 -> getString(R.string.player_audio_channels_fmt, ch)
                        else -> ""
                    }
                    val layoutChip = when {
                        ch >= 8 -> "7.1"
                        ch >= 6 -> "5.1"
                        ch == 2 -> "2.0"
                        ch == 1 -> "1.0"
                        else -> ""
                    }
                    val codecChip = formatAudioCodecBadge(fmt.sampleMimeType)
                    val chips = listOf(layoutChip, codecChip).filter { it.isNotEmpty() }
                    options.add(
                        FocusTrapDialog.Option(
                            value = idxStr,
                            label = title,
                            subtitle = chDesc,
                            badge = langCode,
                            chips = chips,
                        )
                    )
                } else {
                    val label = listOfNotNull(fmt.label, fmt.language?.uppercase(Locale.US), fmt.sampleMimeType?.substringAfter('/'))
                        .joinToString(" · ")
                        .ifBlank { "Track ${trackRefs.size + 1}" }
                    options.add(FocusTrapDialog.Option(idxStr, label))
                }
                trackRefs.add(g to i)
            }
        }
        val titleRes = if (trackType == C.TRACK_TYPE_AUDIO) R.string.player_audio_tracks else R.string.player_sub_tracks
        val dlg = FocusTrapDialog.showSelect(this, getString(titleRes), options, selectedVal) { picked ->
            if (picked.value == "__off__") {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                saveSeriesSubtitlePref(off = true, name = null, lang = null, index = null)
                return@showSelect
            }
            val (group, trackIdx) = trackRefs.getOrNull(picked.value.toIntOrNull() ?: -1) ?: return@showSelect
            val fmt = group.getTrackFormat(trackIdx)
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(trackType, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIdx))
                .build()
            if (trackType == C.TRACK_TYPE_AUDIO) {
                saveSeriesAudioPref(name = fmt.label, lang = fmt.language, index = trackIdx)
            } else if (trackType == C.TRACK_TYPE_TEXT) {
                saveSeriesSubtitlePref(off = false, name = fmt.label, lang = fmt.language, index = trackIdx)
            }
        }
        trackDialog(dlg) {
            if (trackType == C.TRACK_TYPE_AUDIO && osdVisible && osdButtonsMode) {
                bottomOverlay.postDelayed({
                    if (osdVisible && osdButtonsMode) focusControl(btnAudio)
                }, 40L)
            }
        }
    }

    private fun buildSubSettingsOverlay() {
        val t = ThemeEngine.tokens
        subSettingsRows.clear()
        subSettingsOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener { closeSubSettingsPanel() }
        }
        subSettingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60B1020"))
                setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#2BFFFFFF"))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(18), dp(16), dp(18), dp(16))
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        subSettingsPanel.addView(TextView(this).apply {
            text = getString(R.string.settings_subtitles)
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(0, 0, 0, dp(10))
        })

        fun addStepperRow(
            label: String,
            decLabel: String,
            incLabel: String,
            valueViewSetter: (TextView) -> Unit,
            onDec: () -> Unit,
            onInc: () -> Unit,
        ) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val lblTv = TextView(this).apply {
                text = label
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
            val decBtn = UiIcons.makeToolbarButton(this, label = decLabel, heightDp = 34, padHdp = 11, textSizeSp = 12.5f).apply {
                setOnClickListener { onDec(); saveAndRefreshSubSettings() }
            }
            val valTv = TextView(this).apply {
                setTextColor(Color.WHITE)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                gravity = Gravity.CENTER
                minimumWidth = dp(58)
            }
            valueViewSetter(valTv)
            val incBtn = UiIcons.makeToolbarButton(this, label = incLabel, heightDp = 34, padHdp = 11, textSizeSp = 12.5f).apply {
                setOnClickListener { onInc(); saveAndRefreshSubSettings() }
            }
            row.addView(lblTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
            row.addView(decBtn)
            row.addView(valTv)
            row.addView(incBtn)
            subSettingsPanel.addView(row)
            subSettingsRows.add(listOf(decBtn, incBtn))
        }

        addStepperRow(
            getString(R.string.sub_label_size),
            "−", "+",
            { subFontValTv = it },
            { subFontScale = (subFontScale - 10).coerceIn(60, 200) },
            { subFontScale = (subFontScale + 10).coerceIn(60, 200) },
        )
        addStepperRow(
            getString(R.string.sub_label_line_height),
            "−", "+",
            { subLineHeightValTv = it },
            { subLineHeight = (subLineHeight - 10).coerceIn(100, 220) },
            { subLineHeight = (subLineHeight + 10).coerceIn(100, 220) },
        )
        addStepperRow(
            getString(R.string.sub_label_bottom),
            "−", "+",
            { subBottomValTv = it },
            { subBottomPct = (subBottomPct - 2).coerceIn(0, 40) },
            { subBottomPct = (subBottomPct + 2).coerceIn(0, 40) },
        )
        addStepperRow(
            getString(R.string.sub_label_delay),
            "−", "+",
            { subDelayValTv = it },
            { subDelaySec = ((subDelaySec - 0.5f) * 2f).let { Math.round(it) / 2f }.coerceIn(-30f, 30f) },
            { subDelaySec = ((subDelaySec + 0.5f) * 2f).let { Math.round(it) / 2f }.coerceIn(-30f, 30f) },
        )
        addStepperRow(
            getString(R.string.sub_label_bg),
            "−", "+",
            { subBgValTv = it },
            { subBgOpacity = (subBgOpacity - 10).coerceIn(0, 90) },
            { subBgOpacity = (subBgOpacity + 10).coerceIn(0, 90) },
        )

        // Color row (exact 4 webOS color buttons)
        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(7), 0, dp(6))
        }
        colorRow.addView(TextView(this).apply {
            text = getString(R.string.sub_label_color)
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(5))
        })
        val colorBtnsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val colors = listOf(
            "white" to R.string.sub_color_white,
            "yellow" to R.string.sub_color_yellow,
            "cyan" to R.string.sub_color_cyan,
            "green" to R.string.sub_color_green,
        )
        subColorButtons.clear()
        val colorRowBtns = mutableListOf<View>()
        colors.forEachIndexed { idx, (key, resId) ->
            val swatchColor = subtitleColorForKey(key)
            val btn = UiIcons.makeToolbarButton(
                this,
                label = getString(resId),
                heightDp = 34,
                selected = subColor == key,
                padHdp = 8,
                textSizeSp = 12f,
            ).apply {
                UiIcons.applyButtonTint(this, swatchColor)
                setOnFocusChangeListener { v, _ ->
                    // Keep the button font permanently colored in its actual subtitle color!
                    UiIcons.applyButtonTint(v, swatchColor)
                }
                setOnClickListener {
                    subColor = key
                    saveAndRefreshSubSettings()
                }
            }
            subColorButtons[key] = btn
            colorRowBtns.add(btn)
            colorBtnsRow.addView(btn, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                if (idx < colors.lastIndex) marginEnd = dp(5)
            })
        }
        subSettingsRows.add(colorRowBtns)
        colorRow.addView(colorBtnsRow)
        subSettingsPanel.addView(colorRow)

        // Footer: Reset + Close
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val resetBtn = UiIcons.makeToolbarButton(
            this,
            label = getString(R.string.sub_reset_default),
            iconRes = R.drawable.ic_ui_refresh,
            heightDp = 36,
            padHdp = 10,
            textSizeSp = 12f,
        ).apply {
            setOnClickListener {
                subFontScale = 100
                subLineHeight = 130
                subBottomPct = 4
                subDelaySec = 0f
                subBgOpacity = 60
                subColor = "white"
                saveAndRefreshSubSettings()
            }
        }
        val closeBtn = UiIcons.makeToolbarButton(
            this,
            label = getString(R.string.common_close),
            heightDp = 36,
            primary = true,
            padHdp = 14,
            textSizeSp = 12.5f,
        ).apply {
            setOnClickListener { closeSubSettingsPanel() }
        }
        footer.addView(resetBtn, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(8) })
        footer.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
        subSettingsPanel.addView(footer)
        subSettingsRows.add(listOf(resetBtn, closeBtn))

        subSettingsOverlay.addView(subSettingsPanel, FrameLayout.LayoutParams(dp(410), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(44)
            marginEnd = dp(44)
        })
        root.addView(subSettingsOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        refreshSubSettingsValues()
    }

    private fun refreshSubSettingsValues() {
        subFontValTv.text = "$subFontScale%"
        subLineHeightValTv.text = "$subLineHeight%"
        subBottomValTv.text = "$subBottomPct%"
        val secUnit = getString(R.string.sub_sec)
        subDelayValTv.text = if (subDelaySec > 0f) String.format(Locale.US, "+%.1f %s", subDelaySec, secUnit)
        else String.format(Locale.US, "%.1f %s", subDelaySec, secUnit)
        subBgValTv.text = "$subBgOpacity%"
        subColorButtons.forEach { (k, v) ->
            v.isSelected = (k == subColor)
            UiIcons.applyButtonTint(v, subtitleColorForKey(k))
        }
    }

    private fun saveAndRefreshSubSettings() {
        refreshSubSettingsValues()
        applySubtitleStyle()
        scope.launch {
            val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            s.put("subtitleFontScale", subFontScale)
                .put("subtitleLineHeight", subLineHeight)
                .put("subtitleBottomPct", subBottomPct)
                .put("subtitleDelaySec", subDelaySec.toDouble())
                .put("subtitleBgOpacity", subBgOpacity)
                .put("subtitleColor", subColor)
            CoreBridge.call("settings.save", s)
        }
    }

    private fun focusControl(view: View?): Boolean {
        if (view == null) return false
        return if (view.isInTouchMode) view.requestFocusFromTouch() else view.requestFocus()
    }

    private fun openSubSettingsPanel() {
        infoPanel.visibility = View.GONE
        drawerOverlay.visibility = View.GONE
        chaptersDrawerOverlay.visibility = View.GONE
        setOsdVisible(false)
        refreshSubSettingsValues()
        applySubtitleStyle()
        subPreviewTv.visibility = View.VISIBLE
        subSettingsOverlay.visibility = View.VISIBLE
        val firstBtn = subSettingsRows.firstOrNull()?.firstOrNull()
        subSettingsPanel.post {
            if (subSettingsOverlay.visibility == View.VISIBLE) focusControl(firstBtn)
        }
        // Also retry after Dialog.dismiss() returns window focus to PlayerActivity
        subSettingsPanel.postDelayed({
            if (subSettingsOverlay.visibility == View.VISIBLE) {
                val cur = currentFocus
                if (cur == null || subSettingsRows.none { it.contains(cur) }) {
                    focusControl(firstBtn)
                }
            }
        }, 70L)
    }

    private fun closeSubSettingsPanel() {
        subSettingsOverlay.visibility = View.GONE
        subPreviewTv.visibility = View.GONE
        showOsd(buttonsMode = true, focusTarget = btnSubs)
    }

    // ── Dialog tracking, MKV Chapters & Smart Skip / Next Episode ──

    private fun trackDialog(dlg: android.app.Dialog, onDismissExtra: (() -> Unit)? = null) {
        activeDialogCount++
        dlg.setOnDismissListener {
            activeDialogCount = (activeDialogCount - 1).coerceAtLeast(0)
            onDismissExtra?.invoke()
        }
    }

    private fun resetChaptersAndSkipState() {
        segmentsLoadJob?.cancel()
        segmentsLoadJob = null
        loadedMetaUrl = ""
        mkvProbeFinishedEmpty = false
        mkvRetryAfterReadyDone = false
        mkvChapters = emptyList()
        mkvSkipSegments = emptyList()
        remoteSkipSegments = emptyList()
        mergedSkipSegments = emptyList()
        lastChapterTicksTrackW = -1
        lastChapterTicksDurMs = -1L
        lastChapterTicksCount = -1
        handledOrDismissedSkipKeys.clear()
        nextEpisodeDismissed = false
        openingAutoSkipExecutedInEpisode = false
        openingAutoSkipSuppressedByRewind = false
        currentSeriesSkipKey = ""
        currentSeasonNum = 0
        currentEpisodeNum = 0
        previewTestOverride = false
        manualSeriesSkipRanges = ManualSeriesSkipRanges()
        if (::btnIntroSkip.isInitialized) updateIntroSkipButtonState()
        if (::introEditorOverlay.isInitialized && introEditorOverlay.visibility == View.VISIBLE) {
            closeIntroEditor(restoreOsd = false)
        }
        hideSkipOffer()
        chaptersDrawerOverlay.visibility = View.GONE
        btnChapters.visibility = View.GONE
        chapterPillTv.visibility = View.GONE
        chapterTicksContainer.removeAllViews()
        chapterTicksContainer.visibility = View.GONE
    }

    private fun resolveSeriesSkipKey(itemObj: JSONObject, imdbId: String): String {
        val normImdb = imdbId.trim().lowercase(Locale.ROOT)
        if (SkipSegmentsEngine.isValidImdbId(normImdb)) return "imdb:$normImdb"
        val rawCardId = itemObj.optString("cardId", "").trim()
        val cardId = rawCardId.removePrefix("novinki:card:").removePrefix("card:novinki:").removePrefix("novinki:")
        if (cardId.isNotEmpty()) return SkipPrefs.normalizeSkipKey("card:$cardId")
        val seriesTitle = itemObj.optString("seriesTitle", "").trim()
        val baseTitle = seriesTitle.ifBlank {
            stripEpisodeSuffix(title).ifBlank {
                stripEpisodeSuffix(itemObj.optString("name", "")).ifBlank { title }
            }
        }
        val normTitle = normalizeSeriesKey(baseTitle)
        if (normTitle.isNotEmpty()) return "title:$normTitle"
        return itemObj.optString("id", "").trim().ifBlank { streamUrl }
    }

    private fun saveSeriesAudioPref(name: String?, lang: String?, index: Int?) {
        val key = ensureSeriesSkipKey()
        if (key.isEmpty()) return
        val audio = JSONObject()
        if (!name.isNullOrBlank()) audio.put("name", name)
        if (!lang.isNullOrBlank()) audio.put("lang", lang)
        if (index != null && index >= 0) audio.put("index", index)
        lastSavedAudioPref = audio
        val payload = JSONObject().put("seriesKey", key).put("audio", audio)
        lastSavedSubPref?.let { payload.put("subtitle", it) }
        scope.launch {
            CoreBridge.call("trackPrefs.set", payload)
        }
    }

    private fun saveSeriesSubtitlePref(off: Boolean, name: String?, lang: String?, index: Int?) {
        val key = ensureSeriesSkipKey()
        if (key.isEmpty()) return
        val sub = JSONObject().put("off", off)
        if (!off) {
            if (!name.isNullOrBlank()) sub.put("name", name)
            if (!lang.isNullOrBlank()) sub.put("lang", lang)
            if (index != null && index >= 0) sub.put("index", index)
        }
        lastSavedSubPref = sub
        val payload = JSONObject().put("seriesKey", key).put("subtitle", sub)
        lastSavedAudioPref?.let { payload.put("audio", it) }
        scope.launch {
            CoreBridge.call("trackPrefs.set", payload)
        }
    }

    private fun findMatchingTrack(
        tracks: Tracks,
        trackType: Int,
        wantName: String,
        wantLang: String,
        wantIdx: Int,
    ): Pair<Tracks.Group, Int>? {
        val candidates = mutableListOf<Pair<Tracks.Group, Int>>()
        for (g in tracks.groups) {
            if (g.type != trackType) continue
            for (i in 0 until g.length) {
                if (g.isTrackSupported(i)) candidates.add(g to i)
            }
        }
        if (candidates.isEmpty()) return null
        if (wantName.isNotEmpty()) {
            candidates.firstOrNull { (g, i) ->
                g.getTrackFormat(i).label?.equals(wantName, ignoreCase = true) == true
            }?.let { return it }
            candidates.firstOrNull { (g, i) ->
                g.getTrackFormat(i).label?.contains(wantName, ignoreCase = true) == true
            }?.let { return it }
        }
        if (wantLang.isNotEmpty()) {
            candidates.firstOrNull { (g, i) ->
                g.getTrackFormat(i).language?.equals(wantLang, ignoreCase = true) == true
            }?.let { return it }
        }
        if (wantIdx >= 0) {
            candidates.firstOrNull { (_, i) -> i == wantIdx }?.let { return it }
            candidates.getOrNull(wantIdx)?.let { return it }
        }
        return null
    }

    private suspend fun preloadSeriesPrefsAsync() {
        if (isLive || noHistory) return
        val itemObj = try { JSONObject(itemJson) } catch (_: Throwable) { JSONObject() }
        val imdbId = itemObj.optString("imdbId", "").ifBlank { itemObj.optString("imdb_id", "") }.trim()
        val key = resolveSeriesSkipKey(itemObj, imdbId)
        if (key.isEmpty()) return
        currentSeriesSkipKey = key
        val (ranges, trackPref) = withContext(Dispatchers.IO) {
            val r = SkipPrefs.getSeriesSkipRanges(this@PlayerActivity, key)
            val tp = try {
                val resp = CoreBridge.callSync("trackPrefs.get", JSONObject().put("seriesKey", key))
                if (resp.optBoolean("ok")) CoreBridge.optDataObject(resp) else JSONObject()
            } catch (_: Throwable) {
                JSONObject()
            }
            r to tp
        }
        manualSeriesSkipRanges = ranges
        preloadedTrackPrefKey = key
        preloadedTrackPref = trackPref
    }

    private fun restoreSeriesTrackPrefsIfNeeded(tracks: Tracks) {
        if (tracksRestoredForEpisode || isLive || noHistory) return
        val hasAudioOrText = tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_TEXT }
        if (!hasAudioOrText) return
        val exo = player ?: return
        val key = ensureSeriesSkipKey()
        if (key.isEmpty()) {
            tracksRestoredForEpisode = true
            return
        }
        tracksRestoredForEpisode = true
        val pref = if (preloadedTrackPrefKey == key && preloadedTrackPref != null) {
            preloadedTrackPref!!
        } else {
            try {
                val resp = CoreBridge.callSync("trackPrefs.get", JSONObject().put("seriesKey", key))
                if (resp.optBoolean("ok")) CoreBridge.optDataObject(resp) else JSONObject()
            } catch (_: Throwable) {
                JSONObject()
            }
        }
        var builder = exo.trackSelectionParameters.buildUpon()
        var changed = false
        val hasSavedAudio = pref.optJSONObject("audio") != null
        pref.optJSONObject("audio")?.let { a ->
            lastSavedAudioPref = a
            val match = findMatchingTrack(
                tracks = tracks,
                trackType = C.TRACK_TYPE_AUDIO,
                wantName = a.optString("name", "").trim(),
                wantLang = a.optString("lang", "").trim(),
                wantIdx = if (a.has("index") && !a.isNull("index")) a.optInt("index", -1) else -1,
            )
            if (match != null && !match.first.isTrackSelected(match.second)) {
                builder = builder
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                    .setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
                changed = true
            }
        }
        if (!hasSavedAudio && Locale.getDefault().language.equals("ru", ignoreCase = true)) {
            fun isRussianFormat(fmt: androidx.media3.common.Format): Boolean {
                val l = fmt.language?.trim()?.lowercase(Locale.US).orEmpty()
                if (l == "ru" || l == "rus" || l.startsWith("ru-") || l.startsWith("ru_")) return true
                val lbl = fmt.label?.trim().orEmpty()
                return lbl.any { it in '\u0400'..'\u04ff' } ||
                    Regex("""\b(?:rus|russian)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)
            }
            val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            val curIsRussian = audioGroups.any { g ->
                (0 until g.length).any { i -> g.isTrackSelected(i) && isRussianFormat(g.getTrackFormat(i)) }
            }
            if (!curIsRussian) {
                var ruMatch: Pair<Tracks.Group, Int>? = null
                for (g in audioGroups) {
                    for (i in 0 until g.length) {
                        if (g.isTrackSupported(i) && isRussianFormat(g.getTrackFormat(i))) {
                            ruMatch = g to i
                            break
                        }
                    }
                    if (ruMatch != null) break
                }
                if (ruMatch != null && !ruMatch.first.isTrackSelected(ruMatch.second)) {
                    builder = builder
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                        .setOverrideForType(TrackSelectionOverride(ruMatch.first.mediaTrackGroup, ruMatch.second))
                    changed = true
                }
            }
        }
        pref.optJSONObject("subtitle")?.let { s ->
            lastSavedSubPref = s
            if (s.optBoolean("off", false)) {
                val anySubSelected = tracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
                if (anySubSelected || !exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
                    builder = builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    changed = true
                }
            } else {
                val match = findMatchingTrack(
                    tracks = tracks,
                    trackType = C.TRACK_TYPE_TEXT,
                    wantName = s.optString("name", "").trim(),
                    wantLang = s.optString("lang", "").trim(),
                    wantIdx = if (s.has("index") && !s.isNull("index")) s.optInt("index", -1) else -1,
                )
                if (match != null && !match.first.isTrackSelected(match.second)) {
                    builder = builder
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
                    changed = true
                }
            }
        }
        if (changed) {
            exo.trackSelectionParameters = builder.build()
        }
    }

    private fun ensureSeriesSkipKey(): String {
        if (currentSeriesSkipKey.isNotEmpty()) return currentSeriesSkipKey
        val itemObj = try { JSONObject(itemJson) } catch (_: Throwable) { JSONObject() }
        val imdbId = itemObj.optString("imdbId", "").ifBlank { itemObj.optString("imdb_id", "") }.trim()
        currentSeriesSkipKey = resolveSeriesSkipKey(itemObj, imdbId)
        tracksRestoredForEpisode = false
        lastSavedAudioPref = null
        lastSavedSubPref = null
        manualSeriesSkipRanges = SkipPrefs.getSeriesSkipRanges(this, currentSeriesSkipKey)
        return currentSeriesSkipKey
    }

    private fun recomputeMergedSkipSegments() {
        mergedSkipSegments = SkipSegmentsEngine.mergeSkipSegments(
            mkvSegments = mkvSkipSegments,
            remoteSegments = remoteSkipSegments,
            manualIntro = manualSeriesSkipRanges.intro,
            manualPreview = manualSeriesSkipRanges.preview,
        )
    }

    private fun hasExternalSubtitles(): Boolean {
        if (subtitlesJson.isBlank() || subtitlesJson == "[]") return false
        return try {
            JSONArray(subtitlesJson).length() > 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun updatePlayerButtonsVisibility(tracks: Tracks? = player?.currentTracks) {
        if (!::btnPlayPause.isInitialized) return
        val hasQueue = queueItems.size > 1
        btnPrev.visibility = if (hasQueue && queueIndex > 0) View.VISIBLE else View.GONE
        btnNext.visibility = if (hasQueue && queueIndex < queueItems.lastIndex) View.VISIBLE else View.GONE
        btnList.visibility = if (hasQueue) View.VISIBLE else View.GONE
        btnChapters.visibility = if (mkvChapters.size >= 2 && !isLive) View.VISIBLE else View.GONE
        btnIntroSkip.visibility = if (!isLive && !noHistory) View.VISIBLE else View.GONE

        var audioCount = 0
        var textCount = 0
        var videoCount = 0
        if (tracks != null) {
            for (g in tracks.groups) {
                when (g.type) {
                    C.TRACK_TYPE_AUDIO -> audioCount += g.length
                    C.TRACK_TYPE_TEXT -> textCount += g.length
                    C.TRACK_TYPE_VIDEO -> videoCount += g.length
                }
            }
        }
        btnAudio.visibility = if (audioCount > 1) View.VISIBLE else View.GONE
        btnSubs.visibility = if (textCount > 0 || hasExternalSubtitles()) View.VISIBLE else View.GONE
        btnQuality.visibility = if (videoCount > 1) View.VISIBLE else View.GONE

        val speedVis = if (!isLive) View.VISIBLE else View.GONE
        speedPill.visibility = speedVis
        bSpeedDown.visibility = speedVis
        bSpeedUp.visibility = speedVis

        btnFavBottom.visibility = if (!noHistory) View.VISIBLE else View.GONE

        if (osdVisible && osdButtonsMode && !hasAnyOverlayBlockingSkip()) {
            val cur = currentFocus
            if (cur != null && playerButtons.contains(cur) && cur.visibility != View.VISIBLE) {
                focusControl(btnPlayPause)
            }
        }
    }

    private fun updateIntroSkipButtonState() {
        if (!::btnIntroSkip.isInitialized) return
        btnIntroSkip.visibility = if (!isLive && !noHistory) View.VISIBLE else View.GONE
        btnIntroSkip.isSelected = false
    }

    private fun formatSecMmSs(sec: Int): String {
        val clamped = sec.coerceAtLeast(0)
        val h = clamped / 3600
        val m = (clamped % 3600) / 60
        val s = clamped % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.ROOT, "%02d:%02d", m, s)
    }

    private fun onUserSeek(prevPosMs: Long, targetPosMs: Long, explicitBackward: Boolean = false) {
        if (::introEditorOverlay.isInitialized && introEditorOverlay.visibility == View.VISIBLE) return
        val isBackward = explicitBackward || targetPosMs < prevPosMs - 1500L
        if (!isBackward) return
        val duringOpeningOffer = activeSkipOffer?.isNextEpisode == false
        if (duringOpeningOffer) {
            hideSkipOffer()
        }
        // Only suppress a *second* auto-skip in this episode when the user rewinds after an
        // opening auto-skip already fired (or while an opening skip offer is currently active).
        // Ordinary backward seeks earlier in the episode must not disable upcoming intro skips!
        if (openingAutoSkipExecutedInEpisode || duringOpeningOffer) {
            openingAutoSkipSuppressedByRewind = true
        }
    }

    // ── Translucent Series Intro Editor Overlay ──

    private fun makeIntroBtn(
        label: String,
        primary: Boolean = false,
        textSizeSp: Float = 12.5f,
        padH: Int = 10,
        padV: Int = 8,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        typeface = ThemeEngine.typeface(bold = primary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        background = ThemeEngine.buttonSelector(this@PlayerActivity, primary = primary)
        setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
        isFocusable = true
        isFocusableInTouchMode = false
        isClickable = true
        setOnFocusChangeListener { v, hasFocus ->
            (v as? TextView)?.setTextColor(ThemeEngine.focusedTextColor(hasFocus, v.isSelected))
        }
    }

    private fun stopIntroHoldRepeat() {
        introHoldRunnable?.let { handler.removeCallbacks(it) }
        introHoldRunnable = null
        introHoldActiveView = null
    }

    private fun startIntroHoldRepeat(target: View, onStep: (Int) -> Unit) {
        stopIntroHoldRepeat()
        introHoldActiveView = target
        introHoldStartRealMs = android.os.SystemClock.elapsedRealtime()
        onStep(1)
        val r = object : Runnable {
            override fun run() {
                if (introHoldActiveView !== target || introEditorOverlay.visibility != View.VISIBLE) {
                    stopIntroHoldRepeat()
                    return
                }
                val elapsed = android.os.SystemClock.elapsedRealtime() - introHoldStartRealMs
                val step = when {
                    elapsed >= 2200L -> 10
                    elapsed >= 1000L -> 5
                    else -> 1
                }
                onStep(step)
                handler.postDelayed(this, 85L)
            }
        }
        introHoldRunnable = r
        handler.postDelayed(r, 350L)
    }

    private fun attachIntroHoldButton(btn: View, onStep: (Int) -> Unit) {
        introHoldStepHandlers[btn] = onStep
        btn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    focusControl(v)
                    startIntroHoldRepeat(v, onStep)
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    stopIntroHoldRepeat()
                    true
                }
                else -> false
            }
        }
    }

    private fun getActiveDraftStartSec(): Int =
        if (introEditorIsPreviewTab) introDraftPreviewStartSec else introDraftIntroStartSec

    private fun getActiveDraftEndSec(): Int =
        if (introEditorIsPreviewTab) introDraftPreviewEndSec else introDraftIntroEndSec

    private fun setActiveDraftStartSec(sec: Int) {
        if (introEditorIsPreviewTab) introDraftPreviewStartSec = sec else introDraftIntroStartSec = sec
    }

    private fun setActiveDraftEndSec(sec: Int) {
        if (introEditorIsPreviewTab) introDraftPreviewEndSec = sec else introDraftIntroEndSec = sec
    }

    private fun activeTabDisplayName(): String =
        getString(if (introEditorIsPreviewTab) R.string.player_manual_tab_preview else R.string.player_manual_tab_intro)

    private fun adjustIntroDraftStart(deltaSec: Int) {
        val durSec = ((player?.duration?.coerceAtLeast(0L) ?: 0L) / 1000L).toInt()
        val maxSec = if (durSec > 10) (durSec - 1) else 7200
        setActiveDraftStartSec((getActiveDraftStartSec() + deltaSec).coerceIn(0, maxSec))
        refreshIntroEditorUi()
    }

    private fun adjustIntroDraftEnd(deltaSec: Int) {
        val durSec = ((player?.duration?.coerceAtLeast(0L) ?: 0L) / 1000L).toInt()
        val maxSec = if (durSec > 10) durSec else 7200
        setActiveDraftEndSec((getActiveDraftEndSec() + deltaSec).coerceIn(0, maxSec))
        refreshIntroEditorUi()
    }

    private fun introEditorSeekBy(deltaMs: Long) {
        val exo = player ?: return
        if (!exo.isCurrentMediaItemSeekable) return
        val maxDur = exo.duration.coerceAtLeast(0L)
        val cur = exo.currentPosition.coerceAtLeast(0L)
        val target = if (maxDur > 0L) (cur + deltaMs).coerceIn(0L, maxDur) else (cur + deltaMs).coerceAtLeast(0L)
        exo.seekTo(target)
        refreshIntroEditorPos(target, maxDur)
    }

    private fun updateIntroNavPlayPauseLabel(isPlaying: Boolean) {
        introNavPlayPauseBtn.text = if (isPlaying) {
            "⏸ ${getString(R.string.player_btn_pause)}"
        } else {
            "▶ ${getString(R.string.player_btn_play)}"
        }
    }

    private fun refreshIntroEditorPos(posMs: Long, durMs: Long) {
        if (!::introEditorPosTv.isInitialized) return
        val curStr = formatMs(posMs.coerceAtLeast(0L))
        val durStr = if (durMs > 0L) formatMs(durMs) else "--:--"
        introEditorPosTv.text = getString(R.string.player_manual_current_pos, curStr, durStr)
    }

    private fun switchIntroEditorTab(previewTab: Boolean) {
        if (introEditorIsPreviewTab == previewTab) return
        stopIntroHoldRepeat()
        introEditorIsPreviewTab = previewTab
        refreshIntroEditorUi()
    }

    private fun updateSliderTabVisual(tabBtn: TextView, active: Boolean, hasFocus: Boolean) {
        val t = ThemeEngine.tokens
        tabBtn.isSelected = active
        tabBtn.typeface = ThemeEngine.typeface(bold = active)
        tabBtn.background = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            when {
                active && hasFocus -> {
                    setColor(t.accent)
                    setStroke(dp(2).coerceAtLeast(2), Color.WHITE)
                }
                active -> {
                    setColor(t.accent)
                }
                hasFocus -> {
                    setColor(Color.parseColor("#33FFFFFF"))
                    setStroke(dp(2).coerceAtLeast(2), Color.WHITE)
                }
                else -> {
                    setColor(Color.TRANSPARENT)
                }
            }
        }
        tabBtn.setTextColor(
            when {
                active -> Color.WHITE
                hasFocus -> Color.WHITE
                else -> Color.parseColor("#B3FFFFFF")
            },
        )
    }

    private fun refreshIntroEditorUi() {
        if (!::introStartValTv.isInitialized) return
        val t = ThemeEngine.tokens

        // Update top slider switch visual state & dot indicator for configured ranges
        val introHas = ManualIntroRange(introDraftIntroStartSec, introDraftIntroEndSec).isValid()
        val previewHas = ManualIntroRange(introDraftPreviewStartSec, introDraftPreviewEndSec).isValid()
        val introLabel = getString(R.string.player_manual_tab_intro)
        val previewLabel = getString(R.string.player_manual_tab_preview)
        introEditorTabIntroBtn.text = if (introHas) "● $introLabel" else introLabel
        introEditorTabPreviewBtn.text = if (previewHas) "● $previewLabel" else previewLabel
        updateSliderTabVisual(introEditorTabIntroBtn, active = !introEditorIsPreviewTab, hasFocus = introEditorTabIntroBtn.hasFocus())
        updateSliderTabVisual(introEditorTabPreviewBtn, active = introEditorIsPreviewTab, hasFocus = introEditorTabPreviewBtn.hasFocus())

        // Explanatory caption directly below the slider
        introEditorExplainTv.text = getString(
            if (introEditorIsPreviewTab) R.string.player_manual_preview_explain else R.string.player_manual_intro_explain,
        )

        // Update column headers for active tab
        introStartHeaderTv.text = getString(
            if (introEditorIsPreviewTab) R.string.player_manual_preview_start else R.string.player_manual_intro_start,
        )
        introEndHeaderTv.text = getString(
            if (introEditorIsPreviewTab) R.string.player_manual_preview_end else R.string.player_manual_intro_end,
        )

        val startSec = getActiveDraftStartSec()
        val endSec = getActiveDraftEndSec()
        introStartValTv.text = formatSecMmSs(startSec)
        introEndValTv.text = formatSecMmSs(endSec)

        val candidate = ManualIntroRange(startSec, endSec)
        if (candidate.isValid()) {
            introEditorSummaryTv.text = getString(
                R.string.player_manual_intro_range_len,
                activeTabDisplayName(),
                formatSecMmSs(candidate.startSec),
                formatSecMmSs(candidate.endSec),
                candidate.lengthSec,
            )
            introEditorSummaryTv.setTextColor(t.accent)
        } else if (startSec == 0 && endSec == 0) {
            introEditorSummaryTv.text = "${activeTabDisplayName()}: ${getString(R.string.player_manual_intro_not_set)}"
            introEditorSummaryTv.setTextColor(t.text3)
        } else {
            introEditorSummaryTv.text = getString(R.string.player_manual_intro_invalid_range)
            introEditorSummaryTv.setTextColor(t.danger)
        }
    }

    private fun openIntroTimeTextInput(isStart: Boolean, anchor: View) {
        stopIntroHoldRepeat()
        val initial = formatSecMmSs(if (isStart) getActiveDraftStartSec() else getActiveDraftEndSec())
        val dlgTitle = getString(
            if (introEditorIsPreviewTab) {
                if (isStart) R.string.player_manual_preview_start else R.string.player_manual_preview_end
            } else {
                if (isStart) R.string.player_manual_intro_start else R.string.player_manual_intro_end
            },
        )
        val dlg = FocusTrapDialog.showInput(
            activity = this,
            title = dlgTitle,
            hint = getString(R.string.player_manual_intro_edit_hint),
            initialValue = initial,
        ) { raw ->
            val parsed = SkipSegmentsEngine.parseTimeInputToSec(raw)
            if (parsed == null) {
                pulse(getString(R.string.player_manual_intro_invalid_time))
            } else {
                val durSec = ((player?.duration?.coerceAtLeast(0L) ?: 0L) / 1000L).toInt()
                val maxSec = if (durSec > 10) durSec else 7200
                if (isStart) {
                    setActiveDraftStartSec(parsed.coerceIn(0, maxSec))
                } else {
                    setActiveDraftEndSec(parsed.coerceIn(0, maxSec))
                }
                refreshIntroEditorUi()
            }
        }
        trackDialog(dlg) {
            if (introEditorOverlay.visibility == View.VISIBLE) {
                introEditorPanel.post { focusControl(anchor) }
            }
        }
    }

    private fun buildIntroEditorOverlay() {
        val t = ThemeEngine.tokens
        introEditorRows.clear()
        introHoldStepHandlers.clear()
        introNavSeekButtons.clear()

        introEditorOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
        }

        val screenW = resources.displayMetrics.widthPixels
        val panelW = dp(780).coerceAtMost((screenW - dp(32)).coerceAtLeast(dp(420)))
        introEditorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B00B111C"))
                setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#55FFFFFF"))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(18), dp(10), dp(18), dp(12))
            isClickable = true
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }

        // Very top: Pill Slider Switcher ([ Заставка | Превью ])
        val sliderTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#88060A12"))
                setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#44FFFFFF"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        fun makeSliderSegment(label: String, isPreview: Boolean): TextView = TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), dp(7), dp(14), dp(7))
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setOnClickListener { switchIntroEditorTab(previewTab = isPreview) }
            setOnFocusChangeListener { v, hasFocus ->
                val active = if (isPreview) introEditorIsPreviewTab else !introEditorIsPreviewTab
                updateSliderTabVisual(v as TextView, active = active, hasFocus = hasFocus)
            }
        }
        introEditorTabIntroBtn = makeSliderSegment(getString(R.string.player_manual_tab_intro), isPreview = false)
        introEditorTabPreviewBtn = makeSliderSegment(getString(R.string.player_manual_tab_preview), isPreview = true)
        sliderTrack.addView(introEditorTabIntroBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sliderTrack.addView(introEditorTabPreviewBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(3)
        })
        introEditorPanel.addView(
            sliderTrack,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            },
        )

        // Explanatory caption + current configured range summary directly under the slider
        introEditorExplainTv = TextView(this).apply {
            text = getString(R.string.player_manual_intro_explain)
            setTextColor(Color.parseColor("#CCFFFFFF"))
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        introEditorPanel.addView(
            introEditorExplainTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(3)
            },
        )
        introEditorSummaryTv = TextView(this).apply {
            setTextColor(t.accent)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        introEditorPanel.addView(
            introEditorSummaryTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            },
        )

        // Top 2-column split: Start | End
        val columnsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun makeTimeEditBox(): TextView = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            background = ThemeEngine.buttonSelector(this@PlayerActivity, primary = false)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setOnFocusChangeListener { v, hasFocus ->
                (v as? TextView)?.setTextColor(ThemeEngine.focusedTextColor(hasFocus, v.isSelected))
            }
        }

        // Left column: Start
        val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        introStartHeaderTv = TextView(this).apply {
            text = getString(R.string.player_manual_intro_start)
            setTextColor(Color.parseColor("#D9FFFFFF"))
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(5))
        }
        val btnSetStartNow = makeIntroBtn(getString(R.string.player_manual_intro_set_current), textSizeSp = 12.5f).apply {
            setOnClickListener {
                val curSec = ((player?.currentPosition?.coerceAtLeast(0L) ?: 0L) / 1000L).toInt()
                setActiveDraftStartSec(curSec)
                refreshIntroEditorUi()
            }
        }
        val startTimeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnStartMinus = makeIntroBtn("−", textSizeSp = 16f, padH = 12, padV = 6)
        introStartValTv = makeTimeEditBox()
        val btnStartPlus = makeIntroBtn("+", textSizeSp = 16f, padH = 12, padV = 6)
        attachIntroHoldButton(btnStartMinus) { step -> adjustIntroDraftStart(-step) }
        attachIntroHoldButton(btnStartPlus) { step -> adjustIntroDraftStart(step) }
        introStartValTv.setOnClickListener { openIntroTimeTextInput(isStart = true, anchor = introStartValTv) }
        startTimeRow.addView(btnStartMinus, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
        startTimeRow.addView(introStartValTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6); marginEnd = dp(6)
        })
        startTimeRow.addView(btnStartPlus, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
        leftCol.addView(introStartHeaderTv)
        leftCol.addView(btnSetStartNow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        leftCol.addView(startTimeRow)

        val vDivider = View(this).apply {
            setBackgroundColor(Color.parseColor("#44FFFFFF"))
        }

        // Right column: End
        val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        introEndHeaderTv = TextView(this).apply {
            text = getString(R.string.player_manual_intro_end)
            setTextColor(Color.parseColor("#D9FFFFFF"))
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(5))
        }
        val btnSetEndNow = makeIntroBtn(getString(R.string.player_manual_intro_set_current), textSizeSp = 12.5f).apply {
            setOnClickListener {
                val curSec = ((player?.currentPosition?.coerceAtLeast(0L) ?: 0L) / 1000L).toInt()
                setActiveDraftEndSec(curSec)
                refreshIntroEditorUi()
            }
        }
        val endTimeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnEndMinus = makeIntroBtn("−", textSizeSp = 16f, padH = 12, padV = 6)
        introEndValTv = makeTimeEditBox()
        val btnEndPlus = makeIntroBtn("+", textSizeSp = 16f, padH = 12, padV = 6)
        attachIntroHoldButton(btnEndMinus) { step -> adjustIntroDraftEnd(-step) }
        attachIntroHoldButton(btnEndPlus) { step -> adjustIntroDraftEnd(step) }
        introEndValTv.setOnClickListener { openIntroTimeTextInput(isStart = false, anchor = introEndValTv) }
        endTimeRow.addView(btnEndMinus, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
        endTimeRow.addView(introEndValTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(6); marginEnd = dp(6)
        })
        endTimeRow.addView(btnEndPlus, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
        rightCol.addView(introEndHeaderTv)
        rightCol.addView(btnSetEndNow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        rightCol.addView(endTimeRow)

        columnsRow.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        columnsRow.addView(vDivider, LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT).apply {
            marginStart = dp(12); marginEnd = dp(12)
        })
        columnsRow.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        introEditorPanel.addView(columnsRow)

        val hDiv1 = View(this).apply { setBackgroundColor(Color.parseColor("#33FFFFFF")) }
        introEditorPanel.addView(hDiv1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
            topMargin = dp(9); bottomMargin = dp(7)
        })

        // Prominent live current position pill right above navigation bar
        introEditorPosTv = TextView(this).apply {
            text = getString(R.string.player_manual_current_pos, "00:00", "--:--")
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#88060A12"))
                setStroke(dp(1).coerceAtLeast(1), ThemeEngine.blendAlpha(t.accent, 0.55f))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(16), dp(5), dp(16), dp(5))
        }
        introEditorPanel.addView(
            introEditorPosTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            },
        )

        // Navigation bar: -30c <<< | -10c << | -5c < | Play/Pause | > +5c | >> +10c | >>> +30c
        val secUnit = getString(R.string.sub_sec)
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bM30 = makeIntroBtn("−30$secUnit <<<", textSizeSp = 12f, padH = 6, padV = 8).apply {
            setOnClickListener { introEditorSeekBy(-30_000L) }
        }
        val bM10 = makeIntroBtn("−10$secUnit <<", textSizeSp = 12f, padH = 6, padV = 8).apply {
            setOnClickListener { introEditorSeekBy(-10_000L) }
        }
        val bM5 = makeIntroBtn("−5$secUnit <", textSizeSp = 12f, padH = 6, padV = 8).apply {
            setOnClickListener { introEditorSeekBy(-5_000L) }
        }
        introNavPlayPauseBtn = makeIntroBtn("⏸ ${getString(R.string.player_btn_pause)}", textSizeSp = 12.5f, padH = 8, padV = 8).apply {
            setOnClickListener {
                val exo = player ?: return@setOnClickListener
                exo.playWhenReady = !exo.playWhenReady
                updateIntroNavPlayPauseLabel(exo.playWhenReady)
            }
        }
        val bP5 = makeIntroBtn("> +5$secUnit", textSizeSp = 12f, padH = 6, padV = 8).apply {
            setOnClickListener { introEditorSeekBy(5_000L) }
        }
        val bP10 = makeIntroBtn(">> +10$secUnit", textSizeSp = 12f, padH = 6, padV = 8).apply {
            setOnClickListener { introEditorSeekBy(10_000L) }
        }
        val bP30 = makeIntroBtn(">>> +30$secUnit", textSizeSp = 12f, padH = 6, padV = 8).apply {
            setOnClickListener { introEditorSeekBy(30_000L) }
        }
        introNavSeekButtons.addAll(listOf(bM30, bM10, bM5, bP5, bP10, bP30))
        val navButtons = listOf(bM30, bM10, bM5, introNavPlayPauseBtn, bP5, bP10, bP30)
        navButtons.forEachIndexed { idx, v ->
            val weight = if (v === introNavPlayPauseBtn) 1.35f else 1f
            navRow.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                if (idx > 0) marginStart = dp(5)
            })
        }
        introEditorPanel.addView(navRow)

        val hDiv2 = View(this).apply { setBackgroundColor(Color.parseColor("#33FFFFFF")) }
        introEditorPanel.addView(hDiv2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
            topMargin = dp(9); bottomMargin = dp(9)
        })

        // Bottom actions: Run Test (primary) | Save | Reset | Close
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnRunTest = makeIntroBtn("▶ ${getString(R.string.player_manual_intro_run_test)}", primary = true, textSizeSp = 13f).apply {
            setOnClickListener { runManualIntroTest() }
        }
        val btnSave = makeIntroBtn(getString(R.string.player_manual_intro_save), textSizeSp = 13f).apply {
            setOnClickListener { saveManualIntroAndClose() }
        }
        val btnReset = makeIntroBtn(getString(R.string.player_manual_intro_reset), textSizeSp = 13f).apply {
            setOnClickListener { resetManualIntro() }
        }
        val btnClose = makeIntroBtn(getString(R.string.common_close), textSizeSp = 13f).apply {
            setOnClickListener { closeIntroEditor(restoreOsd = true) }
        }
        actionsRow.addView(btnRunTest, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f))
        actionsRow.addView(btnSave, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        actionsRow.addView(btnReset, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        actionsRow.addView(btnClose, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        introEditorPanel.addView(actionsRow)

        introEditorRows.add(listOf(introEditorTabIntroBtn, introEditorTabPreviewBtn))
        introEditorRows.add(listOf(btnSetStartNow, btnSetEndNow))
        introEditorRows.add(listOf(btnStartMinus, introStartValTv, btnStartPlus, btnEndMinus, introEndValTv, btnEndPlus))
        introEditorRows.add(navButtons)
        introEditorRows.add(listOf(btnRunTest, btnSave, btnReset, btnClose))

        introEditorOverlay.addView(
            introEditorPanel,
            FrameLayout.LayoutParams(panelW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(16)
            },
        )
        root.addView(introEditorOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun openManualIntroDialog() {
        if (isLive || noHistory) return
        ensureSeriesSkipKey()
        infoPanel.visibility = View.GONE
        drawerOverlay.visibility = View.GONE
        chaptersDrawerOverlay.visibility = View.GONE
        subSettingsOverlay.visibility = View.GONE
        subPreviewTv.visibility = View.GONE
        setOsdVisible(false)
        hideSkipOffer()

        // Pre-fill Intro & Preview/Recap from saved manual ranges, else existing auto segments if present
        val existingIntro = manualSeriesSkipRanges.intro
            ?: mergedSkipSegments.firstOrNull { it.kind == SkipKind.INTRO }?.let { seg ->
                val end = seg.endSec?.toInt() ?: 0
                if (end > seg.startSec.toInt()) ManualIntroRange(seg.startSec.toInt(), end) else null
            }
        val existingPreview = manualSeriesSkipRanges.preview
            ?: mergedSkipSegments.firstOrNull {
                (it.kind == SkipKind.PREVIEW || it.kind == SkipKind.RECAP) && (it.endSec ?: 0.0) > it.startSec
            }?.let { seg ->
                val durSec = (player?.duration?.coerceAtLeast(0L) ?: 0L) / 1000.0
                if (durSec <= 0.0 || seg.startSec < durSec * 0.45) {
                    ManualIntroRange(seg.startSec.toInt(), (seg.endSec ?: 0.0).toInt())
                } else null
            }

        introEditorIsPreviewTab = false
        introDraftIntroStartSec = existingIntro?.startSec ?: 0
        introDraftIntroEndSec = existingIntro?.endSec ?: 0
        introDraftPreviewStartSec = existingPreview?.startSec ?: 0
        introDraftPreviewEndSec = existingPreview?.endSec ?: 0

        // Enable exact seeking while frame-hunting inside the editor
        try { player?.setSeekParameters(SeekParameters.EXACT) } catch (_: Throwable) {}
        val exo = player
        refreshIntroEditorPos(exo?.currentPosition?.coerceAtLeast(0L) ?: 0L, exo?.duration?.coerceAtLeast(0L) ?: 0L)
        updateIntroNavPlayPauseLabel(exo?.playWhenReady == true)
        refreshIntroEditorUi()

        introEditorOverlay.visibility = View.VISIBLE
        val initialTarget = introEditorRows.getOrNull(1)?.firstOrNull() ?: introEditorRows.firstOrNull()?.firstOrNull()
        introEditorPanel.post {
            if (introEditorOverlay.visibility == View.VISIBLE) focusControl(initialTarget)
        }
    }

    private fun closeIntroEditor(restoreOsd: Boolean) {
        stopIntroHoldRepeat()
        try { player?.setSeekParameters(SeekParameters.DEFAULT) } catch (_: Throwable) {}
        if (::introEditorOverlay.isInitialized) {
            introEditorOverlay.visibility = View.GONE
        }
        if (restoreOsd) {
            showOsd(buttonsMode = true, focusTarget = btnIntroSkip)
        }
    }

    private fun persistDraftsForActiveTab(): ManualIntroRange? {
        val activeRange = ManualIntroRange(getActiveDraftStartSec(), getActiveDraftEndSec())
        if (!activeRange.isValid()) {
            pulse(getString(R.string.player_manual_intro_invalid_range))
            return null
        }
        val otherIntro = ManualIntroRange(introDraftIntroStartSec, introDraftIntroEndSec).takeIf { it.isValid() }
        val otherPreview = ManualIntroRange(introDraftPreviewStartSec, introDraftPreviewEndSec).takeIf { it.isValid() }
        val updated = ManualSeriesSkipRanges(
            intro = if (!introEditorIsPreviewTab) activeRange else (otherIntro ?: manualSeriesSkipRanges.intro),
            preview = if (introEditorIsPreviewTab) activeRange else (otherPreview ?: manualSeriesSkipRanges.preview),
        )
        val key = ensureSeriesSkipKey()
        if (updated.intro != null) SkipPrefs.setSkipIntroEnabled(this, true)
        if (updated.preview != null) SkipPrefs.setSkipPreviewEnabled(this, true)
        manualSeriesSkipRanges = updated
        SkipPrefs.setSeriesSkipRanges(this, key, updated)
        recomputeMergedSkipSegments()
        updateIntroSkipButtonState()
        return activeRange
    }

    private fun saveManualIntroAndClose() {
        val saved = persistDraftsForActiveTab() ?: return
        pulse(
            getString(
                R.string.player_manual_intro_saved,
                activeTabDisplayName(),
                formatSecMmSs(saved.startSec),
                formatSecMmSs(saved.endSec),
            ),
        )
        closeIntroEditor(restoreOsd = true)
    }

    private fun resetManualIntro() {
        val key = ensureSeriesSkipKey()
        val tabName = activeTabDisplayName()
        if (introEditorIsPreviewTab) {
            introDraftPreviewStartSec = 0
            introDraftPreviewEndSec = 0
            manualSeriesSkipRanges = manualSeriesSkipRanges.copy(preview = null)
        } else {
            introDraftIntroStartSec = 0
            introDraftIntroEndSec = 0
            manualSeriesSkipRanges = manualSeriesSkipRanges.copy(intro = null)
        }
        SkipPrefs.setSeriesSkipRanges(this, key, manualSeriesSkipRanges)
        recomputeMergedSkipSegments()
        updateIntroSkipButtonState()
        refreshIntroEditorUi()
        pulse(getString(R.string.player_manual_intro_cleared, tabName))
    }

    private fun runManualIntroTest() {
        val activeRange = persistDraftsForActiveTab() ?: return
        val tabName = activeTabDisplayName()

        closeIntroEditor(restoreOsd = false)
        setOsdVisible(false)

        // Reset skip suppression specifically for this test run so the skip button is guaranteed to demonstrate itself
        openingAutoSkipExecutedInEpisode = false
        openingAutoSkipSuppressedByRewind = false
        previewTestOverride = introEditorIsPreviewTab
        val it = handledOrDismissedSkipKeys.keys.iterator()
        while (it.hasNext()) {
            if (it.next().startsWith("win:")) it.remove()
        }
        hideSkipOffer()

        val testStartSec = (activeRange.startSec - 25).coerceAtLeast(0)
        val exo = player
        if (exo != null) {
            exo.seekTo(testStartSec * 1000L)
            exo.playWhenReady = true
        }
        updateProgressAndStats()
        pulse(
            getString(
                R.string.player_manual_intro_test_started,
                tabName,
                formatSecMmSs(testStartSec),
                formatSecMmSs(activeRange.startSec),
                formatSecMmSs(activeRange.endSec),
            ),
        )
    }

    private fun loadChaptersAndSkipSegments() {
        if (isLive || noHistory || streamUrl.isBlank()) {
            resetChaptersAndSkipState()
            return
        }
        val targetUrl = streamUrl
        if (loadedMetaUrl == targetUrl && segmentsLoadJob != null) return
        loadedMetaUrl = targetUrl
        segmentsLoadJob?.cancel()

        val headersMap = mutableMapOf<String, String>()
        try {
            val hObj = JSONObject(headersJson)
            val it = hObj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = hObj.optString(k, "")
                if (v.isNotEmpty()) headersMap[k] = v
            }
        } catch (_: Throwable) {}

        val itemObj = try { JSONObject(itemJson) } catch (_: Throwable) { JSONObject() }
        val imdbId = itemObj.optString("imdbId", "").ifBlank { itemObj.optString("imdb_id", "") }.trim()
        val origTitle = itemObj.optString("origTitle", "").ifBlank { itemObj.optString("originalTitle", "") }.trim()
        val seriesTitle = itemObj.optString("seriesTitle", "").trim()
        val rawTitle = seriesTitle.ifBlank { title.ifBlank { itemObj.optString("name", "") } }
        val yearStr = itemObj.optString("year", "").trim()
        val yearInt = Regex("""\d{4}""").find(yearStr)?.value?.toIntOrNull()
        val kindStr = itemObj.optString("kind", "").lowercase(Locale.ROOT)
        val catKindStr = itemObj.optString("catalogKind", "").lowercase(Locale.ROOT)
        val genreStr = itemObj.optString("genre", "").lowercase(Locale.ROOT)
        val srcLower = sourceName.lowercase(Locale.ROOT)
        val isAnime = kindStr.contains("anime") ||
            catKindStr.contains("anime") ||
            genreStr.contains("аниме") ||
            genreStr.contains("anime") ||
            srcLower.contains("anime") ||
            srcLower.contains("anilibria")
        val parsedEp = SkipSegmentsEngine.parseEpisodeFromTitle(title, queueItems.size)
            ?: SkipSegmentsEngine.parseEpisodeFromTitle(itemObj.optString("name", ""), queueItems.size)
        val season = parsedEp?.season ?: itemObj.optInt("season", 0)
        val episode = parsedEp?.episode ?: itemObj.optInt("episode", 0)
        currentSeasonNum = season
        currentEpisodeNum = episode
        val isSeries = (season > 0 && episode > 0) ||
            queueItems.size > 1 ||
            kindStr.contains("series") ||
            catKindStr.contains("series") ||
            isAnime

        currentSeriesSkipKey = resolveSeriesSkipKey(itemObj, imdbId)
        tracksRestoredForEpisode = false
        lastSavedAudioPref = null
        lastSavedSubPref = null
        if (preloadedTrackPrefKey != currentSeriesSkipKey) {
            manualSeriesSkipRanges = SkipPrefs.getSeriesSkipRanges(this, currentSeriesSkipKey)
        }
        updateIntroSkipButtonState()
        recomputeMergedSkipSegments()

        segmentsLoadJob = scope.launch {
            // Child 1: MKV Chapters over HTTP Range.
            // For torrent streams, defer until Player.STATE_READY so initial piece bandwidth goes 100% to ExoPlayer.
            if (!isTorrent) {
                launch {
                    val chapters = withContext(Dispatchers.IO) {
                        MkvChaptersParser.fetchMkvChapters(okHttpClient, targetUrl, headersMap)
                    }
                    if (streamUrl != targetUrl) return@launch
                    if (chapters.isEmpty()) {
                        mkvProbeFinishedEmpty = true
                        if (player?.playbackState == Player.STATE_READY && !mkvRetryAfterReadyDone) {
                            mkvRetryAfterReadyDone = true
                            retryMkvChaptersAfterReady()
                        }
                        return@launch
                    }
                    applyLoadedMkvChapters(chapters)
                }
            }

            // Child 2: Remote skip DBs (TheIntroDB v3/v2 + IntroDB + SkipDB + AniSkip in parallel)
            launch {
                val durSec = (player?.duration?.coerceAtLeast(0L) ?: 0L) / 1000.0
                val remote = SkipSegmentsEngine.fetchRemoteSkipSegments(
                    httpClient = okHttpClient,
                    imdbId = imdbId,
                    title = rawTitle,
                    origTitle = origTitle,
                    year = yearInt,
                    season = season,
                    episode = episode,
                    isSeries = isSeries,
                    isAnime = isAnime,
                    durationSec = durSec,
                )
                if (streamUrl != targetUrl) return@launch
                remoteSkipSegments = remote
                recomputeMergedSkipSegments()
                try {
                    android.util.Log.i("SmartSkip", "remote segments=${remote.size} imdb=$imdbId anime=$isAnime S${season}E${episode} manual=$manualSeriesSkipRanges -> $remote")
                } catch (_: Throwable) {}
            }
        }
    }

    private fun applyLoadedMkvChapters(chapters: List<MkvChapterInfo>) {
        mkvChapters = chapters
        val durMs = player?.duration?.coerceAtLeast(0L) ?: 0L
        val durSec = durMs / 1000.0
        mkvSkipSegments = SkipSegmentsEngine.extractSkipSegmentsFromChapters(chapters, durSec)
        recomputeMergedSkipSegments()
        try {
            val chSummary = chapters.joinToString { "${it.startSec.toInt()}..${it.endSec?.toInt() ?: -1}:'${it.title}'" }
            android.util.Log.i("SmartSkip", "mkv chapters=[$chSummary] -> mkvSegs=$mkvSkipSegments merged=$mergedSkipSegments")
        } catch (_: Throwable) {}
        updateChapterUi(player?.currentPosition?.coerceAtLeast(0L) ?: 0L, durMs)
    }

    private fun retryMkvChaptersAfterReady() {
        val targetUrl = streamUrl
        if (targetUrl.isBlank() || isLive || noHistory) return
        val headersMap = mutableMapOf<String, String>()
        try {
            val hObj = JSONObject(headersJson)
            val it = hObj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = hObj.optString(k, "")
                if (v.isNotEmpty()) headersMap[k] = v
            }
        } catch (_: Throwable) {}
        scope.launch {
            kotlinx.coroutines.delay(if (isTorrent) 500L else 1500L)
            if (streamUrl != targetUrl || mkvChapters.isNotEmpty()) return@launch
            val chapters = withContext(Dispatchers.IO) {
                MkvChaptersParser.fetchMkvChapters(okHttpClient, targetUrl, headersMap)
            }
            if (streamUrl != targetUrl || chapters.isEmpty()) return@launch
            applyLoadedMkvChapters(chapters)
        }
    }

    private fun findActiveChapterIndex(posSec: Double): Int {
        if (mkvChapters.isEmpty()) return -1
        var activeIdx = 0
        for (i in mkvChapters.indices) {
            if (mkvChapters[i].startSec <= posSec + 0.5) {
                activeIdx = i
            } else {
                break
            }
        }
        return activeIdx
    }

    private fun updateChapterUi(posMs: Long, durMs: Long) {
        if (mkvChapters.size < 2 || isLive || durMs <= 0L) {
            btnChapters.visibility = View.GONE
            chapterPillTv.visibility = View.GONE
            chapterTicksContainer.visibility = View.GONE
            return
        }
        btnChapters.visibility = View.VISIBLE
        val durSec = durMs / 1000.0
        val posSec = posMs / 1000.0
        val activeIdx = findActiveChapterIndex(posSec)
        if (activeIdx in mkvChapters.indices) {
            val ch = mkvChapters[activeIdx]
            val chTitle = ch.title.ifBlank { getString(R.string.player_chapter_num, activeIdx + 1) }
            chapterPillTv.text = "${activeIdx + 1}/${mkvChapters.size} · $chTitle"
            chapterPillTv.visibility = View.VISIBLE
        }

        val trackW = seekTrack.width
        if (trackW > 0) {
            if (trackW != lastChapterTicksTrackW || durMs != lastChapterTicksDurMs || mkvChapters.size != lastChapterTicksCount) {
                lastChapterTicksTrackW = trackW
                lastChapterTicksDurMs = durMs
                lastChapterTicksCount = mkvChapters.size
                chapterTicksContainer.removeAllViews()
                val tickW = dp(2).coerceAtLeast(2)
                for (ch in mkvChapters) {
                    if (ch.startSec <= 1.0 || ch.startSec >= durSec - 1.0) continue
                    val x = ((ch.startSec / durSec) * trackW.toDouble()).toInt()
                    val tick = View(this).apply {
                        setBackgroundColor(Color.parseColor("#B3FFFFFF"))
                        translationX = (x - tickW / 2).coerceIn(0, (trackW - tickW).coerceAtLeast(0)).toFloat()
                    }
                    chapterTicksContainer.addView(tick, FrameLayout.LayoutParams(tickW, ViewGroup.LayoutParams.MATCH_PARENT))
                }
            }
            chapterTicksContainer.visibility = if (chapterTicksContainer.childCount > 0) View.VISIBLE else View.GONE
        }
    }

    private fun openChaptersDrawer() {
        if (mkvChapters.size < 2 || isLive) return
        if (chaptersDrawerOverlay.visibility == View.VISIBLE) {
            closeChaptersDrawer(keepOsd = true)
            return
        }
        infoPanel.visibility = View.GONE
        drawerOverlay.visibility = View.GONE
        subSettingsOverlay.visibility = View.GONE
        subPreviewTv.visibility = View.GONE
        handler.removeCallbacks(hideOsdRunnable)

        val t = ThemeEngine.tokens
        val curSec = (player?.currentPosition?.coerceAtLeast(0L) ?: 0L) / 1000.0
        val activeIdx = findActiveChapterIndex(curSec)
        chaptersDrawerTitleTv.text = getString(R.string.player_chapters_title, mkvChapters.size)
        chaptersDrawerList.removeAllViews()

        var activeRowView: View? = null
        mkvChapters.forEachIndexed { idx, ch ->
            val isCur = idx == activeIdx
            val chTitle = ch.title.ifBlank { getString(R.string.player_chapter_num, idx + 1) }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                isSelected = isCur
                background = ThemeEngine.buttonSelector(this@PlayerActivity, primary = false)
                setPadding(dp(10), dp(10), dp(12), dp(10))
                setOnClickListener {
                    val prevPosMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                    val targetMs = (ch.startSec * 1000.0).toLong().coerceAtLeast(0L)
                    onUserSeek(prevPosMs, targetMs)
                    player?.seekTo(targetMs)
                    val durMs = player?.duration?.coerceAtLeast(0L) ?: 0L
                    updateChapterUi(targetMs, durMs)
                    closeChaptersDrawer(keepOsd = true)
                    updateProgressAndStats()
                    pulse(chTitle)
                }
            }
            val accentBar = View(this).apply {
                background = GradientDrawable().apply {
                    setColor(if (isCur) t.accent else Color.TRANSPARENT)
                    cornerRadius = dp(2).toFloat()
                }
            }
            val titleChTv = TextView(this).apply {
                text = chTitle
                setTextColor(if (isCur) Color.WHITE else t.text)
                typeface = ThemeEngine.typeface(bold = isCur)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val timeChTv = TextView(this).apply {
                text = formatMs((ch.startSec * 1000.0).toLong())
                setTextColor(if (isCur) t.accent else t.text3)
                typeface = ThemeEngine.typeface(bold = isCur)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(10), 0, 0, 0)
            }
            row.addView(accentBar, LinearLayout.LayoutParams(dp(3), dp(22)).apply { marginEnd = dp(8) })
            row.addView(titleChTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(timeChTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            chaptersDrawerList.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                },
            )
            if (isCur) activeRowView = row
        }

        chaptersDrawerOverlay.visibility = View.VISIBLE
        val targetRow = activeRowView ?: FocusTrapDialog.collectFocusables(chaptersDrawerList).firstOrNull()
        chaptersDrawerScroll.post {
            if (chaptersDrawerOverlay.visibility != View.VISIBLE || targetRow == null) return@post
            focusControl(targetRow)
            scrollChapterRowIntoView(targetRow, center = true)
        }
    }

    private fun scrollChapterRowIntoView(row: View, center: Boolean = false) {
        val scrollH = chaptersDrawerScroll.height
        if (scrollH <= 0) return
        val top = row.top
        val bottom = row.bottom
        if (center) {
            val targetY = (top - (scrollH - row.height) / 2).coerceAtLeast(0)
            chaptersDrawerScroll.scrollTo(0, targetY)
        } else {
            val curY = chaptersDrawerScroll.scrollY
            if (top < curY + dp(8)) {
                chaptersDrawerScroll.smoothScrollTo(0, (top - dp(8)).coerceAtLeast(0))
            } else if (bottom > curY + scrollH - dp(8)) {
                chaptersDrawerScroll.smoothScrollTo(0, (bottom - scrollH + dp(8)).coerceAtLeast(0))
            }
        }
    }

    private fun closeChaptersDrawer(keepOsd: Boolean = true) {
        chaptersDrawerOverlay.visibility = View.GONE
        if (keepOsd) {
            val target = if (btnChapters.visibility == View.VISIBLE) btnChapters else btnPlayPause
            showOsd(buttonsMode = true, focusTarget = target)
        } else {
            resetOsdAutoHide()
        }
    }

    private fun hasAnyOverlayBlockingSkip(): Boolean =
        errorCard.visibility == View.VISIBLE ||
            subSettingsOverlay.visibility == View.VISIBLE ||
            (::introEditorOverlay.isInitialized && introEditorOverlay.visibility == View.VISIBLE) ||
            chaptersDrawerOverlay.visibility == View.VISIBLE ||
            drawerOverlay.visibility == View.VISIBLE ||
            infoPanel.visibility == View.VISIBLE ||
            activeDialogCount > 0

    private fun updateSkipCardPosition() {
        val lp = skipOverlayCard.layoutParams as? FrameLayout.LayoutParams ?: return
        val desiredBottom = if (osdVisible) dp(156) else dp(28)
        if (lp.bottomMargin != desiredBottom) {
            lp.bottomMargin = desiredBottom
            skipOverlayCard.layoutParams = lp
        }
    }

    private fun evaluateSkipAndNextOffer(posMs: Long, durMs: Long) {
        if (isLive || noHistory || durMs <= 0L) {
            if (activeSkipOffer != null) hideSkipOffer()
            return
        }
        val posSec = posMs / 1000.0
        val durSec = durMs / 1000.0

        val skipPreview = SkipPrefs.isSkipPreviewEnabled(this)
        val creditsTrigger = SkipSegmentsEngine.resolveCreditsTriggerSec(mergedSkipSegments, durSec, skipPreview)
        if (nextEpisodeDismissed && posSec < creditsTrigger - 15.0) {
            nextEpisodeDismissed = false
        }

        // Validate currently visible offer — reset if user sought outside its window
        val cur = activeSkipOffer
        if (cur != null) {
            val outOfWindow = if (cur.isNextEpisode) {
                posSec < cur.windowStartSec - 2.0
            } else {
                posSec < cur.windowStartSec - 2.0 || posSec >= cur.windowEndSec - 0.5
            }
            if (outOfWindow) {
                hideSkipOffer()
            } else {
                return
            }
        }

        if (hasAnyOverlayBlockingSkip()) return

        val skipIntro = SkipPrefs.isSkipIntroEnabled(this)
        val countdownSec = SkipPrefs.getSkipCountdownSec(this)
        val minIntroSec = SkipPrefs.getSkipMinIntroSec(this)

        // Priority 1: Next Episode card (takes precedence near credits)
        if (queueItems.size > 1 && !nextEpisodeDismissed && durSec > 60.0 && posSec >= creditsTrigger && posSec < durSec - 1.0) {
            val nextIdx = getCachedSmartNextIndex()
            if (nextIdx != null && nextIdx != queueIndex) {
                val nextKey = "next:$nextIdx"
                if (!handledOrDismissedSkipKeys.containsKey(nextKey)) {
                    val nextName = queueItems.getOrNull(nextIdx)?.optString("name").orEmpty()
                    showSkipOffer(
                        ActiveSkipOffer(
                            key = nextKey,
                            title = getString(R.string.player_next_episode),
                            subtitle = nextName,
                            isNextEpisode = true,
                            windowStartSec = creditsTrigger,
                            windowEndSec = durSec,
                            targetNextIdx = nextIdx,
                        ),
                        countdownSec = countdownSec,
                    )
                    return
                }
            }
        }

        // Priority 2: Opening Skip Windows (intro / recap / preview / recap_intro)
        // Never re-trigger opening auto-skip in the same episode after the user manually rewound.
        if (openingAutoSkipSuppressedByRewind) return
        val effectiveSkipPreview = if (previewTestOverride) {
            true
        } else {
            SkipSegmentsEngine.resolveEffectivePreviewEnabled(
                skipPreviewEnabled = skipPreview,
                season = currentSeasonNum,
                episode = currentEpisodeNum,
            )
        }
        val openingCountdownSec = SkipSegmentsEngine.resolveOpeningCountdownSec(
            baseCountdownSec = countdownSec,
            season = currentSeasonNum,
            episode = currentEpisodeNum,
            seasonPremiere3xEnabled = SkipPrefs.isSeasonPremiere3xEnabled(this),
        )
        val manualMin = listOfNotNull(
            manualSeriesSkipRanges.intro?.lengthSec?.coerceAtLeast(5),
            manualSeriesSkipRanges.preview?.lengthSec?.coerceAtLeast(5),
        ).minOrNull()
        val effectiveMinIntroSec = if (manualMin != null) minOf(minIntroSec, manualMin) else minIntroSec
        val windows = SkipSegmentsEngine.resolveSkipWindows(
            segments = mergedSkipSegments,
            durationSec = durSec,
            skipIntroEnabled = skipIntro,
            skipPreviewEnabled = effectiveSkipPreview,
            minDurationSec = effectiveMinIntroSec,
        )
        for (w in windows) {
            if (posSec >= w.startSec && posSec < w.endSec - 3.0) {
                val winKey = "win:${w.kind.name}:${w.startSec.toInt()}"
                if (handledOrDismissedSkipKeys.containsKey(winKey)) continue
                val label = when (w.kind) {
                    SkipWindowKind.INTRO -> getString(R.string.player_skip_intro)
                    SkipWindowKind.RECAP -> getString(R.string.player_skip_recap)
                    SkipWindowKind.PREVIEW -> getString(R.string.player_skip_preview)
                    SkipWindowKind.RECAP_INTRO -> getString(R.string.player_skip_recap_intro)
                }
                showSkipOffer(
                    ActiveSkipOffer(
                        key = winKey,
                        title = label,
                        subtitle = "",
                        isNextEpisode = false,
                        windowStartSec = w.startSec,
                        windowEndSec = w.endSec,
                    ),
                    countdownSec = openingCountdownSec,
                )
                return
            }
        }
    }

    private fun showSkipOffer(offer: ActiveSkipOffer, countdownSec: Int) {
        val clampedCountdown = countdownSec.coerceIn(3, 60)
        activeSkipOffer = offer
        skipTotalMs = (clampedCountdown * 1000L)
        skipElapsedMs = 0L
        skipLastTickRealMs = android.os.SystemClock.elapsedRealtime()

        skipTitleTv.text = offer.title
        skipTimerTv.text = "$clampedCountdown ${getString(R.string.sub_sec)}"
        if (offer.subtitle.isNotBlank()) {
            skipSubtitleTv.text = offer.subtitle
            skipSubtitleTv.visibility = View.VISIBLE
        } else {
            skipSubtitleTv.visibility = View.GONE
        }
        skipCancelFill.layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
        updateSkipCardPosition()
        skipOverlayCard.visibility = View.VISIBLE
        skipCancelBtn.post {
            if (skipOverlayCard.visibility == View.VISIBLE && !hasAnyOverlayBlockingSkip()) {
                focusControl(skipCancelBtn)
            }
        }
        handler.removeCallbacks(skipTickRunnable)
        handler.postDelayed(skipTickRunnable, 100L)
    }

    private fun hideSkipOffer() {
        handler.removeCallbacks(skipTickRunnable)
        val wasVisible = skipOverlayCard.visibility == View.VISIBLE
        if (activeSkipOffer?.isNextEpisode == false) previewTestOverride = false
        activeSkipOffer = null
        skipOverlayCard.visibility = View.GONE
        if (wasVisible && osdVisible && osdButtonsMode && !hasAnyOverlayBlockingSkip()) {
            focusControl(btnPlayPause)
        }
    }

    private fun cancelActiveSkipOffer() {
        val offer = activeSkipOffer
        if (offer != null) {
            handledOrDismissedSkipKeys[offer.key] = offer.windowStartSec
            if (offer.isNextEpisode) {
                nextEpisodeDismissed = true
            }
        }
        hideSkipOffer()
    }

    private fun tickSkipOffer() {
        val offer = activeSkipOffer ?: return
        if (skipOverlayCard.visibility != View.VISIBLE) return
        val now = android.os.SystemClock.elapsedRealtime()
        val dt = (now - skipLastTickRealMs).coerceIn(0L, 250L)
        skipLastTickRealMs = now

        val exo = player
        val frozen = exo == null ||
            !exo.isPlaying ||
            exo.playbackState == Player.STATE_BUFFERING ||
            hasAnyOverlayBlockingSkip()

        if (!frozen) {
            skipElapsedMs = (skipElapsedMs + dt).coerceAtMost(skipTotalMs)
        }

        val btnW = skipCancelBtn.width
        if (btnW > 0) {
            val frac = (skipElapsedMs.toFloat() / skipTotalMs.toFloat()).coerceIn(0f, 1f)
            val fillW = (btnW * frac).toInt().coerceIn(0, btnW)
            val lp = skipCancelFill.layoutParams
            if (lp.width != fillW) {
                lp.width = fillW
                skipCancelFill.layoutParams = lp
            }
        }
        val remSec = ceil((skipTotalMs - skipElapsedMs) / 1000.0).toInt().coerceAtLeast(0)
        skipTimerTv.text = "$remSec ${getString(R.string.sub_sec)}"

        if (skipElapsedMs >= skipTotalMs) {
            handledOrDismissedSkipKeys[offer.key] = offer.windowStartSec
            if (!offer.isNextEpisode) {
                openingAutoSkipExecutedInEpisode = true
            }
            hideSkipOffer()
            if (offer.isNextEpisode) {
                if (offer.targetNextIdx in queueItems.indices && offer.targetNextIdx != queueIndex) {
                    switchQueue(offer.targetNextIdx - queueIndex)
                }
            } else {
                val targetMs = (offer.windowEndSec * 1000.0).toLong().coerceAtLeast(0L)
                player?.seekTo(targetMs)
                updateChapterUi(targetMs, player?.duration?.coerceAtLeast(0L) ?: 0L)
                updateProgressAndStats()
                pulse(offer.title)
            }
            return
        }

        handler.postDelayed(skipTickRunnable, 100L)
    }

    private fun updateProgressAndStats() {
        val exo = player ?: return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)
        if (isLive) {
            timeCurTv.text = "● ${getString(R.string.player_live)}"
            timeDurTv.text = ""
        } else {
            timeCurTv.text = formatMs(pos)
            timeDurTv.text = if (dur > 0L) formatMs(dur) else "--:--"
        }

        val w = seekTrack.width
        if (w > 0 && dur > 0L) {
            val frac = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            val fillW = (w * frac).toInt()
            seekFill.layoutParams = FrameLayout.LayoutParams(fillW, dp(6), Gravity.CENTER_VERTICAL)
            seekKnob.translationX = (fillW - dp(7)).coerceAtLeast(0).toFloat()
            seekKnob.visibility = View.VISIBLE
        } else {
            seekKnob.visibility = View.GONE
        }

        updateChapterUi(pos, dur)
        if (::introEditorOverlay.isInitialized && introEditorOverlay.visibility == View.VISIBLE) {
            refreshIntroEditorPos(pos, dur)
        }
        evaluateSkipAndNextOffer(pos, dur)

        if (System.currentTimeMillis() - lastSavedAtMs > 10_000L && pos > 5_000L && !isLive && !noHistory) {
            saveProgress()
        }

        if (isTorrent || infoPanel.visibility == View.VISIBLE) {
            scope.launch {
                var st: JSONObject? = null
                if (isTorrent) {
                    val payload = if (torrentHash.isNotEmpty()) JSONObject().put("infoHash", torrentHash) else JSONObject()
                    val arr = CoreBridge.optDataArray(CoreBridge.call("torrent.status", payload))
                    st = arr.optJSONObject(0)
                    lastTorrentStat = st
                    if (st != null && streamStatCard.visibility == View.VISIBLE) {
                        val spdBps = st.optLong("downloadSpeedBps", 0L)
                        val peers = st.optInt("peersConnected", 0)
                        val seeds = st.optInt("seeds", 0)
                        val cacheBytes = st.optLong("cacheUsedBytes", 0L)
                        val capBytes = st.optLong("cacheCapBytes", 0L).coerceAtLeast(1L)
                        val pct = ((cacheBytes.toDouble() / capBytes.toDouble()) * 100.0).toInt().coerceIn(0, 100)
                        val mb = getString(R.string.player_info_mb)
                        val loadedStr = String.format(Locale.US, "%.1f %s", cacheBytes / (1024.0 * 1024.0), mb)
                        val totalStr = String.format(Locale.US, "%.1f %s", capBytes / (1024.0 * 1024.0), mb)
                        val spdStr = formatSpeedUnit(spdBps)
                        val torName = st.optString("name", "").ifBlank { title }

                        streamStatTitleTv.text = getString(R.string.player_torrent_buffering)
                        streamStatNameTv.text = torName
                        streamStatBarTrack.visibility = View.VISIBLE
                        val tw = streamStatBarTrack.width
                        if (tw > 0) {
                            streamStatBarFill.layoutParams = FrameLayout.LayoutParams(
                                ((tw * pct) / 100).coerceAtLeast(0),
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        } else {
                            streamStatBarTrack.post {
                                val pw = streamStatBarTrack.width
                                if (pw > 0) {
                                    streamStatBarFill.layoutParams = FrameLayout.LayoutParams(
                                        ((pw * pct) / 100).coerceAtLeast(0),
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    )
                                }
                            }
                        }
                        streamStatDetailTv.text = getString(R.string.player_torrent_loaded, loadedStr, totalStr, pct) +
                            " · " + getString(R.string.player_torrent_speed, spdStr)
                        streamStatDetailTv.visibility = View.VISIBLE
                        streamStatPeersTv.text = getString(R.string.player_torrent_peers, peers, seeds)
                        streamStatPeersTv.visibility = View.VISIBLE
                    }
                }
                if (infoPanel.visibility == View.VISIBLE) refreshInfoPanel(st ?: lastTorrentStat)
            }
        }
    }

    private fun pulse(msg: String) {
        pulseTv.text = msg
        pulseTv.visibility = View.VISIBLE
        handler.removeCallbacks(hidePulseRunnable)
        handler.postDelayed(hidePulseRunnable, 700L)
    }

    private fun saveProgress() {
        val exo = player ?: return
        if (isLive || noHistory) return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)
        // Below 5 s is never a resume point; saving it (even on pause/destroy) would erase an earlier one.
        if (pos < 5_000L) return
        lastSavedAtMs = System.currentTimeMillis()
        try {
            val itemObj = JSONObject(itemJson)
            if (itemObj.length() == 0) itemObj.put("id", streamUrl).put("name", title).put("url", streamUrl).put("kind", "movie")
            val payload = JSONObject()
                .put("item", itemObj)
                .put("positionMs", pos)
                .put("durationMs", dur)
            val cUrl = itemObj.optString("cardUrl", "")
            val pUrl = itemObj.optString("pageUrl", "")
            val tUrl = itemObj.optString("torrentUrl", "")
            if (cUrl.isNotEmpty()) payload.put("cardUrl", cUrl)
            if (pUrl.isNotEmpty()) payload.put("pageUrl", pUrl)
            if (tUrl.isNotEmpty()) payload.put("torrentUrl", tUrl)
            CoreBridge.callSync("history.save", payload)

            // Record per-series episode progress for multi-episode queues AND single-file series episodes
            val parsedEpForSave = SkipSegmentsEngine.parseEpisodeFromTitle(title, queueItems.size)
                ?: SkipSegmentsEngine.parseEpisodeFromTitle(itemObj.optString("name", ""), queueItems.size)
            val rawCardId = itemObj.optString("cardId", "").trim()
            val cleanCardId = rawCardId.removePrefix("novinki:card:").removePrefix("card:novinki:").removePrefix("novinki:")
            val isSeriesSave = queueItems.size > 1 ||
                parsedEpForSave != null ||
                cleanCardId.startsWith("series:", ignoreCase = true) ||
                itemObj.optString("catalogKind", "").contains("series", ignoreCase = true) ||
                itemObj.optString("kind", "").contains("series", ignoreCase = true)
            if (isSeriesSave && pos >= 10_000L) {
                val seriesTitle = itemObj.optString("seriesTitle", "").ifBlank { cleanReleaseTitle(title).ifBlank { stripEpisodeSuffix(title).ifBlank { title } } }
                val sKey = if (cleanCardId.isNotEmpty()) "card:$cleanCardId" else normalizeSeriesKey(seriesTitle).ifBlank { itemObj.optString("id", streamUrl) }
                val seasonNum = parsedEpForSave?.season ?: itemObj.optInt("season", 0)
                val episodeNum = parsedEpForSave?.episode ?: if (queueItems.size > 1) queueIndex + 1 else itemObj.optInt("episode", 0)
                val epTag = when {
                    seasonNum > 0 && episodeNum > 0 -> "s${seasonNum}e${episodeNum}"
                    episodeNum > 0 -> "e${episodeNum}"
                    else -> extractEpisodeTag(title).lowercase(Locale.US).ifBlank { itemObj.optString("id", "").ifBlank { title } }
                }
                val spPayload = JSONObject()
                    .put("seriesKey", sKey)
                    .put("cardId", cleanCardId)
                    .put("title", seriesTitle)
                    .put("episodeTag", epTag)
                    .put("season", seasonNum)
                    .put("episode", episodeNum)
                    .put("totalEpisodes", if (queueItems.size > 1) queueItems.size else 0)
                val kpId = itemObj.optString("kpId", "").trim()
                val imdbId = itemObj.optString("imdbId", "").ifBlank { itemObj.optString("imdb_id", "") }.trim()
                val logo = itemObj.optString("logo", "").ifBlank { itemObj.optString("poster", "") }.trim()
                if (kpId.isNotEmpty()) spPayload.put("kpId", kpId)
                if (imdbId.isNotEmpty()) spPayload.put("imdbId", imdbId)
                if (tUrl.isNotEmpty()) spPayload.put("btih", tUrl)
                if (logo.isNotEmpty()) spPayload.put("logo", logo)
                CoreBridge.callSync("history.saveSeriesProgress", spPayload)
            }
        } catch (_: Throwable) {}
    }

    private fun togglePause() {
        val exo = player ?: return
        exo.playWhenReady = !exo.playWhenReady
        pulse(getString(if (exo.playWhenReady) R.string.player_btn_play else R.string.player_btn_pause))
    }

    private fun resetOsdAutoHide() {
        handler.removeCallbacks(hideOsdRunnable)
        if (osdVisible && player?.playWhenReady != false && chaptersDrawerOverlay.visibility != View.VISIBLE) {
            handler.postDelayed(hideOsdRunnable, 6500L)
        }
    }

    private fun updateSeekWrapHighlight(focused: Boolean) {
        seekWrap.background = if (focused) {
            GradientDrawable().apply {
                setColor(ThemeEngine.blendAlpha(ThemeEngine.tokens.accent, 0.14f))
                setStroke(dp(2).coerceAtLeast(2), ThemeEngine.tokens.accent)
                cornerRadius = dp(8).toFloat()
            }
        } else null
    }

    private fun setOsdVisible(show: Boolean, buttonsMode: Boolean = false, focusTarget: View? = null) {
        osdVisible = show
        osdButtonsMode = show && buttonsMode
        topOverlay.visibility = if (show) View.VISIBLE else View.GONE
        bottomOverlay.visibility = if (show) View.VISIBLE else View.GONE
        buttonsRow.alpha = if (osdButtonsMode) 1f else 0.9f
        seekHintTv.visibility = if (show && !osdButtonsMode) View.VISIBLE else View.GONE
        updateSeekWrapHighlight(show && !osdButtonsMode)
        updateSkipCardPosition()
        handler.removeCallbacks(hideOsdRunnable)
        if (show) {
            seekWrap.post { updateProgressAndStats() }
            if (osdButtonsMode) {
                topOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                bottomOverlay.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                val targetBtn = focusTarget?.takeIf { it.visibility == View.VISIBLE } ?: btnPlayPause
                if (skipOverlayCard.visibility == View.VISIBLE && !hasAnyOverlayBlockingSkip()) {
                    focusControl(skipCancelBtn)
                } else {
                    focusControl(targetBtn)
                }
                btnScroll.post {
                    val rect = android.graphics.Rect(0, 0, targetBtn.width, targetBtn.height)
                    buttonsRow.offsetDescendantRectToMyCoords(targetBtn, rect)
                    val visLeft = btnScroll.scrollX
                    val visRight = visLeft + btnScroll.width
                    if (rect.left < visLeft) {
                        btnScroll.smoothScrollTo((rect.left - dp(12)).coerceAtLeast(0), 0)
                    } else if (rect.right > visRight) {
                        btnScroll.smoothScrollTo((rect.right - btnScroll.width + dp(12)).coerceAtLeast(0), 0)
                    }
                }
            } else {
                // Prevent Android from auto-focusing closeTopBtn when OSD transitions GONE -> VISIBLE
                topOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                bottomOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                if (skipOverlayCard.visibility == View.VISIBLE && !hasAnyOverlayBlockingSkip()) {
                    focusControl(skipCancelBtn)
                } else {
                    currentFocus?.clearFocus()
                }
            }
            if (player?.playWhenReady != false && chaptersDrawerOverlay.visibility != View.VISIBLE) {
                handler.postDelayed(hideOsdRunnable, 6500L)
            }
        } else {
            topOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            bottomOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            if (skipOverlayCard.visibility == View.VISIBLE && !hasAnyOverlayBlockingSkip()) {
                focusControl(skipCancelBtn)
            } else {
                currentFocus?.clearFocus()
            }
        }
    }

    private fun showOsd(buttonsMode: Boolean = false, focusTarget: View? = null) = setOsdVisible(true, buttonsMode, focusTarget)

    private fun seekBy(deltaMs: Long, label: String) {
        val exo = player ?: return
        if (!exo.isCurrentMediaItemSeekable) return
        val prevPos = exo.currentPosition.coerceAtLeast(0L)
        val maxDur = exo.duration.coerceAtLeast(0L)
        val target = if (maxDur > 0L) (prevPos + deltaMs).coerceIn(0L, maxDur) else (prevPos + deltaMs).coerceAtLeast(0L)
        onUserSeek(prevPos, target, explicitBackward = deltaMs < 0L)
        exo.seekTo(target)
        pulse(label)
        updateChapterUi(target, maxDur)
        updateProgressAndStats()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val isUp = event.action == KeyEvent.ACTION_UP

        // 1) Focus-trapped error card
        if (errorCard.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (isDown) finish()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            ) {
                if (isDown) {
                    val list = FocusTrapDialog.collectFocusables(errorCard)
                    if (list.isNotEmpty()) {
                        val idx = list.indexOf(currentFocus)
                        val fwd = keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                        val next = if (idx < 0) 0 else if (fwd) (idx + 1).coerceAtMost(list.lastIndex) else (idx - 1).coerceAtLeast(0)
                        focusControl(list[next])
                    }
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (isDown) {
                    val list = FocusTrapDialog.collectFocusables(errorCard)
                    val cur = currentFocus
                    if (cur != null && list.contains(cur)) {
                        cur.performClick()
                    } else {
                        list.firstOrNull()?.let { focusControl(it) }
                    }
                }
                return true
            }
            return true
        }

        // 1.5) Focus-trapped inline WebOS Subtitle Settings Panel (2D row/col D-pad navigation)
        if (subSettingsOverlay.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_PROG_YELLOW) {
                if (isDown) closeSubSettingsPanel()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            ) {
                if (isDown && subSettingsRows.isNotEmpty()) {
                    val cur = currentFocus
                    var curRow = -1
                    var curCol = -1
                    for (r in subSettingsRows.indices) {
                        val c = subSettingsRows[r].indexOf(cur)
                        if (c >= 0) {
                            curRow = r
                            curCol = c
                            break
                        }
                    }
                    if (curRow < 0) {
                        focusControl(subSettingsRows[0].firstOrNull())
                    } else {
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                val nextRow = (curRow - 1).coerceAtLeast(0)
                                val row = subSettingsRows[nextRow]
                                focusControl(row[curCol.coerceAtMost(row.lastIndex)])
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                val nextRow = (curRow + 1).coerceAtMost(subSettingsRows.lastIndex)
                                val row = subSettingsRows[nextRow]
                                focusControl(row[curCol.coerceAtMost(row.lastIndex)])
                            }
                            KeyEvent.KEYCODE_DPAD_LEFT -> {
                                val row = subSettingsRows[curRow]
                                focusControl(row[(curCol - 1).coerceAtLeast(0)])
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                val row = subSettingsRows[curRow]
                                focusControl(row[(curCol + 1).coerceAtMost(row.lastIndex)])
                            }
                        }
                    }
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (isDown) {
                    val cur = currentFocus
                    if (cur != null && subSettingsRows.any { it.contains(cur) }) {
                        cur.performClick()
                    } else {
                        focusControl(subSettingsRows.firstOrNull()?.firstOrNull())
                    }
                }
                return true
            }
            return true
        }

        // 1.6) Focus-trapped Translucent Series Intro Editor (2D proportional D-pad + accelerating hold-repeat on ±)
        if (::introEditorOverlay.isInitialized && introEditorOverlay.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (isDown) closeIntroEditor(restoreOsd = true)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_SPACE) {
                if (isDown && event.repeatCount == 0) {
                    val exo = player
                    if (exo != null) {
                        exo.playWhenReady = !exo.playWhenReady
                        updateIntroNavPlayPauseLabel(exo.playWhenReady)
                    }
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            ) {
                if (isDown && introEditorRows.isNotEmpty()) {
                    stopIntroHoldRepeat()
                    val cur = currentFocus
                    var curRow = -1
                    var curCol = -1
                    for (r in introEditorRows.indices) {
                        val c = introEditorRows[r].indexOf(cur)
                        if (c >= 0) {
                            curRow = r
                            curCol = c
                            break
                        }
                    }
                    if (curRow < 0) {
                        focusControl(introEditorRows[0].firstOrNull())
                    } else {
                        val rowNow = introEditorRows[curRow]
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                val nextRowIdx = (curRow - 1).coerceAtLeast(0)
                                val targetRow = introEditorRows[nextRowIdx]
                                val mappedCol = if (rowNow.size <= 1 || targetRow.size <= 1) 0
                                else ((curCol * (targetRow.size - 1) + (rowNow.size - 1) / 2) / (rowNow.size - 1)).coerceIn(0, targetRow.lastIndex)
                                focusControl(targetRow[mappedCol])
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                val nextRowIdx = (curRow + 1).coerceAtMost(introEditorRows.lastIndex)
                                val targetRow = introEditorRows[nextRowIdx]
                                val mappedCol = if (rowNow.size <= 1 || targetRow.size <= 1) 0
                                else ((curCol * (targetRow.size - 1) + (rowNow.size - 1) / 2) / (rowNow.size - 1)).coerceIn(0, targetRow.lastIndex)
                                focusControl(targetRow[mappedCol])
                            }
                            KeyEvent.KEYCODE_DPAD_LEFT -> {
                                val nextCol = (curCol - 1).coerceAtLeast(0)
                                val target = rowNow[nextCol]
                                focusControl(target)
                                if (curRow == 0) switchIntroEditorTab(previewTab = nextCol == 1)
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                val nextCol = (curCol + 1).coerceAtMost(rowNow.lastIndex)
                                val target = rowNow[nextCol]
                                focusControl(target)
                                if (curRow == 0) switchIntroEditorTab(previewTab = nextCol == 1)
                            }
                        }
                    }
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                val cur = currentFocus
                val holdHandler = cur?.let { introHoldStepHandlers[it] }
                if (holdHandler != null) {
                    if (isDown) {
                        if (event.repeatCount == 0) startIntroHoldRepeat(cur, holdHandler)
                    } else if (isUp) {
                        stopIntroHoldRepeat()
                    }
                    return true
                }
                if (isDown) {
                    if (cur != null && introEditorRows.any { it.contains(cur) }) {
                        if (event.repeatCount == 0 || introNavSeekButtons.contains(cur)) {
                            cur.performClick()
                        }
                    } else {
                        focusControl(introEditorRows.firstOrNull()?.firstOrNull())
                    }
                }
                return true
            }
            return true
        }

        // 1.75) Focus-trapped MKV Chapters Drawer (strict non-escaping D-pad + ±5 page jump)
        if (chaptersDrawerOverlay.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (isDown) closeChaptersDrawer(keepOsd = true)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP ||
                keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_PAGE_DOWN
            ) {
                if (isDown) {
                    val list = FocusTrapDialog.collectFocusables(chaptersDrawerList)
                    if (list.isNotEmpty()) {
                        val idx = list.indexOf(currentFocus)
                        val delta = when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> -1
                            KeyEvent.KEYCODE_DPAD_DOWN -> 1
                            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> -5
                            else -> 5
                        }
                        val next = if (idx < 0) 0 else (idx + delta).coerceIn(0, list.lastIndex)
                        val target = list[next]
                        focusControl(target)
                        scrollChapterRowIntoView(target, center = false)
                    }
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (isDown) {
                    val list = FocusTrapDialog.collectFocusables(chaptersDrawerList)
                    val cur = currentFocus
                    if (cur != null && list.contains(cur)) {
                        cur.performClick()
                    } else {
                        list.firstOrNull()?.let { focusControl(it) }
                    }
                }
                return true
            }
            return true
        }

        // 2) Focus-trapped channel/episode drawer (AGENTS.md: trap ALL keys & restore OSD focus on close)
        if (drawerOverlay.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (isDown) {
                    drawerOverlay.visibility = View.GONE
                    if (osdVisible) showOsd(buttonsMode = true)
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (isDown) {
                    val list = FocusTrapDialog.collectFocusables(drawerList)
                    if (list.isNotEmpty()) {
                        val idx = list.indexOf(currentFocus)
                        val fwd = keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                        val next = if (idx < 0) 0 else if (fwd) (idx + 1).coerceAtMost(list.lastIndex) else (idx - 1).coerceAtLeast(0)
                        focusControl(list[next])
                    }
                }
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                if (isDown) {
                    val list = FocusTrapDialog.collectFocusables(drawerList)
                    val cur = currentFocus
                    if (cur != null && list.contains(cur)) {
                        cur.performClick()
                    } else {
                        list.firstOrNull()?.let { focusControl(it) }
                    }
                }
                return true
            }
            return true
        }

        // 2.5) Focus-trapped Info Panel (UP/DOWN scrolls if content overflows; OK/BACK/INFO closes)
        if (infoPanel.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_INFO) {
                if (isDown) infoPanel.visibility = View.GONE
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (isDown) {
                    val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) dp(72) else -dp(72)
                    infoScroll.smoothScrollBy(0, delta)
                }
                return true
            }
            return true
        }

        // 2.75) Focus-trapped Smart Skip / Next Episode Card (single "Cancel" button; BACK cancels card, never exits player)
        if (skipOverlayCard.visibility == View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER -> {
                    if (isDown) cancelActiveSkipOffer()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (isDown) focusControl(skipCancelBtn)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (isDown) togglePause()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    if (isDown && player?.playWhenReady == false) togglePause()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (isDown && player?.playWhenReady == true) togglePause()
                    return true
                }
            }
        }

        // Yellow key shortcut for subtitle settings
        if (keyCode == KeyEvent.KEYCODE_PROG_YELLOW) {
            if (isDown) openSubSettingsPanel()
            return true
        }

        // Dedicated remote media prev / next / play / pause keys (work regardless of OSD state)
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS || keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD) {
            if (isDown) {
                if (queueItems.size > 1) {
                    switchQueue(-1)
                } else {
                    seekBy(-15_000L, "−15 ${getString(R.string.sub_sec)}")
                    showOsd(buttonsMode = false)
                }
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT || keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD) {
            if (isDown) {
                if (queueItems.size > 1) {
                    switchQueue(1)
                } else {
                    seekBy(30_000L, "+30 ${getString(R.string.sub_sec)}")
                    showOsd(buttonsMode = false)
                }
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) {
            if (isDown) {
                if (player?.playWhenReady == false) togglePause()
                showOsd(buttonsMode = true)
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (isDown) {
                if (player?.playWhenReady == true) togglePause()
                showOsd(buttonsMode = true)
            }
            return true
        }

        // 3) OSD hidden
        if (!osdVisible) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (isDown) showOsd(buttonsMode = false)
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                    if (isDown) showOsd(buttonsMode = true)
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (isDown) {
                        togglePause()
                        showOsd(buttonsMode = true)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    if (isDown) {
                        seekBy(-15_000L, "−15 ${getString(R.string.sub_sec)}")
                        showOsd(buttonsMode = false)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    if (isDown) {
                        seekBy(30_000L, "+30 ${getString(R.string.sub_sec)}")
                        showOsd(buttonsMode = false)
                    }
                    true
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (isDown) {
                        if (infoPanel.visibility == View.VISIBLE) {
                            infoPanel.visibility = View.GONE
                        } else {
                            saveProgress()
                            finish()
                        }
                    }
                    true
                }
                else -> super.dispatchKeyEvent(event)
            }
        }

        // 4) OSD visible — Seek Mode (default)
        if (!osdButtonsMode) {
            val cur = currentFocus
            val onTopBar = (cur == closeTopBtn)
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    if (onTopBar) {
                        resetOsdAutoHide()
                    } else if (isDown) {
                        seekBy(-15_000L, "−15 с")
                        resetOsdAutoHide()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    if (onTopBar) {
                        resetOsdAutoHide()
                    } else if (isDown) {
                        seekBy(30_000L, "+30 с")
                        resetOsdAutoHide()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (isDown) {
                        showOsd(buttonsMode = true)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (isDown) {
                        if (onTopBar) {
                            showOsd(buttonsMode = true)
                        } else {
                            updateSeekWrapHighlight(false)
                            topOverlay.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                            closeTopBtn.requestFocus()
                            resetOsdAutoHide()
                        }
                    }
                    true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (isDown) showOsd(buttonsMode = true)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (isDown) {
                        togglePause()
                        showOsd(buttonsMode = true)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (onTopBar) {
                        resetOsdAutoHide()
                        super.dispatchKeyEvent(event)
                    } else {
                        if (isDown) {
                            togglePause()
                            showOsd(buttonsMode = true)
                        }
                        true
                    }
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (isDown) {
                        if (infoPanel.visibility == View.VISIBLE) infoPanel.visibility = View.GONE
                        else setOsdVisible(false)
                    }
                    true
                }
                else -> super.dispatchKeyEvent(event)
            }
        }

        // 5) OSD visible — Buttons Mode (WebOS navigation bar; skips hidden buttons like btnChapters)
        val visibleButtons = playerButtons.filter { it.visibility == View.VISIBLE }
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isDown && visibleButtons.isNotEmpty()) {
                    val idx = visibleButtons.indexOf(currentFocus)
                    val fwd = keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    val nextIdx = if (idx < 0) {
                        visibleButtons.indexOf(btnPlayPause).coerceAtLeast(0)
                    } else if (fwd) {
                        (idx + 1).coerceAtMost(visibleButtons.lastIndex)
                    } else {
                        (idx - 1).coerceAtLeast(0)
                    }
                    val target = visibleButtons[nextIdx]
                    focusControl(target)
                    btnScroll.post {
                        val rect = android.graphics.Rect(0, 0, target.width, target.height)
                        buttonsRow.offsetDescendantRectToMyCoords(target, rect)
                        val visLeft = btnScroll.scrollX
                        val visRight = visLeft + btnScroll.width
                        if (rect.left < visLeft) {
                            btnScroll.smoothScrollTo((rect.left - dp(12)).coerceAtLeast(0), 0)
                        } else if (rect.right > visRight) {
                            btnScroll.smoothScrollTo((rect.right - btnScroll.width + dp(12)).coerceAtLeast(0), 0)
                        }
                    }
                    resetOsdAutoHide()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isDown) showOsd(buttonsMode = false)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isDown) resetOsdAutoHide()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (isDown) {
                    togglePause()
                    btnPlayPause.requestFocus()
                    resetOsdAutoHide()
                }
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (isDown) {
                    if (infoPanel.visibility == View.VISIBLE) infoPanel.visibility = View.GONE
                    else setOsdVisible(false)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                val cur = currentFocus
                if (cur == null || !visibleButtons.contains(cur)) {
                    if (isDown) {
                        togglePause()
                        focusControl(btnPlayPause)
                        resetOsdAutoHide()
                    }
                    true
                } else {
                    if (isDown) {
                        resetOsdAutoHide()
                        cur.performClick()
                    }
                    true
                }
            }
            else -> if (isUp && (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) true else super.dispatchKeyEvent(event)
        }
    }

    override fun onStart() {
        super.onStart()
        if (player != null) {
            handler.removeCallbacks(tickerRunnable)
            handler.post(tickerRunnable)
        }
    }

    override fun onPause() {
        stopIntroHoldRepeat()
        saveProgress()
        super.onPause()
    }

    override fun onStop() {
        handler.removeCallbacks(tickerRunnable)
        handler.removeCallbacks(skipTickRunnable)
        handler.removeCallbacks(hideOsdRunnable)
        if (!isChangingConfigurations) {
            player?.let { p ->
                if (p.isPlaying) {
                    p.pause()
                }
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        saveProgress()
        releasePlayer()
        scope.cancel()
        if (isTorrent && !keepTorrentAlive) {
            if (torrentHash.isNotEmpty()) {
                Thread { CoreBridge.callSync("torrent.remove", JSONObject().put("infoHash", torrentHash)) }.start()
            }
            SeedpipeService.stop(this)
        }
        super.onDestroy()
    }

    private fun releasePlayer() {
        handler.removeCallbacks(tickerRunnable)
        if (::customSubtitleView.isInitialized) customSubtitleView.setCues(emptyList())
        playerView.player = null
        player?.release()
        player = null
    }

    private fun dp(v: Int): Int = FocusTrapDialog.dp(this, v)

    private fun formatSpeedUnit(bytesPerSec: Long): String {
        val bps = bytesPerSec.coerceAtLeast(0L)
        return if (bps >= 1024L * 1024L) {
            String.format(Locale.US, "%.1f %s", bps / (1024.0 * 1024.0), getString(R.string.player_info_mb))
        } else {
            String.format(Locale.US, "%.0f %s", bps / 1024.0, getString(R.string.player_info_kb))
        }
    }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ITEM_JSON = "item_json"
        const val EXTRA_HEADERS_JSON = "headers_json"
        const val EXTRA_SUBS_JSON = "subs_json"
        const val EXTRA_TORRENT_HASH = "torrent_hash"
        const val EXTRA_START_POS_MS = "start_pos_ms"
        const val EXTRA_QUEUE_JSON = "queue_json"
        const val EXTRA_QUEUE_INDEX = "queue_index"
        const val EXTRA_SOURCE_NAME = "source_name"
        const val EXTRA_KEEP_TORRENT = "keep_torrent"
        const val EXTRA_NO_HISTORY = "no_history"
        private const val EXTRA_LAUNCH_ID = "launch_id"

        private data class PendingLaunch(
            val itemJson: String,
            val headersJson: String,
            val subsJson: String,
            val queueJson: String,
        )

        private val launchSeq = java.util.concurrent.atomic.AtomicInteger(1)
        private val pendingLaunches = java.util.concurrent.ConcurrentHashMap<Int, PendingLaunch>()

        private fun takePendingLaunch(id: Int): PendingLaunch? =
            if (id > 0) pendingLaunches.remove(id) else null

        fun open(
            ctx: Context,
            url: String,
            title: String,
            itemJson: String,
            headersJson: String = "{}",
            subsJson: String = "[]",
            torrentHash: String = "",
            startPosMs: Long = 0L,
            queueJson: String = "[]",
            queueIndex: Int = 0,
            sourceName: String = "",
            keepTorrent: Boolean = false,
            noHistory: Boolean = false,
        ) {
            // Keep large JSON payloads in-process to guarantee we NEVER hit Android Binder's 1 MB TransactionTooLargeException.
            if (pendingLaunches.size > 4) pendingLaunches.clear()
            val launchId = launchSeq.getAndIncrement()
            pendingLaunches[launchId] = PendingLaunch(itemJson, headersJson, subsJson, queueJson)
            val intent = Intent(ctx, PlayerActivity::class.java).apply {
                putExtra(EXTRA_LAUNCH_ID, launchId)
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TORRENT_HASH, torrentHash)
                putExtra(EXTRA_START_POS_MS, startPosMs)
                putExtra(EXTRA_QUEUE_INDEX, queueIndex)
                putExtra(EXTRA_SOURCE_NAME, sourceName)
                putExtra(EXTRA_KEEP_TORRENT, keepTorrent)
                putExtra(EXTRA_NO_HISTORY, noHistory)
            }
            ctx.startActivity(intent)
        }
    }
}
