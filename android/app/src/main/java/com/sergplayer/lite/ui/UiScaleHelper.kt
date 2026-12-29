package com.sergplayer.lite.ui

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.util.Locale
import java.util.SimpleTimeZone
import java.util.TimeZone

/**
 * Persists and applies UI Scale (`Масштаб интерфейса`: 85% / 100% / 115% / 130%) and
 * view mode preferences (`homeView`, `sourcesView`, `sourcesTileScale`, per-category/source
 * portal view mode overrides) synchronously via SharedPreferences.
 */
object UiScaleHelper {
    private const val PREFS_NAME = "serg_ui_prefs"
    private const val KEY_UI_SCALE = "ui_scale"
    private const val KEY_HOME_VIEW = "home_view"
    private const val KEY_SOURCES_VIEW = "sources_view"
    private const val KEY_SOURCES_TILE_SCALE = "sources_tile_scale"
    private const val KEY_USER_CATALOG_MODE = "user_catalog_mode"
    private const val KEY_DEFAULT_START_SCREEN = "default_start_screen"
    private const val KEY_OPEN_LAST_CATALOG = "open_last_catalog"
    private const val KEY_LAST_CAT_URL = "last_cat_url"
    private const val KEY_LAST_CAT_TITLE = "last_cat_title"
    private const val KEY_LAST_CAT_SOURCE_TYPE = "last_cat_source_type"
    private const val KEY_LAST_CAT_IS_ROOT = "last_cat_is_root"
    private const val KEY_LAST_CAT_FORCE_LIST = "last_cat_force_list"
    private const val KEY_LAST_CAT_CATEGORY_LABEL = "last_cat_category_label"
    private const val KEY_TIMEZONE_MODE = "timezone_mode" // "auto" | "manual"
    private const val PREFIX_SCOPE_MODE = "portal_mode:"
    private var baseDensityDpi: Int = 0

    fun getTimezoneMode(ctx: Context, savedOffsetHours: Int = 0): String {
        val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = sp.getString(KEY_TIMEZONE_MODE, null)
        if (stored == "auto" || stored == "manual") return stored
        return if (savedOffsetHours != 0) "manual" else "auto"
    }

