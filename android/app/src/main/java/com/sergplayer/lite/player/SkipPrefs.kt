package com.sergplayer.lite.player

import android.content.Context
import com.sergplayer.lite.CoreBridge
import org.json.JSONObject

data class ManualIntroRange(
    val startSec: Int,
    val endSec: Int,
) {
    val lengthSec: Int get() = endSec - startSec
    fun isValid(): Boolean =
        startSec >= 0 &&
            endSec > startSec &&
            lengthSec in SkipPrefs.MIN_MANUAL_INTRO_LEN_SEC..SkipPrefs.MAX_MANUAL_INTRO_LEN_SEC
}

data class ManualSeriesSkipRanges(
    val intro: ManualIntroRange? = null,
    val preview: ManualIntroRange? = null,
) {
    val hasAny: Boolean get() = intro?.isValid() == true || preview?.isValid() == true
}

/**
 * Playback smart-skip preferences persisted synchronously via SharedPreferences.
 */
object SkipPrefs {
    private const val PREFS_NAME = "serg_skip_prefs"
    private const val KEY_SKIP_INTRO = "skipIntroEnabled"
    private const val KEY_SKIP_PREVIEW = "skipPreviewEnabled"
    private const val KEY_COUNTDOWN_SEC = "skipCountdownSec"
    private const val KEY_SEASON_PREMIERE_3X = "skipSeasonPremiere3x"
    private const val KEY_MIN_INTRO_SEC = "skipMinIntroSec"
    private const val KEY_SERIES_MANUAL_INTROS = "seriesManualIntroMap"
    private const val KEY_LEGACY_MIGRATED_TO_CORE = "skipLegacyMigratedToCore"

    const val MIN_MANUAL_INTRO_LEN_SEC = 5
    const val MAX_MANUAL_INTRO_LEN_SEC = 300
    private const val MAX_SERIES_ENTRIES = 300

    val COUNTDOWN_OPTIONS = listOf(3, 5, 6, 8, 10, 15)
    val MIN_INTRO_OPTIONS = listOf(5, 8, 10, 15, 20, 30)

