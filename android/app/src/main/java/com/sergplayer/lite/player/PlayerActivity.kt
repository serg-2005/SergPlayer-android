package com.sergplayer.lite.player

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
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
import com.sergplayer.lite.ui.favoriteNameKey
import com.sergplayer.lite.ui.normalizeSeriesKey
import com.sergplayer.lite.ui.stripEpisodeSuffix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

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
    private lateinit var topOverlay: LinearLayout
    private lateinit var bottomOverlay: LinearLayout
    private lateinit var titleTv: TextView
    private lateinit var chipsRow: LinearLayout
    private lateinit var epgBannerTv: TextView
    private lateinit var closeTopBtn: FrameLayout

    private lateinit var seekWrap: FrameLayout
    private lateinit var seekTrack: View
    private lateinit var seekFill: View
    private lateinit var seekKnob: View
    private lateinit var timeCurTv: TextView
    private lateinit var timeDurTv: TextView
    private lateinit var seekHintTv: TextView
    private lateinit var btnScroll: android.widget.HorizontalScrollView
    private lateinit var buttonsRow: LinearLayout
    private lateinit var btnPlayPause: FrameLayout
    private lateinit var btnSubs: FrameLayout
    private lateinit var btnFavBottom: FrameLayout
    private lateinit var bSpeedDown: FrameLayout
    private lateinit var bSpeedUp: FrameLayout
    private lateinit var speedValueTv: TextView
    private lateinit var btnAspect: FrameLayout
    private var playerButtons: List<View> = emptyList()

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
    private lateinit var drawerOverlay: LinearLayout
    private lateinit var drawerList: LinearLayout
    private lateinit var infoPanel: LinearLayout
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
    private var isFavorite: Boolean = false
    private var startPosMs: Long = 0L
    private var resumePrompted = false

    private var queueItems: List<JSONObject> = emptyList()
    private var queueIndex: Int = 0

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
    private var subBottomPct = 6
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
        isLive = itemObj.optString("kind") == "live" || streamUrl.contains(".m3u8")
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
            setOnClickListener {
                if (errorCard.visibility == View.VISIBLE || drawerOverlay.visibility == View.VISIBLE || subSettingsOverlay.visibility == View.VISIBLE) return@setOnClickListener
                if (osdVisible) setOsdVisible(false) else showOsd(buttonsMode = true)
            }
        }
        root.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ── Subtitle live preview ──
        subPreviewTv = TextView(this).apply {
            text = getString(R.string.sub_preview)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(16), dp(7), dp(16), dp(7))
        }
        root.addView(subPreviewTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(110)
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
            setOnClickListener { saveProgress(force = true); finish() }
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
                        val ratio = ((ev.x - seekTrack.left) / tw.toFloat()).coerceIn(0f, 1f)
                        val target = (ratio * dur).toLong()
                        exo.seekTo(target)
                        updateProgressAndStats()
                        handler.removeCallbacks(hideOsdRunnable)
                        if (exo.playWhenReady) handler.postDelayed(hideOsdRunnable, 6500L)
                        true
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
        seekKnob = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(2), fillCol)
            }
        }
        seekWrap.addView(seekTrack, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6), Gravity.CENTER_VERTICAL))
        seekWrap.addView(seekFill, FrameLayout.LayoutParams(0, dp(6), Gravity.CENTER_VERTICAL))
        seekWrap.addView(seekKnob, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER_VERTICAL))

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

        // Icon-only WebOS player navigation bar + < 1.0 > speed control
        buttonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bPrev = makePlayerIconBtn(R.drawable.ic_player_prev, getString(R.string.player_btn_prev)) { switchQueue(-1) }
        btnPlayPause = makePlayerIconBtn(
            R.drawable.ic_player_pause,
            getString(R.string.player_btn_pause),
            widthDp = 52,
            iconSizeDp = 22,
            primary = true,
        ) { togglePause(); showOsd(buttonsMode = true) }
        val bNext = makePlayerIconBtn(R.drawable.ic_player_next, getString(R.string.player_btn_next)) { switchQueue(1) }
        val bList = makePlayerIconBtn(R.drawable.ic_player_channels, getString(R.string.player_btn_channels)) { openChannelDrawer() }
        val bInfo = makePlayerIconBtn(R.drawable.ic_player_info, getString(R.string.player_btn_info)) { toggleInfoPanel() }
        val bAudio = makePlayerIconBtn(R.drawable.ic_player_audio, getString(R.string.player_btn_audio)) { showTrackPicker(C.TRACK_TYPE_AUDIO) }
        btnSubs = makePlayerIconBtn(R.drawable.ic_player_subs, getString(R.string.player_btn_subs)) { openSubtitlesDialog() }
        val bSubs = btnSubs
        val bQuality = makePlayerIconBtn(R.drawable.ic_player_quality, getString(R.string.player_btn_quality)) { showQualityPicker() }

        val speedPill = LinearLayout(this).apply {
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
            widthDp = 36,
            heightDp = 44,
            iconSizeDp = 18,
        ) { stepSpeed(-1) }
        speedValueTv = TextView(this).apply {
            text = formatSpeed(playbackRate)
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            minimumWidth = dp(40)
            isFocusable = false
            setPadding(dp(2), 0, dp(2), 0)
        }
        bSpeedUp = makePlayerIconBtn(
            R.drawable.ic_ui_chevron_right,
            getString(R.string.player_btn_speed),
            widthDp = 36,
            heightDp = 44,
            iconSizeDp = 18,
        ) { stepSpeed(1) }
        speedPill.addView(bSpeedDown, LinearLayout.LayoutParams(dp(36), dp(44)))
        speedPill.addView(speedValueTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        speedPill.addView(bSpeedUp, LinearLayout.LayoutParams(dp(36), dp(44)))

        btnAspect = makePlayerIconBtn(R.drawable.ic_player_aspect, getString(R.string.player_btn_aspect)) { cycleAspect() }
        btnFavBottom = makePlayerIconBtn(
            if (isFavorite) R.drawable.ic_ui_star_filled else R.drawable.ic_ui_star,
            getString(R.string.player_btn_fav),
            iconTintOverride = if (isFavorite) Color.parseColor("#FFFFD166") else null,
        ) { toggleFavorite() }
        val bExt = makePlayerIconBtn(R.drawable.ic_player_external, getString(R.string.player_btn_external)) { launchExternalSystemChooser() }

        playerButtons = listOf(bPrev, btnPlayPause, bNext, bList, bInfo, bAudio, bSubs, bQuality, bSpeedDown, bSpeedUp, btnAspect, btnFavBottom, bExt)
        val rowItems: List<Pair<View, Int>> = listOf(
            bPrev to 44,
            btnPlayPause to 52,
            bNext to 44,
            bList to 44,
            bInfo to 44,
            bAudio to 44,
            bSubs to 44,
            bQuality to 44,
            speedPill to ViewGroup.LayoutParams.WRAP_CONTENT,
            btnAspect to 44,
            btnFavBottom to 44,
            bExt to 44,
        )
        for ((v, wDp) in rowItems) {
            val wPx = if (wDp == ViewGroup.LayoutParams.WRAP_CONTENT) ViewGroup.LayoutParams.WRAP_CONTENT else dp(wDp)
            buttonsRow.addView(v, LinearLayout.LayoutParams(wPx, dp(44)).apply {
                marginEnd = dp(6)
            })
        }
        btnScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(buttonsRow)
        }

        bottomOverlay.addView(timelineRow)
        bottomOverlay.addView(seekHintTv)
        bottomOverlay.addView(btnScroll)
        root.addView(bottomOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // ── Right Info Panel (exact webOS .player-panel) ──
        infoPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeEngine.dialogBgDrawable(this@PlayerActivity)
            setPadding(dp(16), dp(14), dp(16), dp(12))
            visibility = View.GONE
        }
        infoPanel.addView(TextView(this).apply {
            text = getString(R.string.player_info_title).uppercase(Locale.getDefault())
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.1f
            setPadding(0, 0, 0, dp(8))
        })
        infoRowsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val infoScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isFocusable = false
            addView(infoRowsBox)
        }
        val infoMaxH = (resources.displayMetrics.heightPixels * 0.68f).toInt()
        infoPanel.addView(infoScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            weight = 1f
        })
        infoPanel.addView(TextView(this).apply {
            text = getString(R.string.player_info_hints)
            setTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(8), 0, 0)
        })
        val infoLp = FrameLayout.LayoutParams(dp(380), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(78); marginEnd = dp(20)
        }
        root.addView(infoPanel, infoLp)
        infoPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (infoMaxH > 0 && infoPanel.height > infoMaxH) {
                infoPanel.layoutParams = (infoPanel.layoutParams as FrameLayout.LayoutParams).apply { height = infoMaxH }
            }
        }

        // ── Inline WebOS Subtitle Settings Panel (.sub-settings-panel) ──
        buildSubSettingsOverlay()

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
    }

    private fun makePlayerIconBtn(
        iconRes: Int,
        contentDesc: String,
        widthDp: Int = 44,
        heightDp: Int = 44,
        iconSizeDp: Int = 20,
        primary: Boolean = false,
        iconTintOverride: Int? = null,
        onClick: () -> Unit,
    ): FrameLayout = UiIcons.makeIconOnlyButton(
        this,
        iconRes = iconRes,
        widthDp = widthDp,
        heightDp = heightDp,
        iconSizeDp = iconSizeDp,
        primary = primary,
        contentDesc = contentDesc,
        iconTintOverride = iconTintOverride,
    ).apply {
        setOnClickListener {
            onClick()
            handler.removeCallbacks(hideOsdRunnable)
            if (player?.playWhenReady != false) {
                handler.postDelayed(hideOsdRunnable, 6500L)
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
            subBottomPct = s.optInt("subtitleBottomPct", 6)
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

            if (startPosMs > 30_000L && !resumePrompted) {
                resumePrompted = true
                FocusTrapDialog.showConfirm(
                    this@PlayerActivity,
                    getString(R.string.player_continue_title),
                    "",
                    getString(R.string.player_continue_from, formatMs(startPosMs)),
                    getString(R.string.player_start_over),
                    onPositive = { startExoPlayer(startPosMs) },
                    onNegative = { startExoPlayer(0L) },
                )
            } else {
                startExoPlayer(startPosMs)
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
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
                if (tzOff != 0) {
                    val sign = if (tzOff >= 0) "+" else "-"
                    timeZone = java.util.TimeZone.getTimeZone("GMT$sign${kotlin.math.abs(tzOff)}")
                }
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
            setParameters(
                buildUponParameters()
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setExceedAudioConstraintsIfNecessary(true)
                    .setExceedRendererCapabilitiesIfNecessary(true),
            )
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
                    swFallbackTried = false
                    ffmpegAudioRetryTried = false
                    audioTrackFallbackTried = false
                }
                if (playbackState == Player.STATE_ENDED) {
                    saveProgress(force = true)
                    if (queueItems.size > 1 && !isLive) {
                        val nextIdx = resolveSmartNextIndex()
                        if (nextIdx != null && nextIdx != queueIndex) {
                            switchQueue(nextIdx - queueIndex)
                        } else {
                            finish()
                        }
                    } else finish()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                UiIcons.setButtonIcon(btnPlayPause, if (isPlaying) R.drawable.ic_player_pause else R.drawable.ic_player_play)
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
                if (isAudioErr && !disableFfmpegAudio && !ffmpegAudioRetryTried) {
                    ffmpegAudioRetryTried = true
                    val resumeAt = ((player?.currentPosition ?: startPosMs).coerceAtLeast(0L)) + 350L
                    handler.post { startExoPlayer(resumeAt) }
                    return
                }

                // 2) If platform actually has a MediaCodec for this audio MIME, try platform audio renderer (keeping HW video!)
                if (isAudioErr && !disableFfmpegAudio && hasPlatformAudioDecoder(errMime)) {
                    disableFfmpegAudio = true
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
                if (isVideoErr && !swFallbackTried) {
                    swFallbackTried = true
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
        handler.post(tickerRunnable)
        showOsd(buttonsMode = false)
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

    private fun resolveSmartNextIndex(): Int? {
        if (queueItems.size <= 1) return null
        return try {
            val arr = JSONArray()
            for (q in queueItems) {
                arr.put(JSONObject().put("id", q.optString("url")).put("name", q.optString("name")).put("url", q.optString("url")))
            }
            val r = CoreBridge.callSync("episode.resolveNext", JSONObject().put("items", arr).put("currentIdx", queueIndex))
            val d = CoreBridge.optDataObject(r)
            if (d.has("nextIdx") && !d.isNull("nextIdx")) d.optInt("nextIdx", -1).takeIf { it in queueItems.indices }
            else null
        } catch (_: Throwable) {
            if (queueIndex + 1 < queueItems.size) queueIndex + 1 else null
        }
    }

    private fun switchQueue(delta: Int) {
        if (queueItems.isEmpty()) return
        val nextIdx = (queueIndex + delta).coerceIn(0, queueItems.lastIndex)
        if (nextIdx == queueIndex) return
        saveProgress(force = true)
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
        isLive = q.optString("kind") == "live" || streamUrl.contains(".m3u8")
        titleTv.text = title
        startPosMs = 0L
        preferSoftwareDecoder = false
        swFallbackTried = false
        ffmpegAudioRetryTried = false
        disableFfmpegAudio = false
        audioTrackFallbackTried = false
        muteAudioFallbackTried = false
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
            val spd = torrentObj.optLong("downloadSpeedBps", 0L) / (1024.0 * 1024.0)
            val cacheMb = torrentObj.optLong("cacheUsedBytes", 0L) / (1024.0 * 1024.0)
            val capMb = torrentObj.optLong("cacheCapBytes", 0L) / (1024.0 * 1024.0)
            rows.add(
                getString(R.string.player_info_torrent) to String.format(
                    Locale.US,
                    "↓ %.1f %s/s · S:%d/P:%d · %.0f/%.0f %s",
                    spd, mb, torrentObj.optInt("seeds"), torrentObj.optInt("peersConnected"), cacheMb, capMb, mb,
                ),
            )
        }
        rows.add(getString(R.string.player_info_url) to maskUrl(streamUrl))

        infoRowsBox.removeAllViews()
        rows.forEachIndexed { idx, (label, value) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val lblTv = TextView(this).apply {
                text = label
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val valTv = TextView(this).apply {
                text = value
                setTextColor(t.text)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.END
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), 0, 0, 0)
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
        FocusTrapDialog.showSelect(this, getString(R.string.player_btn_quality), opts) { p ->
            if (p.value == "__auto__") {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
            } else {
                val (g, idx) = refs.getOrNull(p.value.toIntOrNull() ?: -1) ?: return@showSelect
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, idx)).build()
            }
        }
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
                }
                "__sub_settings__" -> {
                    openingSubSettings = true
                    openSubSettingsPanel()
                }
                else -> {
                    val (group, trackIdx) = trackRefs.getOrNull(picked.value.toIntOrNull() ?: -1) ?: return@showSelect
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIdx))
                        .build()
                }
            }
        }
        dlg.setOnDismissListener {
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
        saveProgress(force = true)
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
        playerView.subtitleView?.apply {
            setStyle(style)
            setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, 18f * (subFontScale / 100f))
            setBottomPaddingFraction(subBottomPct / 100f)
        }
        subPreviewTv.setTextColor(textColor)
        subPreviewTv.setBackgroundColor(bgColor)
        subPreviewTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f * (subFontScale / 100f))
        subPreviewTv.setLineSpacing(0f, subLineHeight / 100f)
        val screenH = resources.displayMetrics.heightPixels
        val lp = subPreviewTv.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && screenH > 0) {
            lp.bottomMargin = ((subBottomPct.coerceIn(2, 40) / 100f) * screenH).toInt()
            subPreviewTv.layoutParams = lp
        }
    }

    private fun showTrackPicker(trackType: Int) {
        val exo = player ?: return
        val options = mutableListOf<FocusTrapDialog.Option>()
        val trackRefs = mutableListOf<Pair<Tracks.Group, Int>>()
        if (trackType == C.TRACK_TYPE_TEXT) options.add(FocusTrapDialog.Option("__off__", getString(R.string.player_sub_off)))
        for (g in exo.currentTracks.groups) {
            if (g.type != trackType) continue
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                val label = listOfNotNull(fmt.label, fmt.language?.uppercase(Locale.US), fmt.sampleMimeType?.substringAfter('/')).joinToString(" · ").ifBlank { "Track ${trackRefs.size + 1}" }
                options.add(FocusTrapDialog.Option(trackRefs.size.toString(), (if (g.isTrackSelected(i)) "✓ " else "") + label))
                trackRefs.add(g to i)
            }
        }
        val titleRes = if (trackType == C.TRACK_TYPE_AUDIO) R.string.player_audio_tracks else R.string.player_sub_tracks
        FocusTrapDialog.showSelect(this, getString(titleRes), options) { picked ->
            if (picked.value == "__off__") {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                return@showSelect
            }
            val (group, trackIdx) = trackRefs.getOrNull(picked.value.toIntOrNull() ?: -1) ?: return@showSelect
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(trackType, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIdx))
                .build()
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
            { subBottomPct = (subBottomPct - 2).coerceIn(2, 40) },
            { subBottomPct = (subBottomPct + 2).coerceIn(2, 40) },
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
                subBottomPct = 6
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

        if (System.currentTimeMillis() - lastSavedAtMs > 10_000L && pos > 5_000L && !isLive) {
            saveProgress(force = false)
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
                        val spdStr = String.format(Locale.US, "%.1f %s", spdBps / (1024.0 * 1024.0), mb)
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

    private fun saveProgress(force: Boolean) {
        val exo = player ?: return
        if (isLive) return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)
        if (!force && pos < 5_000L) return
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

            // Record per-series episode progress when playing multi-episode queues or cards
            if (queueItems.size > 1 && pos >= 10_000L) {
                val cardId = itemObj.optString("cardId", "")
                val seriesTitle = itemObj.optString("seriesTitle", "").ifBlank { stripEpisodeSuffix(title).ifBlank { title } }
                val sKey = cardId.ifBlank { normalizeSeriesKey(seriesTitle) }.ifBlank { itemObj.optString("id", streamUrl) }
                val epTag = itemObj.optString("id", "").ifBlank { title }
                CoreBridge.callSync(
                    "history.saveSeriesProgress",
                    JSONObject()
                        .put("seriesKey", sKey)
                        .put("cardId", cardId)
                        .put("title", seriesTitle)
                        .put("episodeTag", epTag)
                        .put("episode", queueIndex + 1)
                        .put("totalEpisodes", queueItems.size),
                )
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
        if (osdVisible && player?.playWhenReady != false) {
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
        handler.removeCallbacks(hideOsdRunnable)
        if (show) {
            seekWrap.post { updateProgressAndStats() }
            if (osdButtonsMode) {
                topOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                bottomOverlay.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                val targetBtn = focusTarget ?: btnPlayPause
                focusControl(targetBtn)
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
                currentFocus?.clearFocus()
            }
            if (player?.playWhenReady != false) {
                handler.postDelayed(hideOsdRunnable, 6500L)
            }
        } else {
            topOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            bottomOverlay.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            currentFocus?.clearFocus()
        }
    }

    private fun showOsd(buttonsMode: Boolean = false, focusTarget: View? = null) = setOsdVisible(true, buttonsMode, focusTarget)

    private fun seekBy(deltaMs: Long, label: String) {
        val exo = player ?: return
        if (!exo.isCurrentMediaItemSeekable) return
        val maxDur = exo.duration.coerceAtLeast(0L)
        val target = if (maxDur > 0L) (exo.currentPosition + deltaMs).coerceIn(0L, maxDur) else (exo.currentPosition + deltaMs).coerceAtLeast(0L)
        exo.seekTo(target)
        pulse(label)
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
                        list[next].requestFocus()
                    }
                }
                return true
            }
            return super.dispatchKeyEvent(event)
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

        // 2) Focus-trapped channel/episode drawer (AGENTS.md: trap ALL arrow keys including DPAD_RIGHT)
        if (drawerOverlay.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (isDown) drawerOverlay.visibility = View.GONE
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
                        list[next].requestFocus()
                    }
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // 2.5) Focus-trapped Info Panel (AGENTS.md: prevent background OSD interaction while info panel is open)
        if (infoPanel.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_INFO) {
                if (isDown) infoPanel.visibility = View.GONE
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            ) {
                return true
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
                            saveProgress(force = true)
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

        // 5) OSD visible — Buttons Mode (12-button navigation bar)
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isDown && playerButtons.isNotEmpty()) {
                    val idx = playerButtons.indexOf(currentFocus)
                    val fwd = keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    val nextIdx = if (idx < 0) {
                        playerButtons.indexOf(btnPlayPause).coerceAtLeast(0)
                    } else if (fwd) {
                        (idx + 1).coerceAtMost(playerButtons.lastIndex)
                    } else {
                        (idx - 1).coerceAtLeast(0)
                    }
                    val target = playerButtons[nextIdx]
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
                if (cur == null || !playerButtons.contains(cur)) {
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

    override fun onPause() {
        saveProgress(force = true)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        saveProgress(force = true)
        releasePlayer()
        scope.cancel()
        if (isTorrent && torrentHash.isNotEmpty() && !keepTorrentAlive) {
            Thread { CoreBridge.callSync("torrent.remove", JSONObject().put("infoHash", torrentHash)) }.start()
        }
        super.onDestroy()
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    private fun dp(v: Int): Int = FocusTrapDialog.dp(this, v)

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
            }
            ctx.startActivity(intent)
        }
    }
}
