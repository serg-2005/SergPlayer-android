package com.sergplayer.lite.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Environment
import com.sergplayer.lite.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Extensible interface language module for sergPlayer:
 *  - Supports automatic language detection from device regional settings (`"auto"`).
 *  - Ships built-in languages (`ru`, `en`) and allows adding new languages dynamically
 *    via JSON language packs (from URL or local `.json` file), plus exporting a ready-to-translate template.
 *  - Wraps Android `Context` / `Resources` so every `getString(R.string.*)` call across the app
 *    automatically uses the selected built-in or user-added language with safe fallback.
 */
object LanguageManager {
    const val MODE_AUTO = "auto"
    private const val PREFS_NAME = "serg_lang_prefs"
    private const val KEY_SELECTED = "selected_lang"
    private const val KEY_CUSTOM_INDEX = "custom_langs_json"
    private const val LANG_DIR = "languages"

    private val CODE_RE = Regex("""^[a-z]{2,3}(?:-[a-z0-9]{2,4})?$""")
    private val CIS_RUSSIAN_FALLBACK_LANGS = setOf("ru", "be", "kk", "ky", "tg", "uz", "uk")

    data class LanguageMeta(
        val code: String,
        val nativeName: String,
        val bcp47: String,
        val fallbackCode: String = "en",
        val builtin: Boolean = false,
    )

    data class ParsedLanguagePack(
        val meta: LanguageMeta,
        val strings: Map<String, String>,
    )

    val BUILTIN_LANGUAGES: List<LanguageMeta> = listOf(
        LanguageMeta(code = "ru", nativeName = "Русский", bcp47 = "ru-RU", fallbackCode = "ru", builtin = true),
        LanguageMeta(code = "en", nativeName = "English", bcp47 = "en-US", fallbackCode = "en", builtin = true),
    )

    @Volatile
    private var lastActiveCode: String = "ru"

    private val cachedCustomStrings = ConcurrentHashMap<String, Map<String, String>>()
    private val resIdNameCache = ConcurrentHashMap<Int, String>()

