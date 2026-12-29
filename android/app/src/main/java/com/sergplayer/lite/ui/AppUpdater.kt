package com.sergplayer.lite.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.sergplayer.lite.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * GitHub Releases auto-updater for `serg-2005/SergPlayer-android` (mirrors webOS `updates.ts`):
 *  - Checks `https://api.github.com/repos/serg-2005/SergPlayer-android/releases/latest` at startup
 *    (silently ignoring offline/network errors) or on-demand from Settings -> About.
 *  - Automatically selects the exact ABI APK for the device (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`)
 *    with `universal.apk` fallback.
 *  - Shows a focus-trapped dialog with release notes, downloads with live progress & cancel,
 *    handles Android 8+ `REQUEST_INSTALL_PACKAGES` permission, and launches Android package installer.
 */
object AppUpdater {
    private const val TAG = "AppUpdater"
    private const val GITHUB_RELEASES_API = "https://api.github.com/repos/serg-2005/SergPlayer-android/releases/latest"
    private const val PREFS_NAME = "serg_updater_prefs"
    private const val KEY_SKIPPED_VER = "skipped_version"
    private const val RESUME_CHECK_INTERVAL_MS = 10L * 60L * 1000L

    @Volatile
    private var lastAutoCheckMs = 0L
    @Volatile
    private var checkInFlight = false
    @Volatile
    private var updateDialogShowing = false
    private var pendingInstallApk: File? = null

    data class UpdateInfo(
        val version: String,
        val currentVersion: String,
        val hasUpdate: Boolean,
        val notes: String,
        val apkName: String,
        val apkUrl: String,
        val apkSizeBytes: Long,
        val htmlUrl: String,
        val expectedSha256: String = "",
    )

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    private fun isTrustedGithubHttpsUrl(rawUrl: String): Boolean {
        val uri = try { Uri.parse(rawUrl) } catch (_: Throwable) { return false }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        return host == "github.com" ||
            host == "api.github.com" ||
            host == "objects.githubusercontent.com" ||
            host == "release-assets.githubusercontent.com" ||
            host == "github-releases.githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
    }

    fun currentVersionName(ctx: Context): String = try {
        val raw = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()
        raw.ifBlank { "1.0.0" }
    } catch (_: Throwable) {
        "1.0.0"
    }

    fun currentNumericVersion(ctx: Context): String {
        val raw = currentVersionName(ctx)
        return Regex("""\d+(?:\.\d+)+""").find(raw)?.value ?: "1.0.0"
    }

    fun checkOnStartup(activity: Activity, scope: CoroutineScope) {
        if (checkInFlight || updateDialogShowing) return
        lastAutoCheckMs = System.currentTimeMillis()
        checkAndPrompt(activity, scope, manual = false)
    }

    fun checkOnResumeIfStale(activity: Activity, scope: CoroutineScope) {
        if (checkInFlight || updateDialogShowing) return
        val now = System.currentTimeMillis()
        if (now - lastAutoCheckMs < RESUME_CHECK_INTERVAL_MS) return
        lastAutoCheckMs = now
        checkAndPrompt(activity, scope, manual = false)
    }

    fun resetSession() {
        lastAutoCheckMs = 0L
        updateDialogShowing = false
    }

    fun checkManually(activity: Activity, scope: CoroutineScope) {
        Toast.makeText(activity, activity.getString(R.string.update_checking), Toast.LENGTH_SHORT).show()
        checkAndPrompt(activity, scope, manual = true)
    }

    fun resumePendingInstallIfAllowed(activity: Activity) {
        val apk = pendingInstallApk ?: return
        if (!apk.exists()) {
            pendingInstallApk = null
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            launchApkInstaller(activity, apk)
        }
    }

    private fun checkAndPrompt(activity: Activity, scope: CoroutineScope, manual: Boolean) {
        val curVer = currentNumericVersion(activity)
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        checkInFlight = true
        Log.i(TAG, "Checking updates (manual=$manual, current=$curVer)")
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { fetchLatestRelease(curVer) }
            } finally {
                checkInFlight = false
            }
            if (activity.isFinishing || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)) return@launch

            result.onFailure { err ->
                Log.w(TAG, "Update check failed: ${err.message}")
                if (manual) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.update_error, err.message ?: err.javaClass.simpleName),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            result.onSuccess { info ->
                if (info == null) {
                    Log.i(TAG, "No release info returned")
                    if (manual) {
                        Toast.makeText(activity, activity.getString(R.string.update_uptodate, curVer), Toast.LENGTH_SHORT).show()
                    }
                    return@onSuccess
                }
                val skipped = prefs.getString(KEY_SKIPPED_VER, "").orEmpty()
                Log.i(TAG, "Latest=${info.version}, current=$curVer, hasUpdate=${info.hasUpdate}, skipped=$skipped")
                if (!info.hasUpdate) {
                    if (manual) {
                        Toast.makeText(activity, activity.getString(R.string.update_uptodate, curVer), Toast.LENGTH_SHORT).show()
                    }
                    return@onSuccess
                }
                if (!manual && info.version == skipped) {
                    return@onSuccess
                }
                showUpdateAvailableDialog(activity, scope, info)
            }
        }
    }

    private fun fetchLatestRelease(curVer: String): Result<UpdateInfo?> = runCatching {
        val req = Request.Builder()
            .url(GITHUB_RELEASES_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "sergPlayer/$curVer")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 404) return@runCatching null
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return@runCatching null
            val obj = JSONObject(body)
            val tag = obj.optString("tag_name").ifBlank { obj.optString("name") }.trim()
            val ver = tag.removePrefix("v").removePrefix("V").trim()
            if (!Regex("""^\d+\.\d+\.\d+""").containsMatchIn(ver)) return@runCatching null

            val assets = obj.optJSONArray("assets") ?: JSONArray()
            val picked = pickBestApkAsset(assets) ?: return@runCatching null
            val apkUrl = picked.optString("browser_download_url").trim()
            if (apkUrl.isEmpty() || !isTrustedGithubHttpsUrl(apkUrl)) return@runCatching null
            val apkName = picked.optString("name", "update.apk")
            val expectedSha256 = fetchExpectedSha256(assets, apkName, curVer)

            UpdateInfo(
                version = ver,
                currentVersion = curVer,
                hasUpdate = compareSemver(ver, curVer) > 0,
                notes = obj.optString("body").trim().take(8000),
                apkName = apkName,
                apkUrl = apkUrl,
                apkSizeBytes = picked.optLong("size", 0L),
                htmlUrl = obj.optString("html_url"),
                expectedSha256 = expectedSha256,
            )
        }
    }

    private fun fetchExpectedSha256(assets: JSONArray, apkName: String, curVer: String): String {
        var checksumsUrl = ""
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (a.optString("name").equals("release-checksums.json", ignoreCase = true)) {
                checksumsUrl = a.optString("browser_download_url").trim()
                break
            }
        }
        if (checksumsUrl.isEmpty() || !isTrustedGithubHttpsUrl(checksumsUrl)) return ""
        return try {
            val req = Request.Builder()
                .url(checksumsUrl)
                .header("User-Agent", "sergPlayer/$curVer")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) return ""
                val root = JSONObject(text)
                val files = root.optJSONObject("files") ?: return ""
                val entry = files.optJSONObject(apkName)
                val sha = entry?.optString("sha256").orEmpty().trim().lowercase(Locale.US)
                if (Regex("^[0-9a-f]{64}$").matches(sha)) sha else ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun pickBestApkAsset(assets: JSONArray): JSONObject? {
        val apkAssets = mutableListOf<JSONObject>()
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name", "")
            val url = a.optString("browser_download_url", "")
            if (name.endsWith(".apk", ignoreCase = true) && isTrustedGithubHttpsUrl(url)) {
                apkAssets.add(a)
            }
        }
        if (apkAssets.isEmpty()) return null

        val abis = Build.SUPPORTED_ABIS.map { it.lowercase(Locale.US) }
        for (abi in abis) {
            val exact = apkAssets.firstOrNull { a ->
                val n = a.optString("name").lowercase(Locale.US)
                n.contains("-$abi") || n.contains("_$abi") || n.contains(abi)
            }
            if (exact != null) return exact
        }
        return apkAssets.firstOrNull { it.optString("name").contains("universal", ignoreCase = true) }
            ?: apkAssets.first()
    }

    private fun compareSemver(a: String, b: String): Int {
        val pa = Regex("""\d+""").findAll(a).map { it.value.toIntOrNull() ?: 0 }.toList()
        val pb = Regex("""\d+""").findAll(b).map { it.value.toIntOrNull() ?: 0 }.toList()
        val len = maxOf(pa.size, pb.size, 3)
        for (i in 0 until len) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun showUpdateAvailableDialog(activity: Activity, scope: CoroutineScope, info: UpdateInfo) {
        val t = ThemeEngine.tokens
        val dp = { v: Int -> FocusTrapDialog.dp(activity, v) }
        val sizeText = if (info.apkSizeBytes > 0L) formatSize(info.apkSizeBytes) else info.apkName

        updateDialogShowing = true
        var notesScrollRef: ScrollView? = null
        val actionButtons = mutableListOf<View>()
        val dialog = FocusTrapDialog.showCustom(
            activity,
            activity.getString(R.string.update_available_title, info.version),
            widthDp = 580,
        ) { dlg, body ->
            body.addView(TextView(activity).apply {
                text = activity.getString(R.string.update_available_versions, info.currentVersion, info.version, sizeText)
                setTextColor(t.accent)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, 0, 0, dp(10))
            })

            if (info.notes.isNotBlank()) {
                val screenH = activity.resources.displayMetrics.heightPixels
                val notesHeight = dp(240).coerceAtMost((screenH * 0.42f).toInt().coerceAtLeast(dp(150)))
                val notesScroll = ScrollView(activity).apply {
                    isVerticalScrollBarEnabled = true
                    isScrollbarFadingEnabled = false
                    isFocusable = false
                    background = ThemeEngine.panelDrawable(activity, elevated = false)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                }
                val notesTv = TextView(activity).apply {
                    text = info.notes
                    setTextColor(t.text2)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setLineSpacing(dp(2).toFloat(), 1f)
                }
                notesScroll.addView(notesTv)
                notesScrollRef = notesScroll
                body.addView(
                    notesScroll,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, notesHeight).apply {
                        bottomMargin = dp(4)
                    },
                )
                val scrollHintTv = TextView(activity).apply {
                    text = activity.getString(R.string.update_scroll_hint)
                    setTextColor(t.text3)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    gravity = Gravity.END
                    visibility = View.GONE
                }
                body.addView(
                    scrollHintTv,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(10)
                    },
                )
                notesScroll.post {
                    val contentH = notesTv.height + notesScroll.paddingTop + notesScroll.paddingBottom
                    if (contentH > notesScroll.height + dp(4)) {
                        scrollHintTv.visibility = View.VISIBLE
                    }
                }
            }

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val btnInstall = FocusTrapDialog.makeButton(
                activity,
                activity.getString(R.string.update_download_install),
                primary = true,
            ).apply {
                setOnClickListener {
                    dlg.dismiss()
                    downloadAndInstall(activity, scope, info)
                }
            }
            val btnLater = FocusTrapDialog.makeButton(activity, activity.getString(R.string.update_later)).apply {
                setOnClickListener { dlg.dismiss() }
            }
            val btnSkip = FocusTrapDialog.makeButton(activity, activity.getString(R.string.update_skip)).apply {
                setOnClickListener {
                    activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_SKIPPED_VER, info.version)
                        .apply()
                    dlg.dismiss()
                }
            }

            actionButtons.addAll(listOf(btnInstall, btnLater, btnSkip))
            btnRow.addView(btnInstall, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
            btnRow.addView(btnLater, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
            btnRow.addView(btnSkip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            btnInstall
        }

        // Scroll release notes smoothly with remote UP/DOWN/Page keys while keeping D-pad focus trapped on buttons
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_PAGE_UP,
                KeyEvent.KEYCODE_PAGE_DOWN,
                KeyEvent.KEYCODE_CHANNEL_UP,
                KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    val sv = notesScrollRef
                    if (sv != null) {
                        val step = when (keyCode) {
                            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> -(sv.height * 3 / 4).coerceAtLeast(dp(100))
                            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> (sv.height * 3 / 4).coerceAtLeast(dp(100))
                            KeyEvent.KEYCODE_DPAD_UP -> -dp(72)
                            else -> dp(72)
                        }
                        sv.smoothScrollBy(0, step)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (actionButtons.isNotEmpty()) {
                        val cur = dialog.currentFocus
                        val idx = actionButtons.indexOf(cur)
                        val next = if (idx < 0) {
                            0
                        } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            (idx + 1).coerceAtMost(actionButtons.lastIndex)
                        } else {
                            (idx - 1).coerceAtLeast(0)
                        }
                        val target = actionButtons[next]
                        if (target.isInTouchMode) target.requestFocusFromTouch() else target.requestFocus()
                    }
                    true
                }
                else -> false
            }
        }
        dialog.setOnDismissListener { updateDialogShowing = false }
    }

    private fun downloadAndInstall(activity: Activity, scope: CoroutineScope, info: UpdateInfo) {
        val t = ThemeEngine.tokens
        val dp = { v: Int -> FocusTrapDialog.dp(activity, v) }
        lateinit var bar: ProgressBar
        lateinit var statusTv: TextView
        var downloadJob: Job? = null

        val dlg = FocusTrapDialog.showCustom(
            activity,
            activity.getString(R.string.update_downloading_title, info.version),
            widthDp = 460,
        ) { d, body ->
            bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = info.apkSizeBytes <= 0L
                max = 100
                progress = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    progressTintList = ColorStateList.valueOf(t.accent)
                    indeterminateTintList = ColorStateList.valueOf(t.accent)
                    progressBackgroundTintList = ColorStateList.valueOf(t.surface3)
                }
            }
            statusTv = TextView(activity).apply {
                text = activity.getString(R.string.update_downloading_bytes, "0 MB")
                setTextColor(t.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setPadding(0, dp(10), 0, dp(14))
            }
            val btnCancel = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_cancel)).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    downloadJob?.cancel()
                    d.dismiss()
                }
            }
            body.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)))
            body.addView(statusTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.addView(btnCancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            btnCancel
        }

        dlg.setOnDismissListener {
            downloadJob?.cancel()
        }

        downloadJob = scope.launch {
            val outResult = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                    val target = File(dir, "sergPlayer-update.apk")
                    val tmp = File(dir, "sergPlayer-update.apk.part")
                    if (tmp.exists()) tmp.delete()

                    if (!isTrustedGithubHttpsUrl(info.apkUrl)) {
                        error("Untrusted update URL")
                    }
                    if (info.expectedSha256.isEmpty()) {
                        error("Missing SHA-256 checksum in release-checksums.json")
                    }
                    val req = Request.Builder()
                        .url(info.apkUrl)
                        .header("User-Agent", "sergPlayer/${info.currentVersion}")
                        .build()
                    val sha256Digest = MessageDigest.getInstance("SHA-256")
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        if (!resp.request.url.isHttps) error("Insecure redirect blocked")
                        val body = resp.body ?: error("Empty response body")
                        val total = body.contentLength().takeIf { it > 0L } ?: info.apkSizeBytes
                        var downloaded = 0L
                        var lastUiMs = 0L
                        val buf = ByteArray(16 * 1024)
                        body.byteStream().use { input ->
                            FileOutputStream(tmp).use { out ->
                                while (true) {
                                    if (!isActive) throw CancellationException("Cancelled")
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    sha256Digest.update(buf, 0, n)
                                    downloaded += n
                                    val now = System.currentTimeMillis()
                                    if (now - lastUiMs >= 150L || (total > 0L && downloaded >= total)) {
                                        lastUiMs = now
                                        val dlSnap = downloaded
                                        withContext(Dispatchers.Main) {
                                            if (dlg.isShowing) {
                                                if (total > 0L) {
                                                    val pct = ((dlSnap * 100L) / total).toInt().coerceIn(0, 100)
                                                    bar.isIndeterminate = false
                                                    bar.progress = pct
                                                    statusTv.text = activity.getString(
                                                        R.string.update_downloading_progress,
                                                        formatSize(dlSnap),
                                                        formatSize(total),
                                                        pct,
                                                    )
                                                } else {
                                                    statusTv.text = activity.getString(
                                                        R.string.update_downloading_bytes,
                                                        formatSize(dlSnap),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val actualSha = sha256Digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(info.expectedSha256, ignoreCase = true)) {
                        tmp.delete()
                        error("APK SHA-256 checksum mismatch")
                    }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    target
                }
            }

            if (dlg.isShowing) dlg.dismiss()
            if (activity.isFinishing || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)) return@launch

            outResult.onFailure { err ->
                if (err is CancellationException) return@onFailure
                Toast.makeText(
                    activity,
                    activity.getString(R.string.update_error, err.message ?: err.javaClass.simpleName),
                    Toast.LENGTH_LONG,
                ).show()
            }
            outResult.onSuccess { apkFile ->
                installApkOrRequestPermission(activity, apkFile)
            }
        }
    }

    private fun installApkOrRequestPermission(activity: Activity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            Toast.makeText(activity, activity.getString(R.string.update_install_perm_hint), Toast.LENGTH_LONG).show()
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}"),
                )
                activity.startActivity(intent)
                return
            } catch (_: Throwable) {
                // Fall through and try system installer directly
            }
        }
        launchApkInstaller(activity, apkFile)
    }

    private fun launchApkInstaller(activity: Activity, apkFile: File) {
        try {
            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
            } else {
                Uri.fromFile(apkFile)
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(intent)
        } catch (e: Throwable) {
            Toast.makeText(
                activity,
                activity.getString(R.string.update_error, e.message ?: e.javaClass.simpleName),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }
}
