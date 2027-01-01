package com.sergplayer.lite.ui

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.PosterLoader
import com.sergplayer.lite.R
import com.sergplayer.lite.SeedpipeService
import com.sergplayer.lite.player.ExternalPlayerLauncher
import com.sergplayer.lite.player.PlayerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * WebOS-ported AppShell (`aSergPlayer4/app/src/ui/AppShell.tsx`):
 *  - ~50dp top bar: brand mark + sergPlayer Lite badge | Online/Offline Wi-Fi, date & live clock
 *  - Centered «МЕНЮ ▾» ear tab pulling down the horizontal top rail
 *  - Slide-down rail: Главная, Источники, Поиск, История, Настройки, Парсеры + hint
 *  - Full live ThemeEngine skin reload
 */
class MainActivity : Activity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiScaleHelper.wrapContext(newBase))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val clockHandler = Handler(Looper.getMainLooper())

    private lateinit var rootFrame: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var contentHost: FrameLayout
    private lateinit var brandTitleTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var dateTv: TextView
    private lateinit var clockTv: TextView
    private val topNavButtons = LinkedHashMap<String, LinearLayout>()
    private lateinit var profileTopBtn: LinearLayout
    private lateinit var profileTopDot: View
    private lateinit var profileTopLabel: TextView
    private var profilePromptShown = false
    private var lastWebdavAutoSyncAtMs = 0L
    private var webdavAutoSyncInFlight = false

    private var currentScreen = "home"
    private var currentSettingsTab = "root"
    private var settingsBackHandler: (() -> Boolean)? = null
    private var savedListParentScreen = "sources"
    private var backLongPressHandled = false
    private var exitDialogShown = false
    private var lastSearchQuery = ""
    private var lastSearchResults: List<UiMediaItem>? = null
    private var appSettings = JSONObject()
    private var activeSkinId = "default"
    private var catalogMode = "grid"
    private var playerMode = "internal"
    private var catalogFontScale = 100
    private var descriptionFontScale = 100
    private var descriptionPosterScale = 100
    private var tileScale = 100
    private var timezoneOffset = 0
    private var navGeneration = 0
    private var pendingParserFileCallback: ((android.net.Uri) -> Unit)? = null
    private val REQ_PICK_PARSER_FILE = 4902

    private var pendingExternalItem: UiMediaItem? = null
    private var pendingExternalHash: String = ""
    private var onVoiceTextRecognized: ((String) -> Unit)? = null
    private var activeSearchTrigger: (() -> Unit)? = null
    private var activeSpeechRecognizer: SpeechRecognizer? = null
    private var activeTorrentBufferingDialog: Dialog? = null

    companion object {
        private const val REQ_VOICE_SEARCH = 9042
        private const val REQ_RECORD_AUDIO = 9043
    }

    private data class PageHistoryEntry(
        val url: String,
        val title: String,
        val sourceType: String,
        val isRoot: Boolean,
        val forceList: Boolean,
        val description: String,
        val poster: String,
        val openerView: String = "list",
        val categoryLabel: String = "",
        val cardOrigin: UiCardOrigin? = null,
        val activeTorrentHash: String = "",
        var snapshotItems: List<UiMediaItem>? = null,
        var snapshotCard: UiCardContext? = null,
        var snapshotNextUrl: String? = null,
        var snapshotWarnings: List<String> = emptyList(),
        var snapshotSorts: List<UiSortOption> = emptyList(),
        var snapshotSort: String = "",
        var snapshotSortParam: String = "sort",
        var snapshotSortToggle: Boolean = false,
        var snapshotControls: List<UiPortalControl> = emptyList(),
        var snapshotEpgUrl: String = "",
        var snapshotGroup: String = "",
        var snapshotSortAsc: Boolean = true,
        var snapshotFocusIdx: Int = 0,
        var snapshotSimilarItems: List<UiMediaItem> = emptyList(),
    )
    private val pageBackStack = mutableListOf<PageHistoryEntry>()
    private var currentPageEntry: PageHistoryEntry? = null
    private var cachedProgressMap: Map<String, Float> = emptyMap()

    private data class TopNavEntry(val id: String, val labelRes: Int, val iconRes: Int)
    private val topNavEntries = listOf(
        TopNavEntry("home", R.string.nav_home, R.drawable.ic_ui_home),
        TopNavEntry("sources", R.string.rail_sources, R.drawable.ic_ui_layers),
        TopNavEntry("settings", R.string.nav_settings, R.drawable.ic_ui_settings),
        TopNavEntry("search", R.string.nav_search, R.drawable.ic_ui_search),
    )

    private val clockTick = object : Runnable {
        override fun run() {
            updateTopbarStatus()
            clockHandler.postDelayed(this, 15_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_SergLite)
        super.onCreate(savedInstanceState)
        val isFreshStart = savedInstanceState == null
        val restoredScreen = savedInstanceState?.getString("screen") ?: UiScaleHelper.getDefaultStartScreen(this)
        val restoredTab = savedInstanceState?.getString("settingsTab") ?: "root"
        lastSearchQuery = savedInstanceState?.getString("searchQuery").orEmpty()
        buildShell()
        loadAppSettings {
            applyThemeToShell()
            scope.launch {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.sergplayer.lite.player.SkipPrefs.migrateLegacyToCoreOnce(this@MainActivity)
                }
            }
            fun proceedAfterTerms() {
                refreshProfileTopButton()
                if (handleDeepLinkIntent(intent)) {
                    if (isFreshStart) {
                        AppUpdater.checkOnStartup(this, scope)
                        maybeAutoSyncWebdav()
                    }
                    return
                }
                val lastCat = if (isFreshStart && UiScaleHelper.isOpenLastCatalogEnabled(this)) {
                    UiScaleHelper.getLastCatalog(this)
                } else {
                    null
                }
                if (lastCat != null) {
                    navigate(restoredScreen, restoredTab)
                    openCatalogPage(
                        url = lastCat.url,
                        titleFallback = lastCat.title,
                        sourceType = lastCat.sourceType,
                        isRoot = lastCat.isRoot,
                        forceListView = lastCat.forceList,
                        pushHistory = false,
                        categoryLabel = lastCat.categoryLabel,
                    )
                } else {
                    navigate(restoredScreen, restoredTab)
                }
                if (isFreshStart) {
                    AppUpdater.checkOnStartup(this, scope)
                    maybeAutoSyncWebdav()
                    if (!profilePromptShown) {
                        scope.launch {
                            val pr = CoreBridge.call("profiles.list")
                            val pd = CoreBridge.optDataObject(pr)
                            val ask = pd.optBoolean("askOnStart", false)
                            val (_, list) = ProfileDialogs.parseProfilesResponse(pr)
                            if (ask && list.size > 1 && !profilePromptShown && !isFinishing) {
                                profilePromptShown = true
                                ProfileDialogs.showProfileSwitcher(this@MainActivity, scope, initialManage = false) {
                                    onProfileChanged()
                                }
                            }
                        }
                    }
                }
            }

            if (!TermsGateDialog.isAccepted(this)) {
                TermsGateDialog.show(
                    activity = this,
                    onAccept = { proceedAfterTerms() },
                    onExit = { finishAffinity() },
                )
            } else {
                proceedAfterTerms()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!TermsGateDialog.isAccepted(this)) return
        handleDeepLinkIntent(intent)
    }

    private fun isAllowedDeepLinkCardUrl(rawUrl: String): Boolean {
        val lc = rawUrl.trim().lowercase(Locale.US)
        if (lc.isEmpty()) return false
        val allowedPrefixes = listOf(
            "novinki://",
            "rutor://",
            "torrentkino://",
            "filmix://",
            "nnm://",
            "nnmclub://",
            "liftw://",
            "seasonvar://",
            "megapeer://",
            "freetv://",
            "balancers://",
        )
        return allowedPrefixes.any { lc.startsWith(it) }
    }

    private fun handleDeepLinkIntent(inIntent: Intent?): Boolean {
        val uri = inIntent?.data ?: return false
        if (!uri.scheme.equals("sergplayer", ignoreCase = true)) return false
        when (uri.host?.lowercase(Locale.US)) {
            "card" -> {
                val cardUrl = uri.getQueryParameter("url").orEmpty().trim()
                if (!isAllowedDeepLinkCardUrl(cardUrl)) return false
                val title = uri.getQueryParameter("title").orEmpty().trim()
                val poster = uri.getQueryParameter("poster").orEmpty().trim()
                val desc = uri.getQueryParameter("desc").orEmpty().trim()
                val cat = uri.getQueryParameter("cat").orEmpty().trim()
                pageBackStack.clear()
                currentPageEntry = null
                navigate("home")
                openCatalogPage(
                    url = cardUrl,
                    titleFallback = title,
                    sourceType = "auto",
                    isRoot = false,
                    forceListView = true,
                    pageDescription = desc,
                    pagePoster = poster,
                    openerView = "grid",
                    categoryLabel = cat,
                )
                return true
            }
            "home" -> {
                pageBackStack.clear()
                currentPageEntry = null
                navigate("home")
                return true
            }
        }
        return false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("screen", currentScreen)
        outState.putString("settingsTab", currentSettingsTab)
        outState.putString("searchQuery", lastSearchQuery)
    }

    override fun onResume() {
        super.onResume()
        updateTopbarStatus()
        clockHandler.removeCallbacks(clockTick)
        clockHandler.postDelayed(clockTick, 15_000L)
        scope.launch { refreshWatchProgress() }
        refreshProfileTopButton()
        maybeAutoSyncWebdav()
        AppUpdater.resumePendingInstallIfAllowed(this)
        AppUpdater.checkOnResumeIfStale(this, scope)
    }

    override fun onPause() {
        clockHandler.removeCallbacks(clockTick)
        persistLastCatalogState()
        super.onPause()
    }

    private fun persistLastCatalogState() {
        val entry = currentPageEntry
        if (entry != null &&
            !entry.url.startsWith("local://", ignoreCase = true) &&
            !entry.url.startsWith("search://", ignoreCase = true) &&
            !entry.url.startsWith("torrent://", ignoreCase = true)
        ) {
            UiScaleHelper.saveLastCatalog(
                this,
                UiScaleHelper.LastCatalog(
                    url = entry.url,
                    title = entry.title,
                    sourceType = entry.sourceType,
                    isRoot = entry.isRoot,
                    forceList = entry.forceList,
                    categoryLabel = entry.categoryLabel,
                ),
            )
        } else {
            UiScaleHelper.saveLastCatalog(this, null)
        }
    }

    private fun loadAppSettings(done: (() -> Unit)? = null) {
        scope.launch {
            val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            val prevSkin = activeSkinId
            appSettings = s
            UiScaleHelper.setHomeView(this@MainActivity, s.optString("homeView", "grid"))
            catalogMode = s.optString("catalogMode", "grid")
            playerMode = s.optString("playerMode", "internal")
            catalogFontScale = s.optInt("catalogFontScale", 100).coerceIn(75, 175)
            descriptionFontScale = s.optInt("descriptionFontScale", 100).coerceIn(75, 175)
            descriptionPosterScale = s.optInt("descriptionPosterScale", 100).coerceIn(60, 160)
            tileScale = s.optInt("tileScale", 100).coerceIn(60, 150)
            timezoneOffset = s.optInt("timezoneOffset", 0)
            val newSkin = s.optString("skin", "default")
            val customSkins = s.optString("customSkinsJson", "[]")
            ThemeEngine.applyFromSettings(newSkin, customSkins)
            activeSkinId = ThemeEngine.active.id
            updateTopbarStatus()
            if (prevSkin != activeSkinId && done == null) {
                applyThemeToShell()
                if (currentScreen == "settings") {
                    navigate("settings", "ui")
                } else {
                    navigate(currentScreen)
                }
            }
            done?.invoke()
        }
    }

    private fun persistScales(
        catFont: Int = catalogFontScale,
        descFont: Int = descriptionFontScale,
        posterScale: Int = descriptionPosterScale,
        tScale: Int = tileScale,
        mode: String = catalogMode,
    ) {
        catalogFontScale = catFont
        descriptionFontScale = descFont
        descriptionPosterScale = posterScale
        tileScale = tScale
        catalogMode = mode
        scope.launch {
            val s = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
            s.put("catalogFontScale", catalogFontScale)
            s.put("descriptionFontScale", descriptionFontScale)
            s.put("descriptionPosterScale", descriptionPosterScale)
            s.put("tileScale", tileScale)
            s.put("catalogMode", catalogMode)
            CoreBridge.call("settings.save", s)
            appSettings = s
        }
    }

    private fun resolvePortalMode(url: String): String {
        UiScaleHelper.getRememberedPortalMode(this, url)?.let { return it }
        UiScaleHelper.getUserCatalogModeOverride(this)?.let { return it }
        val isFromVitrine = url.startsWith("novinki://", ignoreCase = true) || currentScreen == "home"
        return if (isFromVitrine) {
            UiScaleHelper.getHomeView(this, appSettings.optString("homeView", "grid"))
        } else {
            catalogMode
        }
    }

    private fun styleTopNavButton(btn: View, hasFocus: Boolean, isSelected: Boolean) {
        val labelTv = btn.findViewWithTag<TextView>(UiIcons.LABEL_TAG)
        when {
            hasFocus -> {
                // D-pad focused item sits on solid white fill -> crisp dark text & icon
                val col = ThemeEngine.topNavActiveDarkColor()
                UiIcons.applyButtonTint(btn, col)
                labelTv?.typeface = ThemeEngine.typeface(bold = true)
                labelTv?.setShadowLayer(1.1f, 0f, 1.0f, Color.parseColor("#88FFFFFF"))
            }
            isSelected -> {
                // Current active menu tab (unfocused): white text & icon only, no border/fill
                UiIcons.applyButtonTint(btn, Color.WHITE)
                labelTv?.typeface = ThemeEngine.typeface(bold = true)
                labelTv?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            }
            else -> {
                // Resting inactive item: no bg, no border, dark font embossed into the top panel
                val col = ThemeEngine.topNavRestingEmbossedColor()
                UiIcons.applyButtonTint(btn, col)
                labelTv?.typeface = ThemeEngine.typeface(bold = true)
                labelTv?.setShadowLayer(1.3f, 0f, 1.2f, Color.parseColor("#58DCEEFF"))
            }
        }
    }

    private fun resolveNumericVersion(): String {
        val raw = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        }.getOrDefault("1.0.0")
        return Regex("""\d+(?:\.\d+)+""").find(raw)?.value ?: "1.0.0"
    }

    private fun buildShell() {
        rootFrame = FrameLayout(this)

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // ── Topbar: shifted lower for TV overscan/visual balance + horizontal margins ──
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(32), dp(12), dp(32), dp(3))
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val brandIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_brand_mark)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        brandTitleTv = TextView(this).apply {
            text = "sergPlayer"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            includeFontPadding = false
            setPadding(dp(8), 0, dp(6), 0)
        }
        val versionTv = TextView(this).apply {
            text = resolveNumericVersion()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            includeFontPadding = false
            setPadding(0, 0, dp(4), 0)
            tag = "version_label"
        }

        statusTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            includeFontPadding = false
            setPadding(0, 0, dp(12), 0)
        }
        dateTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            includeFontPadding = false
            setPadding(0, 0, dp(10), 0)
        }
        clockTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            includeFontPadding = false
        }

        val centerNavRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
        }
        topNavButtons.clear()
        topNavEntries.forEachIndexed { idx, entry ->
            val btn = UiIcons.makeToolbarButton(
                this,
                label = getString(entry.labelRes),
                iconRes = entry.iconRes,
                heightDp = 32,
                selected = (entry.id == currentScreen),
                iconSizeDp = 15,
                padHdp = 9,
                textSizeSp = 12.5f,
            ).apply {
                background = ThemeEngine.topNavButtonSelector(this@MainActivity)
                (findViewWithTag<ImageView>(UiIcons.ICON_TAG)?.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = dp(4)
                styleTopNavButton(this, hasFocus = false, isSelected = (entry.id == currentScreen))
                setOnClickListener {
                    navigate(entry.id)
                }
                setOnFocusChangeListener { v, hasFocus ->
                    styleTopNavButton(v, hasFocus, v.isSelected)
                    if (!hasFocus) {
                        topBar.post {
                            if (topNavButtons.values.none { it.hasFocus() } && !profileTopBtn.hasFocus()) {
                                topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                            }
                        }
                    }
                }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> return@setOnKeyListener true
                            KeyEvent.KEYCODE_DPAD_LEFT -> if (idx == 0) return@setOnKeyListener true
                            KeyEvent.KEYCODE_DPAD_RIGHT -> if (idx == topNavEntries.lastIndex) {
                                if (profileTopBtn.visibility == View.VISIBLE) {
                                    profileTopBtn.requestFocus()
                                }
                                return@setOnKeyListener true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                                focusContentFirst()
                                return@setOnKeyListener true
                            }
                        }
                    }
                    false
                }
            }
            topNavButtons[entry.id] = btn
            centerNavRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                if (idx < topNavEntries.lastIndex) marginEnd = dp(5)
            })
        }

        profileTopDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ThemeEngine.tokens.accent)
            }
        }
        profileTopLabel = TextView(this).apply {
            tag = UiIcons.LABEL_TAG
            setTextColor(ThemeEngine.tokens.text2)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(120)
            includeFontPadding = false
        }
        profileTopBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ThemeEngine.topNavButtonSelector(this@MainActivity)
            setPadding(dp(9), 0, dp(9), 0)
            isFocusable = true
            isFocusableInTouchMode = false
            visibility = View.GONE
            addView(profileTopDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(6) })
            addView(profileTopLabel)
            setOnClickListener {
                ProfileDialogs.showProfileSwitcher(this@MainActivity, scope, initialManage = false) {
                    onProfileChanged()
                }
            }
            setOnFocusChangeListener { v, hasFocus ->
                styleTopNavButton(v, hasFocus, false)
                if (!hasFocus) {
                    topBar.post {
                        if (topNavButtons.values.none { it.hasFocus() } && !profileTopBtn.hasFocus()) {
                            topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        }
                    }
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT -> return@setOnKeyListener true
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            topNavButtons["search"]?.requestFocus()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                            focusContentFirst()
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
        }
        centerNavRow.addView(profileTopBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            marginStart = dp(8)
        })

        fun vCenteredLp(w: Int = ViewGroup.LayoutParams.WRAP_CONTENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
            LinearLayout.LayoutParams(w, h).apply { gravity = Gravity.CENTER_VERTICAL }

        topBar.addView(brandIcon, vCenteredLp(dp(22), dp(22)))
        topBar.addView(brandTitleTv, vCenteredLp())
        topBar.addView(versionTv, vCenteredLp())
        topBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        topBar.addView(centerNavRow, vCenteredLp())
        topBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        topBar.addView(statusTv, vCenteredLp())
        topBar.addView(dateTv, vCenteredLp())
        topBar.addView(clockTv, vCenteredLp())

        contentHost = FrameLayout(this).apply {
            isFocusable = false
        }

        // Prevent topBar from stealing initial window focus before contentHost finishes async loading
        topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS

        mainCol.addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        mainCol.addView(contentHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rootFrame.addView(mainCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        applyThemeToShell()
        setContentView(rootFrame)
    }

    private fun unlockTopBarFocus() {
        if (topBar.descendantFocusability == ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
            topBar.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    private fun focusTopMenu() {
        unlockTopBarFocus()
        val activeNavId = when (currentScreen) {
            "favorites", "history", "catalogs", "tv" -> "sources"
            else -> currentScreen
        }
        val target = topNavButtons[activeNavId] ?: topNavButtons["home"]
        target?.requestFocus()
    }

    private fun focusContentFirst(): Boolean {
        val focusables = FocusTrapDialog.collectFocusables(contentHost)
        if (focusables.isEmpty()) return false
        // Prefer the first RecyclerView item card/row if present so focus lands on content cards rather than sub-toolbars
        val firstRvItem = focusables.firstOrNull { v ->
            var p = v.parent
            var insideRv = false
            while (p != null && p !== contentHost) {
                if (p is RecyclerView) {
                    insideRv = true
                    break
                }
                p = p.parent
            }
            insideRv
        }
        (firstRvItem ?: focusables.first()).requestFocus()
        return true
    }

    private fun applyThemeToShell() {
        val t = ThemeEngine.tokens
        rootFrame.background = ThemeEngine.rootBackgroundDrawable(this)
        topBar.background = ThemeEngine.topbarDrawable(this)
        brandTitleTv.setTextColor(t.text)
        brandTitleTv.typeface = ThemeEngine.typeface(bold = true)
        topBar.findViewWithTag<TextView>("version_label")?.apply {
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface(bold = true)
        }
        statusTv.setTextColor(t.ok)
        statusTv.typeface = ThemeEngine.typeface()
        dateTv.setTextColor(t.text2)
        dateTv.typeface = ThemeEngine.typeface()
        clockTv.setTextColor(t.text)
        clockTv.typeface = ThemeEngine.typeface(bold = true)

        val activeNavId = when (currentScreen) {
            "favorites", "history", "catalogs", "tv" -> "sources"
            else -> currentScreen
        }
        topNavButtons.forEach { (id, btn) ->
            btn.background = ThemeEngine.topNavButtonSelector(this)
            btn.isSelected = (id == activeNavId)
            styleTopNavButton(btn, btn.hasFocus(), btn.isSelected)
        }
        if (::profileTopBtn.isInitialized) {
            profileTopBtn.background = ThemeEngine.topNavButtonSelector(this)
            styleTopNavButton(profileTopBtn, profileTopBtn.hasFocus(), false)
        }
    }

    private fun refreshProfileTopButton() {
        if (!::profileTopBtn.isInitialized) return
        scope.launch {
            val resp = CoreBridge.call("profiles.list")
            val (activeId, profiles) = ProfileDialogs.parseProfilesResponse(resp)
            if (profiles.size > 1) {
                val active = profiles.firstOrNull { it.id == activeId } ?: profiles.first()
                profileTopLabel.text = active.name
                profileTopDot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ProfileDialogs.parseColorSafe(active.color, ThemeEngine.tokens.accent))
                }
                profileTopBtn.visibility = View.VISIBLE
            } else {
                profileTopBtn.visibility = View.GONE
            }
        }
    }

    private fun onProfileChanged() {
        refreshProfileTopButton()
        scope.launch { refreshWatchProgress() }
        if (currentScreen == "settings") {
            navigate("settings", currentSettingsTab)
        } else {
            navigate(currentScreen)
        }
    }

    private fun maybeAutoSyncWebdav(force: Boolean = false) {
        if (webdavAutoSyncInFlight) return
        val now = System.currentTimeMillis()
        if (!force && now - lastWebdavAutoSyncAtMs < 60_000L) return
        scope.launch {
            val cfg = CoreBridge.optDataObject(CoreBridge.call("sync.webdavGetConfig"))
            val enabled = cfg.optBoolean("enabled", false)
            val auto = cfg.optBoolean("autoSync", false)
            val url = cfg.optString("url", "").trim()
            if (!enabled || !auto || url.isEmpty()) return@launch
            webdavAutoSyncInFlight = true
            lastWebdavAutoSyncAtMs = System.currentTimeMillis()
            try {
                val res = CoreBridge.call("sync.webdavRun")
                if (res.optBoolean("ok")) {
                    refreshProfileTopButton()
                    refreshWatchProgress()
                    if (currentScreen == "home") {
                        navigate("home")
                    }
                }
            } finally {
                webdavAutoSyncInFlight = false
            }
        }
    }

    private fun updateTopbarStatus() {
        val t = ThemeEngine.tokens
        val online = isOnline()
        statusTv.text = "● ${getString(if (online) R.string.status_online else R.string.status_offline)}"
        statusTv.setTextColor(if (online) t.ok else t.danger)

        val now = Date()
        val tz = UiScaleHelper.resolveTimeZone(this, timezoneOffset)
        val loc = LanguageManager.activeLocale(this)
        val dFmt = SimpleDateFormat("EEE, d MMM", loc).apply { timeZone = tz }
        val tFmt = SimpleDateFormat("HH:mm", loc).apply { timeZone = tz }
        dateTv.text = dFmt.format(now)
        clockTv.text = tFmt.format(now)
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    // ─── Navigation ─────────────────────────────────────────────────────────

    private fun makeHomeCallbacks() = HomeShowcaseView.Callbacks(
        onOpenItem = { item, siblings, categoryLabel ->
            handleItemClick(item, siblings, overrideCategoryLabel = categoryLabel)
        },
        onOpenFeed = { rowId, label ->
            when (rowId) {
                "local:watched" -> navigate("history")
                "local:favorites" -> navigate("favorites")
                else -> {
                    val feedUrl = "novinki://feed/${java.net.URLEncoder.encode(rowId, "UTF-8")}"
                    openCatalogPage(
                        url = feedUrl,
                        titleFallback = label,
                        sourceType = "auto",
                        isRoot = false,
                        forceListView = false,
                        openerView = resolvePortalMode(feedUrl),
                        categoryLabel = label,
                    )
                }
            }
        },
        onOpenWatched = { item -> openWatchedItem(item) },
        onOpenSearch = { navigate("search") },
        onOpenSources = { navigate("sources") },
        onOpenGenre = { targetUrl, label ->
            if (targetUrl.startsWith("novinki://", ignoreCase = true)) {
                openCatalogPage(
                    url = targetUrl,
                    titleFallback = label,
                    sourceType = "auto",
                    isRoot = false,
                    forceListView = false,
                    openerView = resolvePortalMode(targetUrl),
                    categoryLabel = label,
                )
            } else {
                runGlobalSearch(targetUrl, categoryLabel = label)
            }
        },
        onToggleFavorite = { item, done -> toggleFavorite(item) { done() } },
        onSettingsChanged = { loadAppSettings() },
        onRequestTopMenu = { focusTopMenu() },
    )

    private fun navigate(screen: String, settingsTab: String = "root", favCategory: String = "all") {
        navGeneration++
        val normalizedScreen = if (screen == "catalogs") "sources" else screen
        if ((normalizedScreen == "favorites" || normalizedScreen == "history") &&
            (currentScreen == "home" || currentScreen == "sources")
        ) {
            savedListParentScreen = currentScreen
        }
        // Re-Lock topBar focus transiently during screen switch so Android NEVER auto-focuses a top menu tab instead of content!
        topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        releaseTorrentIfAny(currentPageEntry?.activeTorrentHash)
        pageBackStack.forEach { releaseTorrentIfAny(it.activeTorrentHash) }
        pageBackStack.clear()
        currentPageEntry = null
        currentScreen = normalizedScreen
        currentSettingsTab = if (normalizedScreen == "settings") settingsTab else "root"
        if (normalizedScreen != "settings") settingsBackHandler = null
        if (normalizedScreen != "search") onVoiceTextRecognized = null
        val activeNavId = when (normalizedScreen) {
            "favorites", "history", "tv" -> "sources"
            else -> normalizedScreen
        }
        topNavButtons.forEach { (id, v) ->
            v.isSelected = (id == activeNavId)
            styleTopNavButton(v, v.hasFocus(), v.isSelected)
        }
        contentHost.removeAllViews()
        val view = when (normalizedScreen) {
            "home" -> HomeShowcaseView.build(this, scope, appSettings, makeHomeCallbacks())
            "tv" -> TvScreen.build(
                this,
                scope,
                catalogFontScale,
                timezoneOffset,
                onPlayChannel = { ch, chs -> startPlayback(ch, chs, null) },
                onToggleFavorite = { ch, done -> toggleFavorite(ch, done) },
                onOpenSources = { navigate("sources") },
            )
            "sources" -> SourcesParsersView.build(
                activity = this,
                scope = scope,
                onOpenSource = { url, name, type -> openCatalogPage(url, name, type, isRoot = true) },
                onOpenFavorites = { cat -> navigate("favorites", favCategory = cat) },
                onRequestTopMenu = { focusTopMenu() },
                onSourcesChanged = { loadAppSettings() },
            )
            "search" -> buildSearchView()
            "history" -> buildSavedListView(isFavorites = false)
            "favorites" -> buildSavedListView(isFavorites = true, initialFavTab = favCategory)
            "settings" -> SettingsScreens.build(
                activity = this,
                scope = scope,
                initialTab = settingsTab,
                onRequestTopMenu = { focusTopMenu() },
                onTabChanged = { newTab -> currentSettingsTab = newTab },
                onRegisterBackHandler = { h -> settingsBackHandler = h },
                onUiScaleChanged = { recreate() },
                onLanguageChanged = { recreate() },
                onPickLocalFile = { cb -> launchParserFilePicker(cb) },
                onSettingsChanged = { loadAppSettings() },
            )
            else -> HomeShowcaseView.build(this, scope, appSettings, makeHomeCallbacks())
        }
        contentHost.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ─── Portal / Catalog Screen ────────────────────────────────────────────

    private fun hasActiveTorrentInUi(): Boolean =
        !currentPageEntry?.activeTorrentHash.isNullOrEmpty() ||
            pageBackStack.any { it.activeTorrentHash.isNotEmpty() } ||
            pendingExternalHash.isNotEmpty()

    private fun stopSeedpipeIfIdle() {
        if (!hasActiveTorrentInUi()) {
            SeedpipeService.stop(this)
        }
    }

    private fun releaseTorrentIfAny(hash: String?) {
        if (!hash.isNullOrEmpty()) {
            scope.launch { CoreBridge.call("torrent.remove", JSONObject().put("infoHash", hash)) }
        }
        stopSeedpipeIfIdle()
    }

    private suspend fun refreshWatchProgress(): Map<String, Float> {
        val histArr = CoreBridge.optDataArray(CoreBridge.call("history.list", JSONObject().put("limit", 120)))
        val map = mutableMapOf<String, Float>()
        for (i in 0 until histArr.length()) {
            val rec = histArr.optJSONObject(i) ?: continue
            val pos = rec.optLong("positionMs", 0L)
            val dur = rec.optLong("durationMs", 0L)
            val frac = if (dur > 0L && pos > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            else if (pos > 15_000L) 0.15f else 0f
            if (frac <= 0f) continue
            val key = rec.optString("key")
            if (key.isNotEmpty()) map[key] = maxOf(map[key] ?: 0f, frac)
            val it = rec.optJSONObject("item")
            if (it != null) {
                val id = it.optString("id")
                val url = it.optString("url")
                val cUrl = rec.optString("cardUrl", "").ifBlank { it.optString("cardUrl", "") }
                val nk = favoriteNameKey(it.optString("name", ""))
                if (id.isNotEmpty()) map[id] = maxOf(map[id] ?: 0f, frac)
                if (url.isNotEmpty()) map[url] = maxOf(map[url] ?: 0f, frac)
                if (cUrl.isNotEmpty()) map[cUrl] = maxOf(map[cUrl] ?: 0f, frac)
                if (nk.isNotEmpty()) map["name:$nk"] = maxOf(map["name:$nk"] ?: 0f, frac)
            }
        }
        cachedProgressMap = map
        return map
    }

    private fun buildBreadcrumbs(currentTitle: String): List<Pair<String, () -> Unit>> {
        val out = mutableListOf<Pair<String, () -> Unit>>()
        val cat = pageBackStack.firstOrNull()?.categoryLabel?.ifBlank { null }
            ?: currentPageEntry?.categoryLabel?.ifBlank { null }
        val isRootVitrineFeed = pageBackStack.isEmpty() && currentPageEntry?.url?.let { u ->
            u.startsWith("novinki://feed/", ignoreCase = true) || u.startsWith("novinki://search", ignoreCase = true)
        } == true
        if (cat != null && !isRootVitrineFeed && pageBackStack.firstOrNull()?.title != cat) {
            out.add(cat to { navigate(currentScreen) })
        }
        pageBackStack.forEachIndexed { idx, entry ->
            val lbl = entry.title.ifBlank { entry.categoryLabel }.ifBlank { "…" }
            if (out.lastOrNull()?.first != lbl) {
                out.add(lbl to { jumpBackToIndex(idx) })
            }
        }
        if (currentTitle.isNotBlank() && out.lastOrNull()?.first != currentTitle) {
            out.add(currentTitle to {})
        }
        return out
    }

    private fun jumpBackToIndex(targetIdx: Int) {
        if (targetIdx !in pageBackStack.indices) return
        releaseTorrentIfAny(currentPageEntry?.activeTorrentHash)
        while (pageBackStack.lastIndex > targetIdx) {
            val dropped = pageBackStack.removeAt(pageBackStack.lastIndex)
            releaseTorrentIfAny(dropped.activeTorrentHash)
        }
        val prev = pageBackStack.removeAt(pageBackStack.lastIndex)
        restoreOrReloadEntry(prev)
    }

    private fun restoreOrReloadEntry(entry: PageHistoryEntry, synchronous: Boolean = false) {
        currentPageEntry = entry
        val snap = entry.snapshotItems
        if (snap != null) {
            if (synchronous) {
                renderPortal(
                    title = entry.title,
                    url = entry.url,
                    sourceType = entry.sourceType,
                    items = snap,
                    nextUrl = entry.snapshotNextUrl,
                    forceList = entry.forceList,
                    desc = entry.description,
                    poster = entry.poster,
                    card = entry.snapshotCard,
                    warnings = entry.snapshotWarnings,
                    sorts = entry.snapshotSorts,
                    sort = entry.snapshotSort,
                    sortParam = entry.snapshotSortParam,
                    sortToggle = entry.snapshotSortToggle,
                    controls = entry.snapshotControls,
                    pageEpgUrl = entry.snapshotEpgUrl,
                    initialGroup = entry.snapshotGroup,
                    initialSortAsc = entry.snapshotSortAsc,
                    initialFocusIndex = entry.snapshotFocusIdx,
                    initialSimilarItems = entry.snapshotSimilarItems,
                )
            } else {
                scope.launch {
                    refreshWatchProgress()
                    renderPortal(
                        title = entry.title,
                        url = entry.url,
                        sourceType = entry.sourceType,
                        items = snap,
                        nextUrl = entry.snapshotNextUrl,
                        forceList = entry.forceList,
                        desc = entry.description,
                        poster = entry.poster,
                        card = entry.snapshotCard,
                        warnings = entry.snapshotWarnings,
                        sorts = entry.snapshotSorts,
                        sort = entry.snapshotSort,
                        sortParam = entry.snapshotSortParam,
                        sortToggle = entry.snapshotSortToggle,
                        controls = entry.snapshotControls,
                        pageEpgUrl = entry.snapshotEpgUrl,
                        initialGroup = entry.snapshotGroup,
                        initialSortAsc = entry.snapshotSortAsc,
                        initialFocusIndex = entry.snapshotFocusIdx,
                        initialSimilarItems = entry.snapshotSimilarItems,
                    )
                }
            }
            return
        }
        openCatalogPage(
            url = entry.url,
            titleFallback = entry.title,
            sourceType = entry.sourceType,
            isRoot = entry.isRoot,
            forceListView = entry.forceList,
            pageDescription = entry.description,
            pagePoster = entry.poster,
            pushHistory = false,
            openerView = entry.openerView,
            categoryLabel = entry.categoryLabel,
            cardOrigin = entry.cardOrigin,
        )
    }

    private fun openCatalogPage(
        url: String,
        titleFallback: String,
        sourceType: String = "auto",
        isRoot: Boolean = false,
        forceListView: Boolean = false,
        pageDescription: String = "",
        pagePoster: String = "",
        pushHistory: Boolean = true,
        refresh: Boolean = false,
        openerView: String = catalogMode,
        categoryLabel: String = "",
        cardOrigin: UiCardOrigin? = null,
    ) {
        if (pushHistory) {
            currentPageEntry?.let { pageBackStack.add(it) }
        }
        val entry = PageHistoryEntry(
            url = url,
            title = titleFallback,
            sourceType = sourceType,
            isRoot = isRoot,
            forceList = forceListView,
            description = pageDescription,
            poster = pagePoster,
            openerView = openerView,
            categoryLabel = categoryLabel.ifBlank { currentPageEntry?.categoryLabel.orEmpty() },
            cardOrigin = cardOrigin ?: currentPageEntry?.cardOrigin,
        )
        topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        currentPageEntry = entry
        contentHost.removeAllViews()
        val loadingView = buildCatalogLoadingView(getString(R.string.common_loading))
        val loadingMsgTv = loadingView.findViewWithTag<TextView>("loading_msg")
        contentHost.addView(loadingView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        scope.launch {
            try {
                refreshWatchProgress()
                val payload = JSONObject()
                    .put("url", url)
                    .put("root", isRoot)
                    .put("sourceType", sourceType)
                    .put("refresh", refresh)
                val resp = CoreBridge.call("catalog.load", payload)
                if (currentPageEntry !== entry) return@launch // user pressed Back while loading
                if (!resp.optBoolean("ok")) {
                    loadingView.findViewWithTag<View>("loading_bar")?.visibility = View.GONE
                    loadingMsgTv?.text = "${getString(R.string.common_error)}: ${resp.optString("error")}"
                    return@launch
                }
                val page = CoreBridge.optDataObject(resp)
                val isVitrineFeed = url.startsWith("novinki://feed/", ignoreCase = true) ||
                    url.startsWith("novinki://search", ignoreCase = true)
                val title = if (isVitrineFeed && titleFallback.isNotBlank()) {
                    titleFallback
                } else {
                    page.optString("title").ifBlank { titleFallback }
                }
                val items = UiMediaItem.listFromJson(page.optJSONArray("items") ?: JSONArray())
                val nextUrl = page.optString("nextPageUrl", "").takeIf { it.isNotEmpty() && it != "null" }
                // Honor parser-provided forceList (e.g. TorrentKino sets forceList ONLY on release pages, NOT catalog!)
                val pageForceList = forceListView || page.optBoolean("forceList", false)
                val desc = page.optString("description", pageDescription).ifBlank { pageDescription }
                val poster = page.optString("logo", pagePoster).ifBlank { pagePoster }
                val card = UiCardContext.fromJson(page.optJSONObject("card"))
                val sorts = UiSortOption.listFromJson(page.optJSONArray("sorts"))
                val sort = page.optString("sort", "")
                val sortParam = page.optString("sortParam", "sort").ifBlank { "sort" }
                val sortToggle = page.optBoolean("sortToggle", false)
                val controls = UiPortalControl.listFromJson(page.optJSONArray("controls"))
                val warnArr = page.optJSONArray("warnings")
                val warnings = if (warnArr != null) (0 until warnArr.length()).mapNotNull { warnArr.optString(it).takeIf(String::isNotBlank) } else emptyList()

                val pageEpgUrl = page.optString("epgUrl", "")

                // Exact webOS prokladka auto-play rule (Portal.tsx lines 680-708 + AGENTS.md):
                // A non-card page whose only item is a playable movie auto-plays straight away
                // unless `directPlay === false && (openerView === 'grid' || keepInList === true)`.
                val only = if (card == null && items.size == 1 && items[0].kind == "movie") items[0] else null
                val keepPage = only != null && only.directPlay == false && (openerView == "grid" || only.keepInList)
                if (only != null && !keepPage) {
                    val origin = entry.cardOrigin
                    val enrichedLogo = origin?.poster?.takeIf { it.isNotEmpty() && only.logo.isEmpty() } ?: only.logo
                    val enrichedRaw = JSONObject(only.raw.toString()).apply {
                        if (enrichedLogo.isNotEmpty()) put("logo", enrichedLogo)
                        if (!origin?.cardUrl.isNullOrEmpty()) put("cardUrl", origin!!.cardUrl)
                        put("pageUrl", url)
                    }
                    val enrichedOnly = UiMediaItem.fromJson(enrichedRaw)
                    // Restore previous page SYNCHRONOUSLY before launching playback so Back never races a prokladka!
                    if (pageBackStack.isNotEmpty()) {
                        val prev = pageBackStack.removeAt(pageBackStack.lastIndex)
                        restoreOrReloadEntry(prev, synchronous = true)
                    } else {
                        currentPageEntry = null
                        navigate(currentScreen)
                    }
                    startPlayback(enrichedOnly, listOf(enrichedOnly), origin)
                    return@launch
                }

                currentPageEntry = entry.copy(
                    title = title,
                    forceList = pageForceList,
                    description = desc,
                    poster = poster,
                    snapshotItems = items,
                    snapshotCard = card,
                    snapshotNextUrl = nextUrl,
                    snapshotWarnings = warnings,
                    snapshotSorts = sorts,
                    snapshotSort = sort,
                    snapshotSortParam = sortParam,
                    snapshotSortToggle = sortToggle,
                    snapshotControls = controls,
                    snapshotEpgUrl = pageEpgUrl,
                )
                renderPortal(
                    title, url, sourceType, items, nextUrl, pageForceList, desc, poster, card,
                    warnings = warnings, sorts = sorts, sort = sort, sortParam = sortParam, sortToggle = sortToggle,
                    controls = controls, pageEpgUrl = pageEpgUrl,
                )
            } catch (e: Throwable) {
                android.util.Log.e("MainActivity", "openCatalogPage($url) failed", e)
                if (currentPageEntry === entry) {
                    loadingView.findViewWithTag<View>("loading_bar")?.visibility = View.GONE
                    loadingMsgTv?.text = "${getString(R.string.common_error)}: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    private fun renderPortal(
        title: String,
        url: String,
        sourceType: String,
        items: List<UiMediaItem>,
        nextUrl: String?,
        forceList: Boolean,
        desc: String,
        poster: String,
        card: UiCardContext? = null,
        warnings: List<String> = emptyList(),
        sorts: List<UiSortOption> = emptyList(),
        sort: String = "",
        sortParam: String = "sort",
        sortToggle: Boolean = false,
        controls: List<UiPortalControl> = emptyList(),
        pageEpgUrl: String = "",
        initialGroup: String = "",
        initialSortAsc: Boolean = true,
        initialFocusIndex: Int = 0,
        initialSimilarItems: List<UiMediaItem> = emptyList(),
        targetHost: FrameLayout = contentHost,
        showTopHeader: Boolean = true,
        customRequestTopMenu: (() -> Unit)? = null,
        customRefresh: (() -> Unit)? = null,
        allowDeleteItem: Boolean = false,
        onDeleteItem: ((UiMediaItem, () -> Unit) -> Unit)? = null,
        customItemClick: ((UiMediaItem, List<UiMediaItem>) -> Unit)? = null,
    ) {
        topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        targetHost.removeAllViews()
        val activeEntry = currentPageEntry
        val v = PortalScreen.build(
            this,
            scope,
            PortalScreen.Config(
                title = title,
                url = url,
                sourceType = sourceType,
                items = items,
                nextPageUrl = nextUrl,
                forceList = forceList,
                pageDescription = desc,
                pagePoster = poster,
                catalogMode = resolvePortalMode(url),
                catalogFontScale = catalogFontScale,
                descriptionFontScale = descriptionFontScale,
                descriptionPosterScale = descriptionPosterScale,
                tileScale = tileScale,
                timezoneOffset = timezoneOffset,
                warnings = warnings,
                breadcrumbs = buildBreadcrumbs(title),
                card = card,
                sorts = sorts,
                sort = sort,
                sortParam = sortParam,
                sortToggle = sortToggle,
                controls = controls,
                pageEpgUrl = pageEpgUrl,
                watchProgressByKey = cachedProgressMap,
                initialGroup = initialGroup,
                initialSortAsc = initialSortAsc,
                initialFocusIndex = initialFocusIndex,
                initialSimilarItems = initialSimilarItems,
                allowDeleteItem = allowDeleteItem,
                showTopHeader = showTopHeader,
            ),
            PortalScreen.Callbacks(
                onBack = { goBackInsideApp() },
                onNavigateUrl = { targetUrl, targetTitle, replace ->
                    openCatalogPage(
                        url = targetUrl,
                        titleFallback = targetTitle.ifBlank { title },
                        sourceType = "auto",
                        isRoot = false,
                        forceListView = false,
                        pushHistory = !replace,
                        openerView = catalogMode,
                    )
                },
                onRefresh = {
                    if (customRefresh != null) {
                        customRefresh()
                    } else if (activeEntry?.activeTorrentHash?.isNotEmpty() == true) {
                        restoreOrReloadEntry(activeEntry)
                    } else {
                        openCatalogPage(
                            url, title, sourceType,
                            isRoot = activeEntry?.isRoot ?: false,
                            forceListView = forceList,
                            pageDescription = desc,
                            pagePoster = poster,
                            pushHistory = false,
                            refresh = true,
                            openerView = activeEntry?.openerView ?: catalogMode,
                        )
                    }
                },
                onItemClick = { item, siblings ->
                    if (customItemClick != null) customItemClick(item, siblings)
                    else handleItemClick(item, siblings)
                },
                onToggleFavorite = { item, done -> toggleFavorite(item, done) },
                onDeleteItem = onDeleteItem,
                onFindMore = { active ->
                    val q = active?.cleanTitle ?: title
                    runCardSearch(q, active?.kpId, active?.year, origTitle = active?.origTitle, country = active?.country, kind = active?.kind)
                },
                onSearchQuery = { q -> runGlobalSearch(q) },
                onModeChanged = { newMode ->
                    UiScaleHelper.setRememberedPortalMode(this@MainActivity, url, newMode)
                    persistScales(mode = newMode)
                },
                onScalesChanged = { c, d, p, ts -> persistScales(catFont = c, descFont = d, posterScale = p, tScale = ts) },
                onRequestTopMenu = { (customRequestTopMenu ?: ::focusTopMenu)() },
                onStateSnapshot = { snapItems, snapNext, grp, asc, focusIdx, simItems, updatedCardMeta ->
                    if (currentPageEntry === activeEntry || currentPageEntry?.url == url) {
                        currentPageEntry?.snapshotItems = snapItems
                        currentPageEntry?.snapshotNextUrl = snapNext
                        currentPageEntry?.snapshotCard = if (card != null && updatedCardMeta != null) card.copy(meta = updatedCardMeta) else card
                        currentPageEntry?.snapshotGroup = grp
                        currentPageEntry?.snapshotSortAsc = asc
                        currentPageEntry?.snapshotFocusIdx = focusIdx
                        currentPageEntry?.snapshotSimilarItems = simItems
                    }
                },
                onOpenSimilarCard = { simItem ->
                    openCatalogPage(
                        url = simItem.url,
                        titleFallback = simItem.cleanTitle,
                        sourceType = "auto",
                        isRoot = false,
                        forceListView = true,
                        pageDescription = simItem.description,
                        pagePoster = simItem.logo,
                        openerView = "list",
                        categoryLabel = getString(R.string.home_row_humor),
                    )
                },
                onPlayTrailers = { trailers, meta ->
                    playTrailersInPlayer(trailers, meta)
                },
            ),
        )
        targetHost.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ─── Search (Google-style: single bar above center + Find button -> docks to top with results below) ───

    private fun buildSearchView(): View {
        val t = ThemeEngine.tokens
        val gen = navGeneration
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }

        val topSpacer = View(this)
        val bottomSpacer = View(this)

        val searchBarOuter = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val inputWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ThemeEngine.panelDrawable(this@MainActivity, elevated = true)
            setPadding(dp(14), dp(4), dp(14), dp(4))
        }
        val searchLeadIcon = UiIcons.makeIconView(this, R.drawable.ic_ui_search, 18, t.text3)

        lateinit var triggerSearch: () -> Unit
        lateinit var btnVoice: FrameLayout
        val resultsHost = FrameLayout(this).apply {
            visibility = View.GONE
        }
        val searchHistoryWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val searchHistoryList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val searchEt = EditText(this).apply {
            setText(lastSearchQuery)
            setSelection(text.length)
            hint = getString(R.string.common_search_hint)
            setTextColor(t.text)
            setHintTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = null
            isSingleLine = true
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(10), dp(8), dp(6), dp(8))
            setOnFocusChangeListener { _, hasFocus ->
                inputWrap.background = if (hasFocus) {
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(t.bg1)
                        cornerRadius = dp(10).toFloat()
                        setStroke(dp(2).coerceAtLeast(2), t.accent)
                    }
                } else {
                    ThemeEngine.panelDrawable(this@MainActivity, elevated = true)
                }
                UiIcons.tintIcon(searchLeadIcon, if (hasFocus) t.accent else t.text3)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(windowToken, 0)
                    triggerSearch()
                    true
                } else false
            }
            setOnClickListener {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            focusTopMenu()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            if (selectionStart <= 0) return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (selectionEnd >= text.length) {
                                btnVoice.requestFocus()
                                return@setOnKeyListener true
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (resultsHost.visibility == View.VISIBLE) {
                                val focusables = FocusTrapDialog.collectFocusables(resultsHost)
                                val firstCard = focusables.firstOrNull { v ->
                                    var p = v.parent
                                    var inRv = false
                                    while (p != null && p !== resultsHost) {
                                        if (p is RecyclerView) { inRv = true; break }
                                        p = p.parent
                                    }
                                    inRv
                                } ?: focusables.firstOrNull()
                                if (firstCard != null) {
                                    firstCard.requestFocus()
                                    return@setOnKeyListener true
                                }
                            } else if (searchHistoryWrap.visibility == View.VISIBLE) {
                                val firstHist = FocusTrapDialog.collectFocusables(searchHistoryList).firstOrNull()
                                if (firstHist != null) {
                                    firstHist.requestFocus()
                                    return@setOnKeyListener true
                                }
                            }
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.hideSoftInputFromWindow(windowToken, 0)
                            triggerSearch()
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
        }

        inputWrap.addView(searchLeadIcon, LinearLayout.LayoutParams(dp(18), dp(18)))
        inputWrap.addView(searchEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        btnVoice = UiIcons.makeIconOnlyButton(
            this,
            iconRes = R.drawable.ic_ui_mic,
            widthDp = 44,
            heightDp = 44,
            iconSizeDp = 19,
            contentDesc = getString(R.string.search_voice_btn),
        ).apply {
            setOnClickListener {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(searchEt.windowToken, 0)
                startVoiceSearch()
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> { focusTopMenu(); return@setOnKeyListener true }
                        KeyEvent.KEYCODE_DPAD_LEFT -> { searchEt.requestFocus(); return@setOnKeyListener true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> return@setOnKeyListener true
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (resultsHost.visibility == View.VISIBLE) {
                                FocusTrapDialog.collectFocusables(resultsHost).firstOrNull()?.requestFocus()
                            } else if (searchHistoryWrap.visibility == View.VISIBLE) {
                                FocusTrapDialog.collectFocusables(searchHistoryList).firstOrNull()?.requestFocus()
                            }
                            return@setOnKeyListener true
                        }
                    }
                }
                false
            }
        }

        val statusMsgTv = TextView(this).apply {
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(16), dp(8), dp(8))
            visibility = View.GONE
        }

        val searchProgressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = ThemeEngine.panelDrawable(this@MainActivity, elevated = true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
        }
        val searchProgressBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                progressTintList = ColorStateList.valueOf(t.accent)
                progressBackgroundTintList = ColorStateList.valueOf(t.surface3)
            } else {
                progressDrawable?.setColorFilter(t.accent, android.graphics.PorterDuff.Mode.SRC_IN)
            }
        }
        val searchProgressTitleTv = TextView(this).apply {
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        }
        val searchProgressSubTv = TextView(this).apply {
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        searchProgressBox.addView(searchProgressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)))
        searchProgressBox.addView(searchProgressTitleTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        searchProgressBox.addView(searchProgressSubTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val histHdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(14), dp(4), dp(6))
        }
        val histTitleTv = TextView(this).apply {
            text = getString(R.string.search_history_title)
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        val histClearBtn = FocusTrapDialog.makeButton(this, getString(R.string.search_history_clear)).apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                scope.launch {
                    CoreBridge.call("searchHistory.clear", JSONObject())
                    searchHistoryList.removeAllViews()
                    searchHistoryWrap.visibility = View.GONE
                    searchEt.requestFocus()
                }
            }
        }
        histHdr.addView(histTitleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        histHdr.addView(histClearBtn)
        val histScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            isFocusable = false
            addView(searchHistoryList)
        }
        searchHistoryWrap.addView(histHdr)
        searchHistoryWrap.addView(histScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        fun refreshSearchHistoryList() {
            scope.launch {
                val arr = CoreBridge.optDataArray(CoreBridge.call("searchHistory.list", JSONObject().put("limit", 15)))
                if (navGeneration != gen || currentScreen != "search") return@launch
                searchHistoryList.removeAllViews()
                if (arr.length() == 0 || resultsHost.visibility == View.VISIBLE || searchProgressBox.visibility == View.VISIBLE) {
                    searchHistoryWrap.visibility = View.GONE
                    return@launch
                }
                for (i in 0 until arr.length()) {
                    val hQuery = arr.optString(i).trim()
                    if (hQuery.isEmpty()) continue
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        isFocusable = true
                        isClickable = true
                        background = ThemeEngine.cardSelector(this@MainActivity)
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                    }
                    val ic = UiIcons.makeIconView(this@MainActivity, R.drawable.ic_ui_search, 15, t.text3)
                    val tv = TextView(this@MainActivity).apply {
                        text = hQuery
                        setTextColor(t.text)
                        typeface = ThemeEngine.typeface()
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(10), 0, 0, 0)
                    }
                    row.addView(ic, LinearLayout.LayoutParams(dp(15), dp(15)))
                    row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    row.setOnClickListener {
                        searchEt.setText(hQuery)
                        searchEt.setSelection(hQuery.length)
                        triggerSearch()
                    }
                    row.setOnLongClickListener {
                        scope.launch {
                            CoreBridge.call("searchHistory.delete", JSONObject().put("query", hQuery))
                            refreshSearchHistoryList()
                        }
                        true
                    }
                    if (i == 0) {
                        row.setOnKeyListener { _, keyCode, event ->
                            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                                searchEt.requestFocus()
                                return@setOnKeyListener true
                            }
                            false
                        }
                    }
                    searchHistoryList.addView(
                        row,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(4)
                        },
                    )
                }
                searchHistoryWrap.visibility = if (searchHistoryList.childCount > 0) View.VISIBLE else View.GONE
            }
        }

        fun applyDockedLayout(dockedTop: Boolean) {
            if (dockedTop) {
                // Dock search bar right at the very top with results filling below!
                topSpacer.visibility = View.GONE
                bottomSpacer.visibility = View.GONE
                statusMsgTv.visibility = View.GONE
                searchHistoryWrap.visibility = View.GONE
                resultsHost.visibility = View.VISIBLE
                searchBarOuter.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
                searchProgressBox.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
                inputWrap.layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                    marginEnd = dp(8)
                }
            } else {
                // Centered Google landing layout slightly above vertical center (~30% from top)
                topSpacer.visibility = View.VISIBLE
                bottomSpacer.visibility = View.VISIBLE
                resultsHost.visibility = View.GONE
                searchBarOuter.layoutParams = LinearLayout.LayoutParams(dp(640), ViewGroup.LayoutParams.WRAP_CONTENT)
                searchProgressBox.layoutParams = LinearLayout.LayoutParams(dp(640), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
                searchHistoryWrap.layoutParams = LinearLayout.LayoutParams(dp(640), 0, 0.70f)
                inputWrap.layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                    marginEnd = dp(8)
                }
            }
        }

        fun renderSearchResults(
            query: String,
            items: List<UiMediaItem>,
            controller: PortalScreen.ExternalController? = null,
        ) {
            applyDockedLayout(dockedTop = true)
            resultsHost.removeAllViews()
            val portalView = PortalScreen.build(
                this,
                scope,
                PortalScreen.Config(
                    title = query,
                    url = "search://$query",
                    sourceType = "auto",
                    items = items,
                    nextPageUrl = null,
                    forceList = false,
                    pageDescription = "",
                    pagePoster = "",
                    catalogMode = resolvePortalMode("search://$query"),
                    catalogFontScale = catalogFontScale,
                    descriptionFontScale = descriptionFontScale,
                    descriptionPosterScale = descriptionPosterScale,
                    tileScale = tileScale,
                    timezoneOffset = timezoneOffset,
                    watchProgressByKey = cachedProgressMap,
                    showTopHeader = false,
                ),
                PortalScreen.Callbacks(
                    onBack = { goBackInsideApp() },
                    onRefresh = { triggerSearch() },
                    onItemClick = { item, siblings -> handleItemClick(item, siblings, overrideCategoryLabel = getString(R.string.nav_search)) },
                    onToggleFavorite = { item, done -> toggleFavorite(item, done) },
                    onFindMore = { active ->
                        val q = active?.cleanTitle ?: query
                        runCardSearch(q, active?.kpId, active?.year, origTitle = active?.origTitle, country = active?.country, kind = active?.kind)
                    },
                    onSearchQuery = { q ->
                        searchEt.setText(q)
                        searchEt.setSelection(q.length)
                        triggerSearch()
                    },
                    onModeChanged = { newMode ->
                        UiScaleHelper.setRememberedPortalMode(this@MainActivity, "search://$query", newMode)
                        persistScales(mode = newMode)
                    },
                    onScalesChanged = { c, d, p, ts -> persistScales(catFont = c, descFont = d, posterScale = p, tScale = ts) },
                    onRequestTopMenu = { searchEt.requestFocus() },
                ),
                externalController = controller,
            )
            resultsHost.addView(portalView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        var searchRunSeq = 0
        triggerSearch = {
            val q = searchEt.text.toString().trim()
            if (q.isNotEmpty()) {
                val runId = ++searchRunSeq
                lastSearchQuery = q
                lastSearchResults = null
                applyDockedLayout(dockedTop = false)
                searchHistoryWrap.visibility = View.GONE
                statusMsgTv.visibility = View.GONE
                searchProgressBar.isIndeterminate = false
                searchProgressBar.progress = 2
                searchProgressTitleTv.text = getString(R.string.search_progress_preparing, q)
                searchProgressSubTv.text = getString(R.string.search_progress_found, 0)
                searchProgressBox.visibility = View.VISIBLE

                scope.launch {
                    refreshWatchProgress()
                    CoreBridge.call("searchHistory.add", JSONObject().put("query", q))
                    val settingsObj = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
                    val timeoutSec = settingsObj.optInt("timeoutSec", 15).coerceIn(5, 25)
                    val perSearcherTimeoutMs = timeoutSec * 1000L

                    val searchers = CoreBridge.optDataArray(CoreBridge.call("catalog.listCardSearchers", JSONObject()))
                    if (navGeneration != gen || currentScreen != "search" || runId != searchRunSeq) return@launch

                    val accumulated = mutableListOf<UiMediaItem>()
                    val seenKeys = mutableSetOf<String>()
                    val timedOutSources = mutableListOf<String>()
                    var portalController: PortalScreen.ExternalController? = null

                    if (searchers.length() == 0) {
                        searchProgressBar.isIndeterminate = true
                        val arr = kotlinx.coroutines.withTimeoutOrNull(perSearcherTimeoutMs * 2) {
                            CoreBridge.optDataArray(CoreBridge.call("catalog.search", JSONObject().put("query", q)))
                        }
                        if (navGeneration != gen || currentScreen != "search" || runId != searchRunSeq) return@launch
                        if (arr != null) {
                            accumulated.addAll(UiMediaItem.listFromJson(arr))
                        }
                        if (accumulated.isNotEmpty()) {
                            portalController = PortalScreen.ExternalController()
                            renderSearchResults(q, accumulated.toList(), portalController)
                        }
                    } else {
                        val total = searchers.length()
                        val queryObj = JSONObject().put("title", q).put("query", q)
                        for (i in 0 until total) {
                            if (navGeneration != gen || currentScreen != "search" || runId != searchRunSeq) return@launch
                            val sObj = searchers.optJSONObject(i) ?: continue
                            val sid = sObj.optString("id")
                            val sName = sObj.optString("name", sid)
                            val startPct = ((i * 100) / total).coerceIn(2, 99)
                            searchProgressBar.progress = startPct
                            searchProgressTitleTv.text = getString(R.string.search_progress_source, q, sName, i + 1, total, startPct)

                            val oneResp = kotlinx.coroutines.withTimeoutOrNull(perSearcherTimeoutMs) {
                                CoreBridge.call(
                                    "catalog.cardSearchOne",
                                    JSONObject().put("searcherId", sid).put("query", queryObj),
                                )
                            }
                            if (navGeneration != gen || currentScreen != "search" || runId != searchRunSeq) return@launch

                            if (oneResp == null || !oneResp.optBoolean("ok", true)) {
                                timedOutSources.add(sName)
                            } else {
                                val incoming = UiMediaItem.listFromJson(CoreBridge.optDataArray(oneResp))
                                val fresh = mutableListOf<UiMediaItem>()
                                for (it in incoming) {
                                    if (it.url.isEmpty()) continue
                                    val key = it.url.lowercase()
                                    if (seenKeys.add(key)) {
                                        accumulated.add(it)
                                        fresh.add(it)
                                    }
                                }
                                if (fresh.isNotEmpty()) {
                                    if (portalController == null) {
                                        portalController = PortalScreen.ExternalController()
                                        renderSearchResults(q, accumulated.toList(), portalController)
                                    } else {
                                        portalController?.appendItems(fresh)
                                    }
                                }
                            }

                            val donePct = (((i + 1) * 100) / total).coerceIn(1, 100)
                            searchProgressBar.progress = donePct
                            val foundPart = getString(R.string.search_progress_found, accumulated.size)
                            searchProgressSubTv.text = if (timedOutSources.isNotEmpty()) {
                                "$foundPart  ·  ${getString(R.string.search_progress_timeout_list, timedOutSources.joinToString(", "))}"
                            } else {
                                foundPart
                            }
                        }
                    }

                    if (navGeneration != gen || currentScreen != "search" || runId != searchRunSeq) return@launch
                    searchProgressBox.visibility = View.GONE
                    if (accumulated.isNotEmpty()) {
                        lastSearchResults = accumulated.toList()
                        if (timedOutSources.isNotEmpty()) {
                            Toast.makeText(
                                this@MainActivity,
                                getString(R.string.search_timeout_summary, timeoutSec, timedOutSources.joinToString(", ")),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    } else {
                        lastSearchResults = null
                        applyDockedLayout(dockedTop = false)
                        val emptyText = getString(R.string.search_empty_results, q)
                        statusMsgTv.text = if (timedOutSources.isNotEmpty()) {
                            "$emptyText\n${getString(R.string.search_timeout_summary, timeoutSec, timedOutSources.joinToString(", "))}"
                        } else {
                            emptyText
                        }
                        statusMsgTv.visibility = View.VISIBLE
                        refreshSearchHistoryList()
                        UiIcons.focusViewWhenReady(searchEt)
                    }
                }
            }
        }
        activeSearchTrigger = triggerSearch

        onVoiceTextRecognized = { spoken ->
            val clean = spoken.trim()
            if (clean.isNotEmpty()) {
                searchEt.setText(clean)
                searchEt.setSelection(clean.length)
                triggerSearch()
            }
        }

        searchBarOuter.addView(inputWrap)
        searchBarOuter.addView(btnVoice, LinearLayout.LayoutParams(dp(44), dp(44)))

        root.addView(topSpacer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.22f))
        root.addView(searchBarOuter)
        root.addView(searchProgressBox)
        root.addView(statusMsgTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(searchHistoryWrap)
        root.addView(resultsHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottomSpacer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.28f))

        val cached = lastSearchResults
        if (lastSearchQuery.isNotEmpty() && !cached.isNullOrEmpty()) {
            renderSearchResults(lastSearchQuery, cached)
        } else {
            applyDockedLayout(dockedTop = false)
            refreshSearchHistoryList()
            UiIcons.focusViewWhenReady(searchEt)
        }
        return root
    }

    private fun runGlobalSearch(query: String, categoryLabel: String = "") {
        lastSearchQuery = query.trim()
        lastSearchResults = null
        if (categoryLabel.isEmpty()) {
            navigate("search")
            contentHost.post { activeSearchTrigger?.invoke() }
            return
        }
        val gen = ++navGeneration
        currentPageEntry?.let { pageBackStack.add(it) }
        val entry = PageHistoryEntry("search://$query", query, "auto", false, false, "", "", openerView = catalogMode, categoryLabel = categoryLabel)
        topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        currentPageEntry = entry
        contentHost.removeAllViews()
        val loading = buildCatalogLoadingView(getString(R.string.search_progress_preparing, query))
        contentHost.addView(loading, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val bar = loading.findViewWithTag<android.widget.ProgressBar>("loading_bar")
        val msgTv = loading.findViewWithTag<TextView>("loading_msg")
        scope.launch {
            refreshWatchProgress()
            CoreBridge.call("searchHistory.add", JSONObject().put("query", query))
            val items = runStreamingCardSearchForPortal(
                queryLabel = query,
                queryObj = JSONObject().put("title", query).put("query", query),
                bar = bar,
                msgTv = msgTv,
                isStillValid = { navGeneration == gen && currentPageEntry === entry },
            )
            if (navGeneration != gen || currentPageEntry !== entry) return@launch
            entry.snapshotItems = items
            renderPortal(query, "search://$query", "auto", items, null, forceList = false, "", "")
        }
    }

    private fun runCardSearch(
        title: String,
        kpId: String?,
        year: String?,
        origTitle: String? = null,
        country: String? = null,
        kind: String? = null,
        categoryLabel: String = "",
    ) {
        val gen = ++navGeneration
        currentPageEntry?.let { pageBackStack.add(it) }
        val entry = PageHistoryEntry("search://$title", title, "auto", false, false, "", "", openerView = catalogMode, categoryLabel = categoryLabel)
        topBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        currentPageEntry = entry
        contentHost.removeAllViews()
        val loading = buildCatalogLoadingView(getString(R.string.search_progress_preparing, title))
        contentHost.addView(loading, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val bar = loading.findViewWithTag<android.widget.ProgressBar>("loading_bar")
        val msgTv = loading.findViewWithTag<TextView>("loading_msg")
        scope.launch {
            refreshWatchProgress()
            val qObj = JSONObject().put("title", title)
            if (!origTitle.isNullOrEmpty()) qObj.put("origTitle", origTitle)
            if (!kpId.isNullOrEmpty()) qObj.put("kpId", kpId)
            if (!year.isNullOrEmpty()) qObj.put("year", year)
            if (!country.isNullOrEmpty()) qObj.put("country", country)
            if (!kind.isNullOrEmpty()) qObj.put("kind", kind)
            val items = runStreamingCardSearchForPortal(
                queryLabel = title,
                queryObj = qObj,
                bar = bar,
                msgTv = msgTv,
                isStillValid = { navGeneration == gen && currentPageEntry === entry },
            )
            if (navGeneration != gen || currentPageEntry !== entry) return@launch
            entry.snapshotItems = items
            renderPortal(title, "search://$title", "auto", items, null, forceList = false, "", "")
        }
    }

    private suspend fun runStreamingCardSearchForPortal(
        queryLabel: String,
        queryObj: JSONObject,
        bar: android.widget.ProgressBar?,
        msgTv: TextView?,
        isStillValid: () -> Boolean,
    ): List<UiMediaItem> {
        val settingsObj = CoreBridge.optDataObject(CoreBridge.call("settings.get"))
        val timeoutSec = settingsObj.optInt("timeoutSec", 15).coerceIn(5, 25)
        val perSearcherTimeoutMs = timeoutSec * 1000L
        val searchers = CoreBridge.optDataArray(CoreBridge.call("catalog.listCardSearchers", JSONObject()))
        if (!isStillValid()) return emptyList()

        val accumulated = mutableListOf<UiMediaItem>()
        val seenKeys = mutableSetOf<String>()
        val timedOutSources = mutableListOf<String>()

        if (searchers.length() == 0) {
            val arr = kotlinx.coroutines.withTimeoutOrNull(perSearcherTimeoutMs * 2) {
                CoreBridge.optDataArray(CoreBridge.call("catalog.cardSearch", JSONObject().put("query", queryObj)))
            }
            if (arr != null) accumulated.addAll(UiMediaItem.listFromJson(arr))
            return accumulated
        }

        val total = searchers.length()
        bar?.isIndeterminate = false
        bar?.max = 100
        for (i in 0 until total) {
            if (!isStillValid()) return emptyList()
            val sObj = searchers.optJSONObject(i) ?: continue
            val sid = sObj.optString("id")
            val sName = sObj.optString("name", sid)
            val pct = ((i * 100) / total).coerceIn(2, 99)
            bar?.progress = pct
            val foundPart = getString(R.string.search_progress_found, accumulated.size)
            val timeoutPart = if (timedOutSources.isNotEmpty()) {
                " · ${getString(R.string.search_progress_timeout_list, timedOutSources.joinToString(", "))}"
            } else ""
            msgTv?.text = "${getString(R.string.search_progress_source, queryLabel, sName, i + 1, total, pct)}\n$foundPart$timeoutPart"

            val oneResp = kotlinx.coroutines.withTimeoutOrNull(perSearcherTimeoutMs) {
                CoreBridge.call("catalog.cardSearchOne", JSONObject().put("searcherId", sid).put("query", queryObj))
            }
            if (!isStillValid()) return emptyList()
            if (oneResp == null || !oneResp.optBoolean("ok", true)) {
                timedOutSources.add(sName)
            } else {
                val incoming = UiMediaItem.listFromJson(CoreBridge.optDataArray(oneResp))
                for (it in incoming) {
                    if (it.url.isNotEmpty() && seenKeys.add(it.url.lowercase())) {
                        accumulated.add(it)
                    }
                }
            }
            bar?.progress = (((i + 1) * 100) / total).coerceIn(1, 100)
        }
        if (timedOutSources.isNotEmpty() && isStillValid()) {
            Toast.makeText(
                this,
                getString(R.string.search_timeout_summary, timeoutSec, timedOutSources.joinToString(", ")),
                Toast.LENGTH_LONG,
            ).show()
        }
        return accumulated
    }

    private fun buildCatalogLoadingView(message: String): View {
        val t = ThemeEngine.tokens
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            tag = "loading_bar"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(t.accent)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(t.surface3)
            } else {
                indeterminateDrawable?.setColorFilter(t.accent, android.graphics.PorterDuff.Mode.SRC_IN)
            }
        }
        val msg = TextView(this).apply {
            tag = "loading_msg"
            text = message
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        wrap.addView(bar, LinearLayout.LayoutParams(dp(280), dp(6)))
        wrap.addView(msg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return wrap
    }

    private fun buildSavedListView(isFavorites: Boolean, initialFavTab: String = "all"): View {
        val t = ThemeEngine.tokens
        val gen = navGeneration
        val favTab = initialFavTab.takeIf { it == "all" || it == "parsers" || it == "playlists" } ?: "all"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(10))
        }
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        val btnBack = UiIcons.makeOutlinedBackButton(
            this,
            label = getString(R.string.common_back),
            textSizeSp = 12.5f,
        ).apply {
            setOnClickListener { navigate(savedListParentScreen) }
        }
        hdr.addView(btnBack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginEnd = dp(8)
        })
        hdr.addView(TextView(this).apply {
            text = getString(if (isFavorites) R.string.nav_favorites else R.string.nav_history)
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            includeFontPadding = false
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        })

        val host = FrameLayout(this)
        val hdrKeyListener = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        focusTopMenu()
                        return@OnKeyListener true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val focusables = FocusTrapDialog.collectFocusables(host)
                        val firstCard = focusables.firstOrNull { v ->
                            var p = v.parent
                            var inRv = false
                            while (p != null && p !== host) {
                                if (p is RecyclerView) { inRv = true; break }
                                p = p.parent
                            }
                            inRv
                        } ?: focusables.firstOrNull()
                        if (firstCard != null) {
                            firstCard.requestFocus()
                            return@OnKeyListener true
                        }
                    }
                }
            }
            false
        }
        btnBack.setOnKeyListener(hdrKeyListener)
        lateinit var loadSaved: () -> Unit

        if (!isFavorites) {
            val btnClear = FocusTrapDialog.makeChipButton(this, getString(R.string.settings_clear_history)).apply {
                setOnKeyListener(hdrKeyListener)
                setOnClickListener {
                    FocusTrapDialog.showConfirm(
                        this@MainActivity,
                        getString(R.string.settings_clear_history),
                        "",
                        getString(R.string.common_ok),
                        getString(R.string.common_cancel),
                        onPositive = {
                            scope.launch {
                                CoreBridge.call("history.clear")
                                loadSaved()
                            }
                        },
                    )
                }
            }
            hdr.addView(btnClear, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(hdr)
        root.addView(host, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        loadSaved = {
            host.removeAllViews()
            host.addView(
                buildCatalogLoadingView(getString(R.string.common_loading)),
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            scope.launch {
                refreshWatchProgress()
                val arr = CoreBridge.optDataArray(
                    CoreBridge.call(if (isFavorites) "favorites.list" else "history.list"),
                )
                if (navGeneration != gen) return@launch
                val items = if (isFavorites) {
                    val favList = mutableListOf<UiMediaItem>()
                    for (i in 0 until arr.length()) {
                        val rec = arr.optJSONObject(i) ?: continue
                        val itObj = rec.optJSONObject("item") ?: continue
                        val ui = UiMediaItem.fromJson(itObj)
                        val isPl = ui.kind == "live" || ui.id.startsWith("m3u:") || ui.id.startsWith("xtream:")
                        if (favTab == "playlists" && !isPl) continue
                        if (favTab == "parsers" && isPl) continue
                        favList.add(ui)
                    }
                    favList
                } else {
                    val grouped = groupWatchedHistory(arr, skipShort = false)
                    cachedProgressMap = cachedProgressMap + grouped.progressByKey
                    grouped.items
                }
                host.removeAllViews()
                if (items.isEmpty()) {
                    host.addView(TextView(this@MainActivity).apply {
                        text = getString(R.string.common_empty)
                        setTextColor(t.text3)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        setPadding(dp(8), dp(20), dp(8), dp(20))
                    })
                    UiIcons.focusViewWhenReady(btnBack)
                } else {
                    renderPortal(
                        title = getString(if (isFavorites) R.string.nav_favorites else R.string.nav_history),
                        url = if (isFavorites) "local://favorites" else "local://history",
                        sourceType = "auto",
                        items = items,
                        nextUrl = null,
                        forceList = favTab == "playlists",
                        desc = "",
                        poster = "",
                        targetHost = host,
                        showTopHeader = false,
                        customRequestTopMenu = { btnBack.requestFocus() },
                        customRefresh = { loadSaved() },
                        allowDeleteItem = !isFavorites,
                        onDeleteItem = if (!isFavorites) { item, done ->
                            scope.launch {
                                val keysArr = item.raw.optJSONArray("_groupKeys")
                                if (keysArr != null && keysArr.length() > 0) {
                                    for (kIdx in 0 until keysArr.length()) {
                                        val gk = keysArr.optString(kIdx, "")
                                        if (gk.isNotEmpty()) CoreBridge.call("history.delete", JSONObject().put("key", gk))
                                    }
                                } else {
                                    val k = item.id.ifBlank { item.url }
                                    CoreBridge.call("history.delete", JSONObject().put("key", k))
                                }
                                done()
                            }
                        } else null,
                        customItemClick = if (!isFavorites) { item, _ -> openWatchedItem(item) } else null,
                    )
                }
            }
        }
        loadSaved()
        return root
    }

    private fun openWatchedItem(item: UiMediaItem) {
        val cardUrl = item.cardUrl.ifBlank { item.raw.optString("cardUrl", "") }.ifBlank {
            if (item.id.startsWith("novinki:")) "novinki://item/top/${java.net.URLEncoder.encode(item.id.removePrefix("novinki:"), "UTF-8")}" else ""
        }
        val pageUrl = item.raw.optString("pageUrl", "")
        val torUrl = item.raw.optString("torrentUrl", "")
        when {
            cardUrl.isNotEmpty() -> openCatalogPage(
                url = cardUrl,
                titleFallback = item.cleanTitle,
                sourceType = "auto",
                isRoot = false,
                forceListView = true,
                pageDescription = item.description,
                pagePoster = item.logo,
                openerView = catalogMode,
                categoryLabel = getString(R.string.home_history),
            )
            pageUrl.isNotEmpty() && !pageUrl.startsWith("torrent://") && !pageUrl.startsWith("local://") -> openCatalogPage(
                url = pageUrl,
                titleFallback = item.cleanTitle,
                sourceType = "auto",
                isRoot = false,
                forceListView = true,
                pageDescription = item.description,
                pagePoster = item.logo,
                openerView = "list",
                categoryLabel = getString(R.string.home_history),
            )
            torUrl.isNotEmpty() && item.url.startsWith("http://127.0.0.1") -> {
                val rev = UiMediaItem.fromJson(JSONObject(item.raw.toString()).put("url", torUrl))
                handleItemClick(rev, listOf(rev), overrideCategoryLabel = getString(R.string.home_history))
            }
            else -> handleItemClick(item, listOf(item), overrideCategoryLabel = getString(R.string.home_history))
        }
    }

    // ─── Playback Dispatch (Exact WebOS Movie vs Series Rules) ──────────────

    private fun handleItemClick(
        item: UiMediaItem,
        siblings: List<UiMediaItem>,
        overrideCategoryLabel: String = "",
    ) {
        val cur = currentPageEntry
        val effectiveView = if (cur == null) {
            UiScaleHelper.getHomeView(this, appSettings.optString("homeView", "grid"))
        } else if (cur.forceList || resolvePortalMode(cur.url) == "list") {
            "list"
        } else {
            "grid"
        }

        if (item.kind == "page" && item.searchOn.isNotEmpty()) {
            FocusTrapDialog.showInput(this, item.searchOn, "", getString(R.string.common_search_hint)) { q ->
                if (q.isNotBlank()) {
                    openCatalogPage(
                        url = withSearchUrl(item.url, q.trim()),
                        titleFallback = "${item.cleanTitle}: ${q.trim()}",
                        sourceType = "auto",
                        isRoot = false,
                        openerView = effectiveView,
                    )
                }
            }
            return
        }

        if (item.kind == "page") {
            val nextOrigin = if (cur != null && cur.url.startsWith("novinki://item/", ignoreCase = true)) {
                val cardMeta = cur.snapshotCard?.meta
                UiCardOrigin(
                    cardUrl = cur.url,
                    cardId = cardMeta?.id ?: cur.url,
                    seriesTitle = cardMeta?.cleanTitle ?: cur.title,
                    poster = cardMeta?.logo?.ifBlank { cur.poster } ?: item.logo,
                    kpId = cardMeta?.kpId.orEmpty(),
                    kind = cur.snapshotCard?.query?.optString("kind").orEmpty(),
                    imdbId = cardMeta?.imdbId?.ifBlank { cur.snapshotCard?.query?.optString("imdbId", "").orEmpty() }.orEmpty(),
                    origTitle = cardMeta?.origTitle?.ifBlank { cur.snapshotCard?.query?.optString("origTitle", "").orEmpty() }.orEmpty(),
                    year = cardMeta?.year?.ifBlank { cur.snapshotCard?.query?.optString("year", "").orEmpty() }.orEmpty(),
                )
            } else if (item.url.startsWith("novinki://item/", ignoreCase = true)) {
                UiCardOrigin(
                    cardUrl = item.url,
                    cardId = item.id,
                    seriesTitle = item.cleanTitle,
                    poster = item.logo,
                    kpId = item.kpId,
                    kind = item.raw.optString("kind", ""),
                    imdbId = item.imdbId,
                    origTitle = item.origTitle,
                    year = item.year,
                )
            } else {
                cur?.cardOrigin
            }
            openCatalogPage(
                url = item.url,
                titleFallback = item.cleanTitle,
                sourceType = "auto",
                isRoot = false,
                forceListView = item.forceList,
                pageDescription = item.description,
                pagePoster = item.logo,
                openerView = effectiveView,
                categoryLabel = overrideCategoryLabel.ifBlank { cur?.categoryLabel.orEmpty() },
                cardOrigin = nextOrigin,
            )
            return
        }

        startPlayback(item, siblings, cur?.cardOrigin)
    }

    private data class ParsedTorrentLink(val link: String, val index1Based: Int?, val fileName: String?, val isTorrserveTemplate: Boolean)

    private fun parseTorrentLink(rawUrl: String): ParsedTorrentLink? {
        val u = rawUrl.trim()
        if (u.startsWith("magnet:", ignoreCase = true) || u.lowercase(Locale.US).endsWith(".torrent")) {
            return ParsedTorrentLink(u, null, null, false)
        }
        if (u.contains("TORRSERVE_IP", ignoreCase = true) || (u.contains("/stream/") && u.contains("link="))) {
            return try {
                val uri = android.net.Uri.parse(u)
                val link = uri.getQueryParameter("link") ?: return null
                val idxStr = uri.getQueryParameter("index")
                val idx = idxStr?.toIntOrNull()
                val segs = uri.pathSegments
                val fName = if (segs.size >= 2 && segs[0] == "stream") segs.last() else null
                ParsedTorrentLink(link, idx, fName, u.contains("TORRSERVE_IP", ignoreCase = true))
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    private fun startPlayback(item: UiMediaItem, siblings: List<UiMediaItem>, origin: UiCardOrigin? = null) {
        val u = item.url.trim()
        val parsedTor = parseTorrentLink(u)
        if (parsedTor != null) {
            val externalTs = appSettings.optString("torrserveUrl", "").trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
            if (parsedTor.isTorrserveTemplate && externalTs.isNotEmpty()) {
                val hostWithPort = if (Regex(""":\d+$""").containsMatchIn(externalTs)) externalTs else "$externalTs:8090"
                val rewritten = u.replace(Regex("""TORRSERVE_IP(?::\d+)?""", RegexOption.IGNORE_CASE), hostWithPort)
                // Build full queue for external TorrServe too!
                val tsQueue = JSONArray()
                var tsIdx = 0
                val tsSibs = if (item.standalone) listOf(item) else siblings.filter { it.kind != "page" }
                tsSibs.forEachIndexed { idx, s ->
                    val sRewritten = s.url.replace(Regex("""TORRSERVE_IP(?::\d+)?""", RegexOption.IGNORE_CASE), hostWithPort)
                    val sRaw = compactItemRawForQueue(s.raw).apply {
                        applyCardOriginToRaw(this, origin)
                        put("torrentUrl", parsedTor.link)
                        currentPageEntry?.url?.takeIf { !it.startsWith("local://") && !it.startsWith("torrent://") }?.let { put("pageUrl", it) }
                    }
                    tsQueue.put(
                        JSONObject()
                            .put("name", s.cleanTitle)
                            .put("url", sRewritten)
                            .put("kind", s.kind)
                            .put("logo", s.logo.ifBlank { origin?.poster.orEmpty() })
                            .put("tvgId", s.tvgId)
                            .put("sourceName", s.sourceName)
                            .put("itemJson", sRaw.toString()),
                    )
                    if ((s.id.isNotEmpty() && s.id == item.id) || s.url == item.url) tsIdx = idx
                }
                launchStreamWithHistory(item, rewritten, "", tsQueue.toString(), tsIdx, keepTorrent = false, origin = origin)
            } else {
                startTorrentPlayback(item, parsedTor, origin)
            }
            return
        }

        // Exact webOS standalone vs series queue rule (centered window if >150 items so episode >=151 never resets to 0!)
        val queueArr = JSONArray()
        val playable = if (item.standalone) listOf(item)
        else siblings.filter { it.kind != "page" && parseTorrentLink(it.url) == null }
        val fullIdx = playable.indexOfFirst { (it.id.isNotEmpty() && it.id == item.id) || it.url == item.url }.coerceAtLeast(0)
        val winStart = (fullIdx - 75).coerceAtLeast(0)
        val winEnd = (winStart + 150).coerceAtMost(playable.size)
        val window = playable.subList(winStart, winEnd)
        val qIdx = (fullIdx - winStart).coerceIn(0, (window.size - 1).coerceAtLeast(0))
        val curPageUrl = currentPageEntry?.url?.takeIf { !it.startsWith("local://") && !it.startsWith("torrent://") }.orEmpty()
        window.forEach { s ->
            val rawCopy = compactItemRawForQueue(s.raw).apply {
                applyCardOriginToRaw(this, origin)
                if (curPageUrl.isNotEmpty()) put("pageUrl", curPageUrl)
                if (s.logo.isEmpty() && !origin?.poster.isNullOrEmpty()) put("logo", origin!!.poster)
            }
            queueArr.put(
                JSONObject()
                    .put("name", s.cleanTitle)
                    .put("url", s.url)
                    .put("kind", s.kind)
                    .put("logo", s.logo.ifBlank { origin?.poster.orEmpty() })
                    .put("tvgId", s.tvgId)
                    .put("sourceName", s.sourceName)
                    .put("itemJson", rawCopy.toString()),
            )
        }
        val keepTor = currentPageEntry?.activeTorrentHash?.isNotEmpty() == true
        val activeHash = currentPageEntry?.activeTorrentHash.orEmpty()
        val enrichedItem = UiMediaItem.fromJson(JSONObject(item.raw.toString()).apply {
            applyCardOriginToRaw(this, origin)
            if (curPageUrl.isNotEmpty()) put("pageUrl", curPageUrl)
        })
        launchStreamWithHistory(enrichedItem, u, activeHash, queueArr.toString(), qIdx, keepTorrent = keepTor, origin = origin)
    }

    private fun attachTorrentSubs(videoName: String, allVideosCount: Int, subFiles: List<JSONObject>): String {
        if (subFiles.isEmpty()) return "[]"
        val out = JSONArray()
        val vStem = videoName.substringBeforeLast('.').lowercase(Locale.US)
        val matched = if (allVideosCount == 1) subFiles else subFiles.filter { s ->
            val sName = s.optString("name").substringBeforeLast('.').lowercase(Locale.US)
            sName == vStem || sName.startsWith(vStem) || vStem.startsWith(sName)
        }
        for (s in matched) {
            out.put(
                JSONObject()
                    .put("url", s.optString("streamUrl"))
                    .put("label", s.optString("name"))
                    .put("lang", if (s.optString("name").contains("rus", true)) "ru" else ""),
            )
        }
        return out.toString()
    }

    private fun dismissTorrentBufferingDialog() {
        try {
            activeTorrentBufferingDialog?.takeIf { it.isShowing }?.dismiss()
        } catch (_: Throwable) {
        }
        activeTorrentBufferingDialog = null
    }

    /**
     * Exact visual twin of `PlayerActivity.streamStatCard` (`.stream-stat` webOS buffering window)
     * shown immediately while `torrent.add` resolves metadata / peers, replacing the old
     * `"Подготовка торрента…"` toast. Trapping focus & cancelling cleanly on Back (AGENTS.md).
     */
    private fun showTorrentBufferingDialog(displayTitle: String, onCancel: () -> Unit): Dialog {
        dismissTorrentBufferingDialog()
        val t = ThemeEngine.tokens
        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#A804070D")))
        dlg.setCanceledOnTouchOutside(false)
        dlg.setCancelable(true)

        var cancelledByUser = true
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F00C121D"))
                setStroke(dp(1).coerceAtLeast(1), ThemeEngine.blendAlpha(t.accent, 0.45f))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(24), dp(20), dp(24), dp(20))
            isFocusable = true
            isFocusableInTouchMode = false
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                            dlg.cancel()
                            return@setOnKeyListener true
                        }
                        KeyEvent.KEYCODE_DPAD_UP,
                        KeyEvent.KEYCODE_DPAD_DOWN,
                        KeyEvent.KEYCODE_DPAD_LEFT,
                        KeyEvent.KEYCODE_DPAD_RIGHT -> return@setOnKeyListener true
                    }
                }
                false
            }
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                indeterminateTintList = ColorStateList.valueOf(t.accent)
            }
        }
        val statTitleTv = TextView(this).apply {
            text = getString(R.string.player_torrent_buffering)
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        val statNameTv = TextView(this).apply {
            text = displayTitle
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        val barTrack = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#24FFFFFF"))
                cornerRadius = dp(4).toFloat()
            }
        }
        val barFill = View(this).apply {
            background = GradientDrawable().apply {
                setColor(t.accent)
                cornerRadius = dp(4).toFloat()
            }
        }
        barTrack.addView(barFill, FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT))

        val detailTv = TextView(this).apply {
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val peersTv = TextView(this).apply {
            text = getString(R.string.player_torrent_connecting)
            setTextColor(t.text2)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }

        card.addView(spinner, LinearLayout.LayoutParams(dp(36), dp(36)))
        card.addView(statTitleTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(statNameTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(barTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)).apply {
            topMargin = dp(12)
            bottomMargin = dp(6)
        })
        card.addView(detailTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(peersTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val outer = FrameLayout(this).apply {
            addView(card, FrameLayout.LayoutParams(dp(380), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        dlg.setContentView(outer)
        dlg.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        var pollJob: Job? = null
        dlg.setOnCancelListener {
            if (cancelledByUser) onCancel()
        }
        dlg.setOnDismissListener {
            pollJob?.cancel()
            if (activeTorrentBufferingDialog === dlg) activeTorrentBufferingDialog = null
        }
        dlg.show()
        card.requestFocus()
        activeTorrentBufferingDialog = dlg

        // Live-poll Seedpipe swarm stats while metadata / pieces connect
        pollJob = scope.launch {
            val mbUnit = getString(R.string.player_info_mb)
            while (isActive && dlg.isShowing) {
                delay(750L)
                if (!dlg.isShowing) break
                val stResp = CoreBridge.call("torrent.status", JSONObject())
                val arr = CoreBridge.optDataArray(stResp)
                val tor = if (arr.length() > 0) arr.optJSONObject(arr.length() - 1) else null
                if (tor != null && dlg.isShowing) {
                    val peers = tor.optInt("peersConnected", 0)
                    val seeds = tor.optInt("seeds", 0)
                    val spdBps = tor.optLong("downloadSpeedBps", 0L)
                    val used = tor.optLong("cacheUsedBytes", 0L)
                    val cap = tor.optLong("cacheCapBytes", 0L)
                    if (peers > 0 || seeds > 0) {
                        peersTv.text = getString(R.string.player_torrent_peers, peers, seeds)
                    }
                    if (spdBps > 0L) {
                        val spdStr = if (spdBps >= 1024L * 1024L) {
                            String.format(Locale.US, "%.1f %s", spdBps / (1024.0 * 1024.0), mbUnit)
                        } else {
                            String.format(Locale.US, "%.0f %s", spdBps / 1024.0, getString(R.string.player_info_kb))
                        }
                        detailTv.text = getString(R.string.player_torrent_speed, spdStr)
                        detailTv.visibility = View.VISIBLE
                    }
                    if (cap > 0L && barTrack.width > 0) {
                        val frac = (used.toFloat() / cap.toFloat()).coerceIn(0f, 1f)
                        barFill.layoutParams = FrameLayout.LayoutParams((barTrack.width * frac).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
                    }
                }
            }
        }
        // Tag dialog so programmatic dismissal does NOT fire user cancel callback
        outer.tag = Runnable { cancelledByUser = false }
        return dlg
    }

    private fun closeTorrentBufferingProgrammatically(dlg: Dialog?) {
        if (dlg == null) return
        (dlg.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)?.tag as? Runnable)?.run()
        try {
            if (dlg.isShowing) dlg.dismiss()
        } catch (_: Throwable) {
        }
        if (activeTorrentBufferingDialog === dlg) activeTorrentBufferingDialog = null
    }

    private fun startTorrentPlayback(item: UiMediaItem, parsed: ParsedTorrentLink, origin: UiCardOrigin?) {
        val gen = ++navGeneration
        val parentPageUrl = currentPageEntry?.url?.takeIf { !it.startsWith("local://") && !it.startsWith("torrent://") }.orEmpty()
        SeedpipeService.start(this)
        val displayTitle = origin?.seriesTitle?.ifBlank { item.cleanTitle } ?: item.cleanTitle
        var cancelled = false
        var addedInfoHash = ""
        val prepDlg = showTorrentBufferingDialog(displayTitle) {
            cancelled = true
            navGeneration++
            stopSeedpipeIfIdle()
        }
        scope.launch {
            suspend fun cleanupFailedTorrent() {
                if (addedInfoHash.isNotEmpty()) {
                    val h = addedInfoHash
                    addedInfoHash = ""
                    CoreBridge.call("torrent.remove", JSONObject().put("infoHash", h))
                }
                stopSeedpipeIfIdle()
            }
            try {
                val resp = CoreBridge.call("torrent.add", JSONObject().put("url", parsed.link))
                if (resp.optBoolean("ok")) {
                    addedInfoHash = CoreBridge.optDataObject(resp).optString("infoHash", "")
                }
                if (cancelled || navGeneration != gen) {
                    cleanupFailedTorrent()
                    closeTorrentBufferingProgrammatically(prepDlg)
                    return@launch
                }
                if (!resp.optBoolean("ok")) {
                    cleanupFailedTorrent()
                    closeTorrentBufferingProgrammatically(prepDlg)
                    FocusTrapDialog.showMessage(this@MainActivity, getString(R.string.common_error), resp.optString("error"))
                    return@launch
                }
                val data = CoreBridge.optDataObject(resp)
                val ih = data.optString("infoHash", "")
                val torrentName = data.optString("name", item.cleanTitle)
                val filesArr = data.optJSONArray("files") ?: JSONArray()
                val videoFiles = mutableListOf<JSONObject>()
                val subFiles = mutableListOf<JSONObject>()
                for (i in 0 until filesArr.length()) {
                    val f = filesArr.optJSONObject(i) ?: continue
                    if (f.optBoolean("isVideo", false)) videoFiles.add(f)
                    else if (f.optBoolean("isSubtitle", false)) subFiles.add(f)
                }
                if (videoFiles.isEmpty()) {
                    cleanupFailedTorrent()
                    closeTorrentBufferingProgrammatically(prepDlg)
                    FocusTrapDialog.showMessage(this@MainActivity, getString(R.string.common_error), getString(R.string.player_no_video_files))
                    return@launch
                }

                // Build compact episode/file queue
                val qArr = JSONArray()
                videoFiles.forEach { f ->
                    val fName = f.optString("name")
                    val subsJson = attachTorrentSubs(fName, videoFiles.size, subFiles)
                    val fRaw = compactItemRawForQueue(item.raw).apply {
                        put("id", "sp:$ih:${f.optInt("index")}")
                        put("name", fName)
                        put("url", f.optString("streamUrl"))
                        put("kind", "movie")
                        put("torrentUrl", parsed.link)
                        if (parentPageUrl.isNotEmpty()) put("pageUrl", parentPageUrl)
                        applyCardOriginToRaw(this, origin)
                        put("subtitles", JSONArray(subsJson))
                    }
                    qArr.put(
                        JSONObject()
                            .put("name", fName)
                            .put("url", f.optString("streamUrl"))
                            .put("kind", "movie")
                            .put("logo", item.logo.ifBlank { origin?.poster.orEmpty() })
                            .put("sourceName", "Seedpipe")
                            .put("itemJson", fRaw.toString()),
                    )
                }

                // Check if a specific file was pre-selected (e.g. from rutor file list link `&index=N`)
                var preselectedIdx: Int? = null
                if (!parsed.fileName.isNullOrEmpty()) {
                    val idx = videoFiles.indexOfFirst { it.optString("name").equals(parsed.fileName, ignoreCase = true) }
                    if (idx >= 0) preselectedIdx = idx
                }
                if (preselectedIdx == null && parsed.index1Based != null) {
                    val byIdx = videoFiles.indexOfFirst { it.optInt("index") == parsed.index1Based || it.optInt("index") == parsed.index1Based - 1 }
                    if (byIdx >= 0) preselectedIdx = byIdx
                }

                if (preselectedIdx != null || videoFiles.size == 1) {
                    val idx = preselectedIdx ?: 0
                    val f = videoFiles[idx]
                    val fName = f.optString("name")
                    val subsJson = attachTorrentSubs(fName, videoFiles.size, subFiles)
                    val fRaw = compactItemRawForQueue(item.raw).apply {
                        put("id", "sp:$ih:${f.optInt("index")}")
                        put("name", if (videoFiles.size == 1) (origin?.seriesTitle ?: item.cleanTitle) else fName)
                        put("url", f.optString("streamUrl"))
                        put("torrentUrl", parsed.link)
                        if (parentPageUrl.isNotEmpty()) put("pageUrl", parentPageUrl)
                        put("subtitles", JSONArray(subsJson))
                        applyCardOriginToRaw(this, origin)
                    }
                    val playItem = UiMediaItem.fromJson(fRaw)
                    launchStreamWithHistory(playItem, f.optString("streamUrl"), ih, qArr.toString(), idx, keepTorrent = false, origin = origin, prepDialog = prepDlg)
                } else {
                    closeTorrentBufferingProgrammatically(prepDlg)
                    // Multi-file torrent (SERIES / Season Pack): open a full split Portal Episode List screen!
                    val epItems = videoFiles.map { f ->
                        val fName = f.optString("name")
                        val mb = f.optLong("sizeBytes", 0L) / (1024 * 1024)
                        val subsJson = attachTorrentSubs(fName, videoFiles.size, subFiles)
                        val rawEp = compactItemRawForQueue(item.raw).apply {
                            put("id", "sp:$ih:${f.optInt("index")}")
                            put("name", fName)
                            put("url", f.optString("streamUrl"))
                            put("kind", "movie")
                            put("standalone", false)
                            put("group", getString(R.string.portal_torrent_files))
                            put("size", getString(R.string.common_mb, mb))
                            put("logo", item.logo.ifBlank { origin?.poster.orEmpty() })
                            put("torrentUrl", parsed.link)
                            if (parentPageUrl.isNotEmpty()) put("pageUrl", parentPageUrl)
                            put("subtitles", JSONArray(subsJson))
                            applyCardOriginToRaw(this, origin)
                        }
                        UiMediaItem.fromJson(rawEp)
                    }
                    val listTitle = origin?.seriesTitle?.ifBlank { torrentName } ?: torrentName
                    val listPoster = origin?.poster?.ifBlank { item.logo } ?: item.logo
                    val listDesc = item.description.ifBlank { item.descriptionHtml }.ifBlank { torrentName }
                    currentPageEntry?.let { pageBackStack.add(it) }
                    currentPageEntry = PageHistoryEntry(
                        url = "torrent://files/$ih",
                        title = listTitle,
                        sourceType = "torrent",
                        isRoot = false,
                        forceList = true,
                        description = listDesc,
                        poster = listPoster,
                        openerView = "list",
                        categoryLabel = currentPageEntry?.categoryLabel.orEmpty(),
                        cardOrigin = origin,
                        activeTorrentHash = ih,
                        snapshotItems = epItems,
                    )
                    refreshWatchProgress()
                    if (navGeneration != gen) {
                        cleanupFailedTorrent()
                        return@launch
                    }
                    addedInfoHash = "" // ownership transferred to currentPageEntry
                    renderPortal(listTitle, "torrent://files/$ih", "torrent", epItems, null, forceList = true, desc = listDesc, poster = listPoster)
                }
            } catch (e: Throwable) {
                cleanupFailedTorrent()
                closeTorrentBufferingProgrammatically(prepDlg)
                android.util.Log.e("MainActivity", "startTorrentPlayback failed", e)
                FocusTrapDialog.showMessage(this@MainActivity, getString(R.string.common_error), e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun applyCardOriginToRaw(target: JSONObject, origin: UiCardOrigin?) {
        if (origin == null) return
        if (origin.cardUrl.isNotEmpty()) target.put("cardUrl", origin.cardUrl)
        if (origin.cardId.isNotEmpty()) target.put("cardId", origin.cardId)
        if (origin.seriesTitle.isNotEmpty()) target.put("seriesTitle", origin.seriesTitle)
        if (origin.imdbId.isNotEmpty() && target.optString("imdbId", "").isBlank()) target.put("imdbId", origin.imdbId)
        if (origin.origTitle.isNotEmpty() && target.optString("origTitle", "").isBlank()) target.put("origTitle", origin.origTitle)
        if (origin.year.isNotEmpty() && target.optString("year", "").isBlank()) target.put("year", origin.year)
        if (origin.kind.isNotEmpty() && target.optString("catalogKind", "").isBlank()) target.put("catalogKind", origin.kind)
    }

    private fun playTrailersInPlayer(
        trailers: List<com.sergplayer.lite.player.ResolvedTrailer>,
        meta: UiMediaItem?,
    ) {
        val first = trailers.firstOrNull() ?: return
        val qArr = JSONArray()
        for (tr in trailers) {
            val raw = JSONObject()
                .put("id", "trailer:${tr.id}")
                .put("name", tr.title)
                .put("url", tr.streamUrl)
                .put("kind", "movie")
                .put("logo", tr.poster.ifBlank { meta?.logo.orEmpty() })
                .put("noHistory", true)
            qArr.put(
                JSONObject()
                    .put("name", tr.title)
                    .put("url", tr.streamUrl)
                    .put("kind", "movie")
                    .put("logo", tr.poster.ifBlank { meta?.logo.orEmpty() })
                    .put("sourceName", "Rutube")
                    .put("itemJson", raw.toString()),
            )
        }
        val firstRaw = qArr.optJSONObject(0)?.optString("itemJson").orEmpty().ifBlank { "{}" }
        PlayerActivity.open(
            ctx = this,
            url = first.streamUrl,
            title = first.title,
            itemJson = firstRaw,
            headersJson = "{}",
            subsJson = "[]",
            torrentHash = "",
            startPosMs = 0L,
            queueJson = qArr.toString(),
            queueIndex = 0,
            sourceName = "Rutube",
            keepTorrent = false,
            noHistory = true,
        )
    }

    private fun launchStreamWithHistory(
        item: UiMediaItem,
        streamUrl: String,
        torrentHash: String,
        queueJson: String,
        queueIndex: Int,
        keepTorrent: Boolean = false,
        origin: UiCardOrigin? = null,
        prepDialog: Dialog? = null,
    ) {
        scope.launch {
            try {
                val key = item.id.ifBlank { item.url }
                val h = CoreBridge.optDataObject(CoreBridge.call("history.getPosition", JSONObject().put("key", key)))
                val posMs = h.optLong("positionMs", 0L)
                val durMs = h.optLong("durationMs", 0L)
                val resumeMs = if (durMs > 0 && posMs > 30_000L && posMs < (durMs * 0.92).toLong()) posMs else 0L

                val finalUrl = if (Build.VERSION.SDK_INT < 25 && streamUrl.startsWith("https://", ignoreCase = true)) {
                    val r = CoreBridge.call(
                        "net.relayUrl",
                        JSONObject().put("url", streamUrl).put("headers", JSONObject(item.headersJson)),
                    )
                    CoreBridge.optDataObject(r).optString("url", streamUrl).ifBlank { streamUrl }
                } else streamUrl

                closeTorrentBufferingProgrammatically(prepDialog)
                if (playerMode == "internal") {
                    PlayerActivity.open(
                        ctx = this@MainActivity,
                        url = finalUrl,
                        title = item.cleanTitle,
                        itemJson = compactItemRawForQueue(item.raw).toString(),
                        headersJson = item.headersJson,
                        subsJson = item.subtitlesJson,
                        torrentHash = torrentHash,
                        startPosMs = resumeMs,
                        queueJson = queueJson,
                        queueIndex = queueIndex,
                        sourceName = item.sourceName.ifBlank { if (torrentHash.isNotEmpty()) "Seedpipe" else "" },
                        keepTorrent = keepTorrent,
                    )
                } else {
                    pendingExternalItem = item
                    pendingExternalHash = if (keepTorrent) "" else torrentHash
                    // Persist watch context & clear new-episode badge for external players too.
                    scope.launch {
                        try {
                            val itemObj = JSONObject(item.raw.toString())
                            val payload = JSONObject()
                                .put("item", itemObj)
                                .put("positionMs", maxOf(resumeMs, 6_000L))
                                .put("durationMs", durMs)
                            val cUrl = origin?.cardUrl?.ifBlank { null } ?: item.cardUrl
                            val pUrl = itemObj.optString("pageUrl", "")
                            val tUrl = itemObj.optString("torrentUrl", "").ifBlank { if (torrentHash.isNotEmpty()) "magnet:?xt=urn:btih:$torrentHash" else "" }
                            if (cUrl.isNotEmpty()) payload.put("cardUrl", cUrl)
                            if (pUrl.isNotEmpty()) payload.put("pageUrl", pUrl)
                            if (tUrl.isNotEmpty()) payload.put("torrentUrl", tUrl)
                            CoreBridge.call("history.save", payload)

                            val parsedEp = com.sergplayer.lite.player.SkipSegmentsEngine.parseEpisodeFromTitle(item.cleanTitle, 0)
                                ?: com.sergplayer.lite.player.SkipSegmentsEngine.parseEpisodeFromTitle(item.name, 0)
                            val rawCid = origin?.cardId?.ifBlank { null } ?: itemObj.optString("cardId", "")
                            val cleanCid = rawCid.removePrefix("novinki:card:").removePrefix("card:novinki:").removePrefix("novinki:")
                            val isSeries = parsedEp != null ||
                                cleanCid.startsWith("series:", ignoreCase = true) ||
                                itemObj.optString("catalogKind", "").contains("series", ignoreCase = true) ||
                                itemObj.optString("kind", "").contains("series", ignoreCase = true)
                            if (isSeries) {
                                val sTitle = origin?.seriesTitle?.ifBlank { null }
                                    ?: itemObj.optString("seriesTitle", "").ifBlank { cleanReleaseTitle(item.cleanTitle) }
                                val sKey = if (cleanCid.isNotEmpty()) "card:$cleanCid" else normalizeSeriesKey(sTitle).ifBlank { key }
                                val sNum = parsedEp?.season ?: itemObj.optInt("season", 0)
                                val eNum = parsedEp?.episode ?: itemObj.optInt("episode", 0)
                                val epTag = when {
                                    sNum > 0 && eNum > 0 -> "s${sNum}e${eNum}"
                                    eNum > 0 -> "e${eNum}"
                                    else -> extractEpisodeTag(item.name).lowercase(Locale.US).ifBlank { item.id.ifBlank { item.name } }
                                }
                                val sp = JSONObject()
                                    .put("seriesKey", sKey)
                                    .put("cardId", cleanCid)
                                    .put("title", sTitle)
                                    .put("episodeTag", epTag)
                                    .put("season", sNum)
                                    .put("episode", eNum)
                                    .put("totalEpisodes", 0)
                                val kpId = origin?.kpId?.ifBlank { null } ?: item.kpId
                                val imdbId = origin?.imdbId?.ifBlank { null } ?: item.imdbId
                                val logo = origin?.poster?.ifBlank { null } ?: item.logo
                                if (kpId.isNotEmpty()) sp.put("kpId", kpId)
                                if (imdbId.isNotEmpty()) sp.put("imdbId", imdbId)
                                if (tUrl.isNotEmpty()) sp.put("btih", tUrl)
                                if (logo.isNotEmpty()) sp.put("logo", logo)
                                CoreBridge.call("history.saveSeriesProgress", sp)
                            }
                        } catch (_: Throwable) {}
                    }
                    ExternalPlayerLauncher.launch(
                        this@MainActivity, playerMode, finalUrl, item.cleanTitle, resumeMs, item.headersJson, item.subtitlesJson,
                    )
                }
            } catch (e: Throwable) {
                if (torrentHash.isNotEmpty() && !keepTorrent) {
                    CoreBridge.call("torrent.remove", JSONObject().put("infoHash", torrentHash))
                }
                stopSeedpipeIfIdle()
                closeTorrentBufferingProgrammatically(prepDialog)
                android.util.Log.e("MainActivity", "launchStreamWithHistory failed", e)
                FocusTrapDialog.showMessage(this@MainActivity, getString(R.string.common_error), e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun startVoiceSearch() {
        val langTag = LanguageManager.activeBcp47Tag(this)
        // Prefer bound SpeechRecognizer service first: on Android TV, launching
        // ACTION_RECOGNIZE_SPEECH as an Activity opens the full Google Assistant overlay
        // (com.google.android.katniss) instead of returning text to the search field.
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
                return
            }
            startInlineSpeechRecognizer(langTag)
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.search_voice_prompt))
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_VOICE_SEARCH)
        } catch (_: Throwable) {
            Toast.makeText(this, getString(R.string.search_voice_unavailable), Toast.LENGTH_LONG).show()
        }
    }

    private fun startInlineSpeechRecognizer(langTag: String) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, getString(R.string.search_voice_unavailable), Toast.LENGTH_LONG).show()
            return
        }
        try {
            activeSpeechRecognizer?.destroy()
        } catch (_: Throwable) {
        }
        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(this)
        } catch (_: Throwable) {
            Toast.makeText(this, getString(R.string.search_voice_unavailable), Toast.LENGTH_LONG).show()
            return
        }
        activeSpeechRecognizer = recognizer

        lateinit var statusTvLocal: TextView
        val spectrumView = MicSpectrumView(this)
        val dlg = FocusTrapDialog.showCustom(
            this,
            getString(R.string.search_voice_btn),
            widthDp = 440,
        ) { d, body ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(4), 0, dp(16))
            }
            statusTvLocal = TextView(this).apply {
                text = getString(R.string.search_voice_listening)
                setTextColor(ThemeEngine.tokens.text)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
            }
            row.addView(spectrumView, LinearLayout.LayoutParams(dp(180), dp(48)))
            row.addView(statusTvLocal, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.addView(row)

            val cancelBtn = FocusTrapDialog.makeButton(this, getString(R.string.common_cancel)).apply {
                gravity = Gravity.CENTER
                setOnClickListener { d.dismiss() }
            }
            body.addView(cancelBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            cancelBtn
        }
        spectrumView.setRunning(true)
        dlg.setOnDismissListener {
            spectrumView.setRunning(false)
            try {
                recognizer.stopListening()
                recognizer.destroy()
            } catch (_: Throwable) {
            }
            if (activeSpeechRecognizer === recognizer) activeSpeechRecognizer = null
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                spectrumView.setSpeechActive(false)
            }
            override fun onBeginningOfSpeech() {
                spectrumView.setSpeechActive(true)
                spectrumView.boostPulse(0.75f)
            }
            override fun onRmsChanged(rmsdB: Float) {
                spectrumView.updateRms(rmsdB)
            }
            override fun onBufferReceived(buffer: ByteArray?) {
                if (buffer != null && buffer.size >= 4) {
                    spectrumView.updatePcmBuffer(buffer)
                }
            }
            override fun onEndOfSpeech() {
                spectrumView.setSpeechActive(false)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                val part = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                if (part.isNotEmpty() && dlg.isShowing) {
                    statusTvLocal.text = part
                    spectrumView.setSpeechActive(true)
                    spectrumView.boostPulse(0.92f)
                }
            }
            override fun onResults(results: Bundle?) {
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                if (dlg.isShowing) dlg.dismiss()
                if (spoken.isNotEmpty()) {
                    onVoiceTextRecognized?.invoke(spoken)
                }
            }
            override fun onError(error: Int) {
                if (dlg.isShowing) dlg.dismiss()
                if (error != SpeechRecognizer.ERROR_CLIENT) {
                    Toast.makeText(this@MainActivity, getString(R.string.search_voice_no_match), Toast.LENGTH_SHORT).show()
                }
            }
        })

        val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        recognizer.startListening(recIntent)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startInlineSpeechRecognizer(LanguageManager.activeBcp47Tag(this))
        }
    }

    override fun onSearchRequested(): Boolean {
        if (currentScreen != "search") {
            navigate("search")
        }
        contentHost.post { startVoiceSearch() }
        return true
    }

    fun launchParserFilePicker(onPicked: (android.net.Uri) -> Unit) {
        pendingParserFileCallback = onPicked
        val mimeTypes = arrayOf(
            "application/zip",
            "application/x-zip-compressed",
            "application/octet-stream",
            "text/javascript",
            "application/javascript",
            "application/json",
            "text/plain",
        )
        val openDoc = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(openDoc, REQ_PICK_PARSER_FILE)
            return
        } catch (_: Throwable) {
        }
        val getContent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent.createChooser(getContent, getString(R.string.sources_parser_local_file)), REQ_PICK_PARSER_FILE)
        } catch (_: Throwable) {
            pendingParserFileCallback = null
            Toast.makeText(this, getString(R.string.sources_file_picker_unavailable), Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_PARSER_FILE) {
            val cb = pendingParserFileCallback
            pendingParserFileCallback = null
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (uri != null) cb?.invoke(uri)
            }
            return
        }
        if (requestCode == REQ_VOICE_SEARCH) {
            if (resultCode == RESULT_OK && data != null) {
                val spoken = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull { it.isNotBlank() }
                    ?.trim()
                    .orEmpty()
                if (spoken.isNotEmpty()) {
                    if (currentScreen != "search") {
                        lastSearchQuery = spoken
                        lastSearchResults = null
                        navigate("search")
                        contentHost.post { onVoiceTextRecognized?.invoke(spoken) }
                    } else {
                        onVoiceTextRecognized?.invoke(spoken)
                    }
                }
            }
            return
        }
        if (requestCode == ExternalPlayerLauncher.REQ_EXTERNAL_PLAYER) {
            val (pos, dur) = ExternalPlayerLauncher.extractResult(data)
            val item = pendingExternalItem
            val hash = pendingExternalHash
            pendingExternalItem = null
            pendingExternalHash = ""
            if (item != null && pos > 5_000L) {
                scope.launch {
                    CoreBridge.call(
                        "history.save",
                        JSONObject().put("item", item.raw).put("positionMs", pos).put("durationMs", dur),
                    )
                }
            }
            if (hash.isNotEmpty()) {
                scope.launch { CoreBridge.call("torrent.remove", JSONObject().put("infoHash", hash)) }
            }
            SeedpipeService.stop(this)
        }
    }

    private fun toggleFavorite(item: UiMediaItem, onDone: (Boolean) -> Unit) {
        scope.launch {
            val r = CoreBridge.call("favorites.toggle", item.raw)
            val added = CoreBridge.optDataObject(r).optBoolean("isFavorite", false)
            Toast.makeText(
                this@MainActivity,
                getString(if (added) R.string.common_fav_add else R.string.common_fav_remove),
                Toast.LENGTH_SHORT,
            ).show()
            onDone(added)
            maybeAutoSyncWebdav(force = false)
        }
    }

    // ─── Keys & Back ────────────────────────────────────────────────────────

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN

        if (keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST) {
            if (isDown && event.repeatCount == 0) {
                onSearchRequested()
            }
            return true
        }

        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (isDown) {
                val cur = currentFocus
                val inTopBar = cur != null && (topNavButtons.values.any { it === cur } || (::profileTopBtn.isInitialized && cur === profileTopBtn))
                if (inTopBar) focusContentFirst() else focusTopMenu()
            }
            return true
        }

        if (keyCode == KeyEvent.KEYCODE_DPAD_UP && isDown) {
            val cur = currentFocus
            if (cur != null && !topNavButtons.values.any { it === cur } && !(::profileTopBtn.isInitialized && cur === profileTopBtn)) {
                var p: android.view.ViewParent? = cur as? android.view.ViewParent ?: cur.parent
                while (p is View) {
                    if (p is ScrollView && p.canScrollVertically(-1)) {
                        return super.dispatchKeyEvent(event)
                    }
                    p = p.parent
                }
                val upTarget = cur.focusSearch(View.FOCUS_UP)
                if (upTarget == null) {
                    focusTopMenu()
                    return true
                }
            }
        }

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (isDown) {
                if (event.repeatCount == 0) {
                    backLongPressHandled = false
                    event.startTracking()
                } else if (!backLongPressHandled && event.repeatCount >= 1) {
                    backLongPressHandled = true
                    showExitConfirmDialog()
                    return true
                }
            } else if (backLongPressHandled) {
                backLongPressHandled = false
                return true
            }
        }

        return super.dispatchKeyEvent(event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            backLongPressHandled = true
            showExitConfirmDialog()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    private fun showExitConfirmDialog() {
        if (exitDialogShown || isFinishing) return
        exitDialogShown = true
        val dlg = FocusTrapDialog.showConfirm(
            this,
            getString(R.string.exit_confirm_title),
            "",
            getString(R.string.exit_confirm_btn),
            getString(R.string.common_cancel),
            onPositive = {
                persistLastCatalogState()
                AppUpdater.resetSession()
                runCatching { stopService(Intent(this, com.sergplayer.lite.SeedpipeService::class.java)) }
                finishAffinity()
            },
            onNegative = { exitDialogShown = false },
        )
        dlg.setOnDismissListener { exitDialogShown = false }
    }

    private fun goBackInsideApp() {
        navGeneration++
        releaseTorrentIfAny(currentPageEntry?.activeTorrentHash)
        if (pageBackStack.isNotEmpty()) {
            val prev = pageBackStack.removeAt(pageBackStack.lastIndex)
            restoreOrReloadEntry(prev)
            return
        }
        if (currentPageEntry != null) {
            currentPageEntry = null
            navigate(currentScreen)
            return
        }
        if (currentScreen == "favorites" || currentScreen == "history") {
            navigate(savedListParentScreen)
            return
        }
        if (currentScreen == "settings" && settingsBackHandler?.invoke() == true) {
            return
        }
        if (currentScreen == "search" && lastSearchResults != null) {
            lastSearchResults = null
            navigate("search")
            return
        }
        if (currentScreen != "home") {
            // Never jump back to previously visited top-level menu tabs on Back
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        goBackInsideApp()
    }

    private class MicSpectrumView(ctx: Context) : View(ctx) {
        private val barCount = 16
        private val barLevels = FloatArray(barCount) { 0.12f }
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val rect = android.graphics.RectF()
        private var targetLevel = 0.12f
        private var smoothLevel = 0.12f
        private var rmsFloor = -2.0f
        private var rmsPeak = 4.0f
        private var hasLiveRms = false
        private var speechActive = false
        private var pulseBoost = 0f
        private var phase = 0f
        private var running = false
        private val tickRunnable = object : Runnable {
            override fun run() {
                if (!running) return
                phase += 0.34f
                pulseBoost *= 0.86f
                val activeBase = if (speechActive) 0.42f else 0.10f
                val desired = maxOf(targetLevel, activeBase, pulseBoost).coerceIn(0.10f, 1f)
                val alpha = if (desired > smoothLevel) 0.55f else 0.20f
                smoothLevel += (desired - smoothLevel) * alpha
                val mid = (barCount - 1) / 2f
                for (i in 0 until barCount) {
                    val dist = kotlin.math.abs(i - mid) / mid
                    val envelope = 1f - 0.50f * dist * dist
                    val wave = 0.50f + 0.50f * kotlin.math.sin(phase + i * 0.78f) *
                        kotlin.math.cos(phase * 0.61f - i * 0.49f)
                    val targetBar = (0.10f + smoothLevel * envelope * wave).coerceIn(0.08f, 1f)
                    barLevels[i] += (targetBar - barLevels[i]) * 0.52f
                }
                if (!hasLiveRms && speechActive) {
                    // Gently decay peak only if no RMS callbacks arrive
                    rmsPeak = (rmsPeak * 0.995f).coerceAtLeast(rmsFloor + 4f)
                }
                invalidate()
                postDelayed(this, 40L)
            }
        }

        fun updateRms(rmsdB: Float) {
            if (!rmsdB.isFinite()) return
            hasLiveRms = true
            if (rmsdB < rmsFloor) rmsFloor = rmsdB
            if (rmsdB > rmsPeak) rmsPeak = rmsdB
            val span = (rmsPeak - rmsFloor).coerceAtLeast(3.0f)
            val norm = ((rmsdB - rmsFloor) / span).coerceIn(0.08f, 1f)
            targetLevel = norm
        }

        fun updatePcmBuffer(buf: ByteArray) {
            var sumSq = 0.0
            var count = 0
            var i = 0
            val lim = buf.size - 1
            while (i < lim) {
                val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toDouble()
                sumSq += sample * sample
                count++
                i += 4 // stride 2 samples for speed
            }
            if (count > 0) {
                val rms = kotlin.math.sqrt(sumSq / count) / 32768.0
                val scaled = (rms * 7.5).toFloat().coerceIn(0.10f, 1f)
                if (scaled > targetLevel) targetLevel = scaled
            }
        }

        fun setSpeechActive(active: Boolean) {
            speechActive = active
            if (!active) targetLevel = 0.12f
        }

        fun boostPulse(level: Float) {
            pulseBoost = maxOf(pulseBoost, level.coerceIn(0.2f, 1f))
        }

        fun setRunning(active: Boolean) {
            if (running == active) return
            running = active
            removeCallbacks(tickRunnable)
            if (active) post(tickRunnable)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (running) {
                removeCallbacks(tickRunnable)
                post(tickRunnable)
            }
        }

        override fun onDetachedFromWindow() {
            setRunning(false)
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val slot = w / barCount
            val barW = (slot * 0.56f).coerceAtLeast(3f)
            val radius = barW / 2f
            val accent = ThemeEngine.tokens.accent
            val mid = (barCount - 1) / 2f
            for (i in 0 until barCount) {
                val dist = kotlin.math.abs(i - mid) / mid
                paint.color = ThemeEngine.blendAlpha(accent, 1f - 0.35f * dist)
                val bh = (h * barLevels[i]).coerceAtLeast(barW)
                val cx = i * slot + slot / 2f
                val top = (h - bh) / 2f
                rect.set(cx - barW / 2f, top, cx + barW / 2f, top + bh)
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
        }
    }

    private fun dp(v: Int): Int = FocusTrapDialog.dp(this, v)

    override fun onDestroy() {
        dismissTorrentBufferingDialog()
        try {
            activeSpeechRecognizer?.destroy()
        } catch (_: Throwable) {
        }
        activeSpeechRecognizer = null
        clockHandler.removeCallbacksAndMessages(null)
        if (isFinishing) {
            AppUpdater.resetSession()
        }
        ThemeEngine.releaseClassicBackdrop()
        scope.cancel()
        super.onDestroy()
    }
}