    fun setTimezoneMode(ctx: Context, mode: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TIMEZONE_MODE, if (mode == "manual") "manual" else "auto")
            .apply()
    }

    fun deviceUtcOffsetHours(): Int =
        TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3_600_000

    fun formatUtcLabel(offsetHours: Int): String =
        if (offsetHours >= 0) "UTC+$offsetHours" else "UTC$offsetHours"

    fun resolveTimeZone(ctx: Context, offsetHours: Int): TimeZone {
        val mode = getTimezoneMode(ctx, offsetHours)
        if (mode == "auto") return TimeZone.getDefault()
        val clamped = offsetHours.coerceIn(-12, 14)
        return SimpleTimeZone(clamped * 3_600_000, formatUtcLabel(clamped))
    }

    data class LastCatalog(
        val url: String,
        val title: String,
        val sourceType: String,
        val isRoot: Boolean,
        val forceList: Boolean,
        val categoryLabel: String,
    )

    fun getDefaultStartScreen(ctx: Context): String =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DEFAULT_START_SCREEN, "home")
            ?.takeIf { it == "home" || it == "sources" } ?: "home"

    fun setDefaultStartScreen(ctx: Context, screen: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEFAULT_START_SCREEN, if (screen == "sources") "sources" else "home")
            .apply()
    }

    fun isOpenLastCatalogEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_OPEN_LAST_CATALOG, false)

    fun setOpenLastCatalogEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_OPEN_LAST_CATALOG, enabled)
            .apply()
    }

    fun getLastCatalog(ctx: Context): LastCatalog? {
        val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = sp.getString(KEY_LAST_CAT_URL, "").orEmpty().trim()
        if (url.isEmpty()) return null
        return LastCatalog(
            url = url,
            title = sp.getString(KEY_LAST_CAT_TITLE, "").orEmpty(),
            sourceType = sp.getString(KEY_LAST_CAT_SOURCE_TYPE, "auto").orEmpty().ifBlank { "auto" },
            isRoot = sp.getBoolean(KEY_LAST_CAT_IS_ROOT, false),
            forceList = sp.getBoolean(KEY_LAST_CAT_FORCE_LIST, false),
            categoryLabel = sp.getString(KEY_LAST_CAT_CATEGORY_LABEL, "").orEmpty(),
        )
    }

    fun saveLastCatalog(ctx: Context, cat: LastCatalog?) {
        val ed = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (cat == null || cat.url.isBlank()) {
            ed.remove(KEY_LAST_CAT_URL)
                .remove(KEY_LAST_CAT_TITLE)
                .remove(KEY_LAST_CAT_SOURCE_TYPE)
                .remove(KEY_LAST_CAT_IS_ROOT)
                .remove(KEY_LAST_CAT_FORCE_LIST)
                .remove(KEY_LAST_CAT_CATEGORY_LABEL)
        } else {
            ed.putString(KEY_LAST_CAT_URL, cat.url)
                .putString(KEY_LAST_CAT_TITLE, cat.title)
                .putString(KEY_LAST_CAT_SOURCE_TYPE, cat.sourceType)
                .putBoolean(KEY_LAST_CAT_IS_ROOT, cat.isRoot)
                .putBoolean(KEY_LAST_CAT_FORCE_LIST, cat.forceList)
                .putString(KEY_LAST_CAT_CATEGORY_LABEL, cat.categoryLabel)
        }
        ed.apply()
    }

    fun getUiScale(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_UI_SCALE, 100)
            .coerceIn(80, 140)

    fun setUiScale(ctx: Context, scalePct: Int) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_UI_SCALE, scalePct.coerceIn(80, 140))
            .apply()
    }

    fun getHomeView(ctx: Context, fallback: String = "grid"): String =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_HOME_VIEW, null)
            ?.takeIf { it == "grid" || it == "list" }
            ?: (if (fallback == "list") "list" else "grid")

    fun setHomeView(ctx: Context, view: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HOME_VIEW, if (view == "list") "list" else "grid")
            .apply()
    }

    fun getSourcesView(ctx: Context): String =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SOURCES_VIEW, "grid")
            ?.takeIf { it == "grid" || it == "list" } ?: "grid"

    fun setSourcesView(ctx: Context, view: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SOURCES_VIEW, if (view == "list") "list" else "grid")
            .apply()
    }

    fun getSourcesTileScale(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SOURCES_TILE_SCALE, 100)
            .coerceIn(50, 150)

    fun setSourcesTileScale(ctx: Context, scalePct: Int) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SOURCES_TILE_SCALE, scalePct.coerceIn(50, 150))
            .apply()
    }

    fun portalScopeKey(rawUrl: String): String {
        val u = rawUrl.trim().lowercase(Locale.US)
        return when {
            u.startsWith("novinki://feed/") -> "feed:" + u.removePrefix("novinki://feed/").substringBefore('?').substringBefore('/')
            u.startsWith("novinki://search") -> "novinki_search:$u"
            u.startsWith("rutor://") || u.contains("rutor.") -> "src:rutor"
            u.startsWith("torrentkino://") || u.contains("torrentkino.") || u.contains("kinoduo.") -> "src:torrentkino"
            u.startsWith("filmix://") || u.contains("filmix.") -> "src:filmix"
            u.startsWith("nnm://") || u.contains("nnmclub.") -> "src:nnmclub"
            u.startsWith("liftw://") || u.contains("liftw.") -> "src:liftw"
            u.contains("seasonvar.") -> "src:seasonvar"
            u.contains("megapeer.") -> "src:megapeer"
            u.startsWith("search://") -> "global_search"
            u.startsWith("local://") -> u
            else -> "url:" + u.substringBefore('?')
        }
    }

    fun getRememberedPortalMode(ctx: Context, rawUrl: String): String? {
        val key = PREFIX_SCOPE_MODE + portalScopeKey(rawUrl)
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(key, null)
            ?.takeIf { it == "grid" || it == "list" }
    }

    fun getUserCatalogModeOverride(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_USER_CATALOG_MODE, null)
            ?.takeIf { it == "grid" || it == "list" }

    fun setRememberedPortalMode(ctx: Context, rawUrl: String, mode: String) {
        val clean = if (mode == "list") "list" else "grid"
        val key = PREFIX_SCOPE_MODE + portalScopeKey(rawUrl)
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(key, clean)
            .putString(KEY_USER_CATALOG_MODE, clean)
            .apply()
    }

    fun setGlobalCatalogModeFromSettings(ctx: Context, mode: String) {
        val clean = if (mode == "list") "list" else "grid"
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ed = prefs.edit()
        for (k in prefs.all.keys) {
            if (k.startsWith(PREFIX_SCOPE_MODE)) ed.remove(k)
        }
        ed.putString(KEY_USER_CATALOG_MODE, clean).apply()
    }

    fun resetAll(ctx: Context) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    fun wrapContext(base: Context): Context {
        val rawCfg = base.resources.configuration
        if (baseDensityDpi <= 0 && rawCfg.densityDpi > 0) {
            baseDensityDpi = rawCfg.densityDpi
        }
        val scalePct = getUiScale(base)
        val factor = scalePct / 100f
        val origDpi = if (baseDensityDpi > 0) baseDensityDpi else base.resources.displayMetrics.densityDpi
        val targetDpi = (origDpi * factor).toInt().coerceAtLeast(120)

        val cfg = Configuration(rawCfg)
        cfg.fontScale = factor
        cfg.densityDpi = targetDpi
        return LanguageManager.wrapContextWithConfig(base, cfg)
    }
}