    fun isSkipIntroEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SKIP_INTRO, true)

    fun setSkipIntroEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SKIP_INTRO, enabled)
            .apply()
    }

    fun isSkipPreviewEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SKIP_PREVIEW, true)

    fun setSkipPreviewEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SKIP_PREVIEW, enabled)
            .apply()
    }

    fun getSkipCountdownSec(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_COUNTDOWN_SEC, 6)
            .coerceIn(3, 15)

    fun setSkipCountdownSec(ctx: Context, sec: Int) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_COUNTDOWN_SEC, sec.coerceIn(3, 15))
            .apply()
    }

    fun isSeasonPremiere3xEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEASON_PREMIERE_3X, true)

    fun setSeasonPremiere3xEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SEASON_PREMIERE_3X, enabled)
            .apply()
    }

    fun getSkipMinIntroSec(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_MIN_INTRO_SEC, 10)
            .coerceIn(5, 30)

    fun setSkipMinIntroSec(ctx: Context, sec: Int) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_MIN_INTRO_SEC, sec.coerceIn(5, 30))
            .apply()
    }

    fun normalizeSkipKey(seriesKey: String): String {
        val k = seriesKey.trim()
        return when {
            k.startsWith("card:novinki:", ignoreCase = true) -> "card:" + k.substring("card:novinki:".length)
            k.startsWith("novinki:", ignoreCase = true) -> "card:" + k.substring("novinki:".length)
            else -> k
        }
    }

    /**
     * One-time migration of legacy SharedPreferences manual skip intervals into Rust SQLite
     * so they belong to the active profile and sync across webOS & Android.
     */
    fun migrateLegacyToCoreOnce(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_LEGACY_MIGRATED_TO_CORE, false)) return
        val raw = prefs.getString(KEY_SERIES_MANUAL_INTROS, null).orEmpty()
        if (raw.isBlank()) {
            prefs.edit().putBoolean(KEY_LEGACY_MIGRATED_TO_CORE, true).apply()
            return
        }
        try {
            val mapObj = JSONObject(raw)
            val normalized = JSONObject()
            val it = mapObj.keys()
            while (it.hasNext()) {
                val origKey = it.next()
                val valObj = mapObj.opt(origKey)
                if (origKey.isNotBlank() && valObj != null) {
                    normalized.put(normalizeSkipKey(origKey), valObj)
                }
            }
            val resp = CoreBridge.callSync("skipPrefs.importLegacy", JSONObject().put("rawJson", normalized.toString()))
            if (resp.optBoolean("ok")) {
                prefs.edit().putBoolean(KEY_LEGACY_MIGRATED_TO_CORE, true).apply()
            }
        } catch (_: Throwable) {}
    }

    /**
     * Returns user-configured per-series manual intro & preview/recap intervals.
     * Prefers Rust SQLite (`skipPrefs.get`) for per-profile sync, falling back to SharedPreferences.
     */
    fun getSeriesSkipRanges(ctx: Context, seriesKey: String): ManualSeriesSkipRanges {
        val key = normalizeSkipKey(seriesKey)
        if (key.isEmpty()) return ManualSeriesSkipRanges()
        try {
            val resp = CoreBridge.callSync("skipPrefs.get", JSONObject().put("seriesKey", key))
            if (resp.optBoolean("ok")) {
                val data = CoreBridge.optDataObject(resp)
                return if (data.length() > 0) parseSeriesEntry(data) else ManualSeriesSkipRanges()
            }
        } catch (_: Throwable) {}
        val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SERIES_MANUAL_INTROS, null)
            .orEmpty()
        if (raw.isBlank()) return ManualSeriesSkipRanges()
        return try {
            val root = JSONObject(raw)
            val lookup = if (root.has(key)) key else seriesKey.trim()
            if (!root.has(lookup) || root.isNull(lookup)) return ManualSeriesSkipRanges()
            parseSeriesEntry(root.opt(lookup))
        } catch (_: Throwable) {
            ManualSeriesSkipRanges()
        }
    }

    /**
     * Saves (or removes when both ranges are null/invalid) per-series manual skip ranges.
     */
    fun setSeriesSkipRanges(ctx: Context, seriesKey: String, ranges: ManualSeriesSkipRanges) {
        val key = normalizeSkipKey(seriesKey)
        if (key.isEmpty()) return
        val clean = ManualSeriesSkipRanges(
            intro = ranges.intro?.takeIf { it.isValid() },
            preview = ranges.preview?.takeIf { it.isValid() },
        )
        try {
            val payload = JSONObject().put("seriesKey", key)
            clean.intro?.let { payload.put("intro", JSONObject().put("startSec", it.startSec).put("endSec", it.endSec)) }
            clean.preview?.let { payload.put("preview", JSONObject().put("startSec", it.startSec).put("endSec", it.endSec)) }
            val resp = CoreBridge.callSync("skipPrefs.set", payload)
            if (resp.optBoolean("ok")) return
        } catch (_: Throwable) {}
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SERIES_MANUAL_INTROS, null).orEmpty()
        val ordered = LinkedHashMap<String, ManualSeriesSkipRanges>()
        if (raw.isNotBlank()) {
            try {
                val root = JSONObject(raw)
                val it = root.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val parsed = parseSeriesEntry(root.opt(k))
                    if (k.isNotBlank() && parsed.hasAny) {
                        ordered[k] = parsed
                    }
                }
            } catch (_: Throwable) {}
        }
        ordered.remove(key)
        if (clean.hasAny) {
            ordered[key] = clean
        }
        while (ordered.size > MAX_SERIES_ENTRIES) {
            val eldest = ordered.keys.firstOrNull() ?: break
            ordered.remove(eldest)
        }
        val out = JSONObject()
        for ((k, v) in ordered) {
            val itemObj = JSONObject()
            v.intro?.let { itemObj.put("intro", JSONObject().put("start", it.startSec).put("end", it.endSec)) }
            v.preview?.let { itemObj.put("preview", JSONObject().put("start", it.startSec).put("end", it.endSec)) }
            out.put(k, itemObj)
        }
        prefs.edit().putString(KEY_SERIES_MANUAL_INTROS, out.toString()).apply()
    }

    private fun parseSeriesEntry(entry: Any?): ManualSeriesSkipRanges = when (entry) {
        is JSONObject -> {
            if (entry.has("intro") || entry.has("preview")) {
                ManualSeriesSkipRanges(
                    intro = parseSingleRange(entry.opt("intro"))?.takeIf { it.isValid() },
                    preview = parseSingleRange(entry.opt("preview"))?.takeIf { it.isValid() },
                )
            } else {
                // Legacy single-range object { start, end }
                ManualSeriesSkipRanges(
                    intro = parseSingleRange(entry)?.takeIf { it.isValid() },
                )
            }
        }
        is Number -> {
            val e = entry.toInt()
            ManualSeriesSkipRanges(
                intro = if (e >= MIN_MANUAL_INTRO_LEN_SEC) ManualIntroRange(0, e).takeIf { it.isValid() } else null,
            )
        }
        else -> ManualSeriesSkipRanges()
    }

    private fun parseSingleRange(entry: Any?): ManualIntroRange? = when (entry) {
        is JSONObject -> {
            val s = if (entry.has("startSec")) entry.optInt("startSec", -1) else entry.optInt("start", -1)
            val e = if (entry.has("endSec")) entry.optInt("endSec", -1) else entry.optInt("end", -1)
            if (s >= 0 && e > s) ManualIntroRange(s, e) else null
        }
        else -> null
    }
}