    fun getSelectedMode(ctx: Context): String =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SELECTED, MODE_AUTO)
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.ifBlank { MODE_AUTO }
            ?: MODE_AUTO

    fun setSelectedMode(ctx: Context, mode: String) {
        val clean = mode.trim().lowercase(Locale.ROOT).ifBlank { MODE_AUTO }
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SELECTED, clean)
            .apply()
    }

    fun resetToAuto(ctx: Context) {
        setSelectedMode(ctx, MODE_AUTO)
    }

    fun getCustomLanguages(ctx: Context): List<LanguageMeta> {
        val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM_INDEX, "[]")
            .orEmpty()
        return parseCustomIndexJson(raw)
    }

    fun listAllLanguages(ctx: Context): List<LanguageMeta> {
        val custom = getCustomLanguages(ctx)
        val byCode = LinkedHashMap<String, LanguageMeta>()
        for (b in BUILTIN_LANGUAGES) byCode[b.code] = b
        for (c in custom) {
            val existing = byCode[c.code]
            byCode[c.code] = if (existing != null) c.copy(builtin = false) else c
        }
        return byCode.values.toList()
    }

    /** Reads the device's true system locale (unaffected by our own `Locale.setDefault`). */
    fun getSystemLocale(): Locale {
        return try {
            val sysCfg = Resources.getSystem().configuration
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !sysCfg.locales.isEmpty) {
                sysCfg.locales[0]
            } else {
                @Suppress("DEPRECATION")
                sysCfg.locale ?: Locale.getDefault()
            }
        } catch (_: Throwable) {
            Locale.getDefault()
        }
    }

    /**
     * Pure resolution logic for `"auto"` or explicit language code against installed languages.
     */
    fun resolveLanguageMeta(
        selectedMode: String,
        systemLocale: Locale,
        installed: List<LanguageMeta>,
    ): LanguageMeta {
        val normSel = selectedMode.trim().lowercase(Locale.ROOT)
        if (normSel.isNotEmpty() && normSel != MODE_AUTO) {
            installed.firstOrNull { it.code.equals(normSel, ignoreCase = true) }?.let { return it }
            val primarySel = normSel.substringBefore('-')
            installed.firstOrNull { it.code.equals(primarySel, ignoreCase = true) }?.let { return it }
        }

        val sysLang = systemLocale.language.lowercase(Locale.ROOT)
        val sysCountry = systemLocale.country.lowercase(Locale.ROOT)
        val fullTag = if (sysCountry.isNotEmpty()) "$sysLang-$sysCountry" else sysLang

        // 1. Exact full tag match (e.g. "pt-br")
        installed.firstOrNull { it.code.equals(fullTag, ignoreCase = true) }?.let { return it }
        // 2. Exact primary language code match (e.g. "uk", "de", "ru", "en")
        installed.firstOrNull { it.code.equals(sysLang, ignoreCase = true) }?.let { return it }
        // 3. Regional fallback for CIS languages when dedicated pack is not installed
        if (sysLang in CIS_RUSSIAN_FALLBACK_LANGS || sysCountry in setOf("ru", "by", "kz")) {
            installed.firstOrNull { it.code == "ru" }?.let { return it }
        }
        // 4. Default international fallback
        return installed.firstOrNull { it.code == "en" }
            ?: installed.firstOrNull()
            ?: BUILTIN_LANGUAGES[0]
    }

    fun resolveActiveMeta(ctx: Context): LanguageMeta {
        val meta = resolveLanguageMeta(getSelectedMode(ctx), getSystemLocale(), listAllLanguages(ctx))
        lastActiveCode = meta.code
        return meta
    }

    fun activeLanguageCode(ctx: Context? = null): String =
        if (ctx != null) resolveActiveMeta(ctx).code else lastActiveCode

    fun isRussian(ctx: Context? = null): Boolean =
        activeLanguageCode(ctx).substringBefore('-') == "ru"

    fun activeLocale(ctx: Context): Locale = localeFromBcp47(resolveActiveMeta(ctx).bcp47)

    fun activeBcp47Tag(ctx: Context): String = resolveActiveMeta(ctx).bcp47

    fun localeFromBcp47(tag: String): Locale {
        val clean = tag.trim().replace('_', '-')
        if (clean.isEmpty()) return Locale("ru", "RU")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Locale.forLanguageTag(clean)
        } else {
            val parts = clean.split('-')
            if (parts.size >= 2) Locale(parts[0], parts[1]) else Locale(parts[0])
        }
    }

    /**
     * Pure parser & validator for external JSON language packs.
     * Supports both structured `{ "code", "name", "locale", "fallback", "strings": { ... } }`
     * and flat `{ "_code", "_name", "nav_home": "..." }` formats.
     */
    fun parseLanguagePackJson(jsonText: String): Result<ParsedLanguagePack> {
        val obj = try {
            JSONObject(jsonText.trim().removePrefix("\uFEFF"))
        } catch (e: Throwable) {
            return Result.failure(IllegalArgumentException("Invalid JSON: ${e.message}"))
        }

        val rawCode = obj.optString("code", "").ifBlank { obj.optString("_code", "") }
            .trim()
            .lowercase(Locale.ROOT)
            .replace('_', '-')
        if (!CODE_RE.matches(rawCode)) {
            return Result.failure(IllegalArgumentException("Invalid language code (expected ISO 639-1, e.g. 'uk', 'de', 'es')"))
        }
        val nativeName = obj.optString("name", "")
            .ifBlank { obj.optString("nativeName", "") }
            .ifBlank { obj.optString("_name", "") }
            .trim()
        if (nativeName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Missing language 'name'"))
        }
        val bcp47 = obj.optString("locale", "")
            .ifBlank { obj.optString("bcp47", "") }
            .ifBlank { obj.optString("_locale", "") }
            .trim()
            .ifBlank { rawCode }
        val fallback = obj.optString("fallback", "")
            .ifBlank { obj.optString("_fallback", "") }
            .trim()
            .lowercase(Locale.ROOT)
            .takeIf { it == "ru" || it == "en" }
            ?: if (rawCode.substringBefore('-') in CIS_RUSSIAN_FALLBACK_LANGS) "ru" else "en"

        val stringsObj = obj.optJSONObject("strings")
        val map = LinkedHashMap<String, String>()
        if (stringsObj != null) {
            val it = stringsObj.keys()
            while (it.hasNext()) {
                val k = it.next().trim()
                if (k.isEmpty()) continue
                val v = stringsObj.optString(k, "")
                if (v.isNotEmpty()) map[k] = v
            }
        } else {
            val metaKeys = setOf("code", "_code", "name", "nativeName", "_name", "locale", "bcp47", "_locale", "fallback", "_fallback", "version")
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next().trim()
                if (k.isEmpty() || k in metaKeys || k.startsWith("_")) continue
                val v = obj.optString(k, "")
                if (v.isNotEmpty()) map[k] = v
            }
        }

        if (map.isEmpty()) {
            return Result.failure(IllegalArgumentException("Language pack contains no string entries"))
        }

        return Result.success(
            ParsedLanguagePack(
                meta = LanguageMeta(
                    code = rawCode,
                    nativeName = nativeName,
                    bcp47 = bcp47,
                    fallbackCode = fallback,
                    builtin = false,
                ),
                strings = map,
            ),
        )
    }

    fun installLanguagePackJson(ctx: Context, jsonText: String): Result<LanguageMeta> {
        val parsed = parseLanguagePackJson(jsonText).getOrElse { return Result.failure(it) }
        return try {
            val dir = File(ctx.filesDir, LANG_DIR).apply { mkdirs() }
            val outObj = JSONObject()
                .put("code", parsed.meta.code)
                .put("name", parsed.meta.nativeName)
                .put("locale", parsed.meta.bcp47)
                .put("fallback", parsed.meta.fallbackCode)
            val strObj = JSONObject()
            for ((k, v) in parsed.strings) strObj.put(k, v)
            outObj.put("strings", strObj)

            File(dir, "${parsed.meta.code}.json").writeText(outObj.toString(2), Charsets.UTF_8)

            val existing = getCustomLanguages(ctx).filterNot { it.code.equals(parsed.meta.code, ignoreCase = true) }.toMutableList()
            existing.add(parsed.meta)
            saveCustomIndex(ctx, existing)
            cachedCustomStrings[parsed.meta.code] = parsed.strings
            Result.success(parsed.meta)
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun installLanguagePackFromUrl(ctx: Context, rawUrl: String): Result<LanguageMeta> = withContext(Dispatchers.IO) {
        val cleanUrl = rawUrl.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) && !cleanUrl.startsWith("https://", ignoreCase = true)) {
            return@withContext Result.failure(IllegalArgumentException("URL must start with http:// or https://"))
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 12_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException("HTTP $code"))
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            installLanguagePackJson(ctx, body)
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    fun deleteCustomLanguage(ctx: Context, code: String): Boolean {
        val clean = code.trim().lowercase(Locale.ROOT)
        val file = File(File(ctx.filesDir, LANG_DIR), "$clean.json")
        if (file.exists()) file.delete()
        cachedCustomStrings.remove(clean)
        val updated = getCustomLanguages(ctx).filterNot { it.code.equals(clean, ignoreCase = true) }
        saveCustomIndex(ctx, updated)
        if (getSelectedMode(ctx).equals(clean, ignoreCase = true)) {
            setSelectedMode(ctx, MODE_AUTO)
        }
        return true
    }

    /**
     * Exports all app string keys & current values as a ready-to-edit JSON template.
     */
    fun exportTemplateJson(ctx: Context): Result<String> {
        return try {
            val active = resolveActiveMeta(ctx)
            val stringsObj = JSONObject()
            val fields = R.string::class.java.declaredFields.sortedBy { it.name }
            for (f in fields) {
                try {
                    val id = f.getInt(null)
                    val value = ctx.getString(id)
                    stringsObj.put(f.name, value)
                } catch (_: Throwable) {
                }
            }
            val root = JSONObject()
                .put("code", "xx")
                .put("name", "My Language")
                .put("locale", "xx-XX")
                .put("fallback", if (active.code == "ru") "ru" else "en")
                .put("strings", stringsObj)

            val targetDir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
            targetDir.mkdirs()
            val outFile = File(targetDir, "sergplayer-lang-template.json")
            outFile.writeText(root.toString(2), Charsets.UTF_8)
            Result.success(outFile.absolutePath)
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private fun loadCustomStrings(ctx: Context, code: String): Map<String, String> {
        cachedCustomStrings[code]?.let { return it }
        val file = File(File(ctx.filesDir, LANG_DIR), "$code.json")
        if (!file.isFile) return emptyMap()
        return try {
            val parsed = parseLanguagePackJson(file.readText(Charsets.UTF_8)).getOrNull()
            val map = parsed?.strings ?: emptyMap()
            cachedCustomStrings[code] = map
            map
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun parseCustomIndexJson(raw: String): List<LanguageMeta> {
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val code = o.optString("code", "").trim().lowercase(Locale.ROOT)
                val name = o.optString("name", "").trim()
                if (code.isEmpty() || name.isEmpty()) return@mapNotNull null
                LanguageMeta(
                    code = code,
                    nativeName = name,
                    bcp47 = o.optString("locale", code).ifBlank { code },
                    fallbackCode = o.optString("fallback", "en").ifBlank { "en" },
                    builtin = false,
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveCustomIndex(ctx: Context, list: List<LanguageMeta>) {
        val arr = JSONArray()
        for (m in list) {
            arr.put(
                JSONObject()
                    .put("code", m.code)
                    .put("name", m.nativeName)
                    .put("locale", m.bcp47)
                    .put("fallback", m.fallbackCode),
            )
        }
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_INDEX, arr.toString())
            .apply()
    }

    /**
     * Applies the active language (built-in locale or custom JSON pack with fallback locale)
     * onto `cfg` and returns the wrapped `Context` ready for `Activity.attachBaseContext`.
     */
    fun wrapContextWithConfig(base: Context, cfg: Configuration): Context {
        val active = resolveActiveMeta(base)
        val hasCustomPack = !active.builtin || File(File(base.filesDir, LANG_DIR), "${active.code}.json").isFile
        val customStrings = if (hasCustomPack) loadCustomStrings(base, active.code) else emptyMap()

        // Base Android resource locale: for custom packs without res/values-<code>, use its fallback ("ru" or "en")
        val resLocale = if (active.builtin) {
            localeFromBcp47(active.bcp47)
        } else {
            val fb = if (active.fallbackCode == "ru") "ru-RU" else "en-US"
            localeFromBcp47(fb)
        }
        val displayLocale = localeFromBcp47(active.bcp47)
        Locale.setDefault(displayLocale)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            cfg.setLocale(resLocale)
        } else {
            @Suppress("DEPRECATION")
            cfg.locale = resLocale
        }

        val localizedBase = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            base.createConfigurationContext(cfg)
        } else {
            @Suppress("DEPRECATION")
            base.resources.updateConfiguration(cfg, base.resources.displayMetrics)
            base
        }

        return if (customStrings.isNotEmpty()) {
            LanguageContextWrapper(localizedBase, displayLocale, customStrings)
        } else {
            localizedBase
        }
    }

    private class LanguageContextWrapper(
        base: Context,
        private val displayLocale: Locale,
        private val overrides: Map<String, String>,
    ) : ContextWrapper(base) {
        private var wrappedRes: Resources? = null

        override fun getResources(): Resources {
            val cached = wrappedRes
            if (cached != null) return cached
            val res = LanguageResources(super.getResources(), displayLocale, overrides)
            wrappedRes = res
            return res
        }
    }

    @Suppress("DEPRECATION")
    private class LanguageResources(
        private val baseRes: Resources,
        private val displayLocale: Locale,
        private val overrides: Map<String, String>,
    ) : Resources(baseRes.assets, baseRes.displayMetrics, baseRes.configuration) {

        private fun lookupOverride(id: Int): String? {
            val entryName = resIdNameCache[id] ?: try {
                baseRes.getResourceEntryName(id).also { resIdNameCache[id] = it }
            } catch (_: Throwable) {
                ""
            }
            if (entryName.isEmpty()) return null
            return overrides[entryName]
        }

        override fun getText(id: Int): CharSequence = lookupOverride(id) ?: baseRes.getText(id)

        override fun getText(id: Int, def: CharSequence?): CharSequence =
            lookupOverride(id) ?: baseRes.getText(id, def)

        override fun getString(id: Int): String = lookupOverride(id) ?: baseRes.getString(id)

        override fun getString(id: Int, vararg formatArgs: Any?): String {
            val raw = lookupOverride(id) ?: return baseRes.getString(id, *formatArgs)
            return try {
                String.format(displayLocale, raw, *formatArgs)
            } catch (_: Throwable) {
                raw
            }
        }
    }
}
