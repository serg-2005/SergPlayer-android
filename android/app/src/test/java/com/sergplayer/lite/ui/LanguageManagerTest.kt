package com.sergplayer.lite.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class LanguageManagerTest {

    @Test
    fun autoSelectionMatchesRegionalLocaleAndCustomInstalledPacks() {
        val builtins = LanguageManager.BUILTIN_LANGUAGES

        // Russian & CIS locales default to built-in Russian when no dedicated pack exists
        assertEquals("ru", LanguageManager.resolveLanguageMeta("auto", Locale("ru", "RU"), builtins).code)
        assertEquals("ru", LanguageManager.resolveLanguageMeta("auto", Locale("be", "BY"), builtins).code)
        assertEquals("ru", LanguageManager.resolveLanguageMeta("auto", Locale("kk", "KZ"), builtins).code)
        assertEquals("ru", LanguageManager.resolveLanguageMeta("auto", Locale("uk", "UA"), builtins).code)

        // International locales default to built-in English
        assertEquals("en", LanguageManager.resolveLanguageMeta("auto", Locale("en", "US"), builtins).code)
        assertEquals("en", LanguageManager.resolveLanguageMeta("auto", Locale("de", "DE"), builtins).code)
        assertEquals("en", LanguageManager.resolveLanguageMeta("auto", Locale("fr", "FR"), builtins).code)

        // Once a user adds a custom pack (e.g. Ukrainian or German), "auto" selects it automatically!
        val withCustom = builtins + listOf(
            LanguageManager.LanguageMeta("uk", "Українська", "uk-UA", fallbackCode = "ru", builtin = false),
            LanguageManager.LanguageMeta("de", "Deutsch", "de-DE", fallbackCode = "en", builtin = false),
        )
        assertEquals("uk", LanguageManager.resolveLanguageMeta("auto", Locale("uk", "UA"), withCustom).code)
        assertEquals("de", LanguageManager.resolveLanguageMeta("auto", Locale("de", "AT"), withCustom).code)

        // Explicit manual override ignores system locale
        assertEquals("en", LanguageManager.resolveLanguageMeta("en", Locale("ru", "RU"), withCustom).code)
        assertEquals("de", LanguageManager.resolveLanguageMeta("de", Locale("ru", "RU"), withCustom).code)
    }

    @Test
    fun parseLanguagePackJsonSupportsStructuredFlatAndRejectsInvalid() {
        val structured = """
            {
              "code": "uk",
              "name": "Українська",
              "locale": "uk-UA",
              "fallback": "ru",
              "strings": {
                "nav_home": "Головна",
                "nav_settings": "Налаштування"
              }
            }
        """.trimIndent()
        val r1 = LanguageManager.parseLanguagePackJson(structured)
        assertTrue(r1.isSuccess)
        val p1 = r1.getOrThrow()
        assertEquals("uk", p1.meta.code)
        assertEquals("Українська", p1.meta.nativeName)
        assertEquals("ru", p1.meta.fallbackCode)
        assertEquals("Головна", p1.strings["nav_home"])

        val flat = """
            {
              "_code": "de",
              "_name": "Deutsch",
              "nav_home": "Startseite",
              "nav_search": "Suche"
            }
        """.trimIndent()
        val r2 = LanguageManager.parseLanguagePackJson(flat)
        assertTrue(r2.isSuccess)
        val p2 = r2.getOrThrow()
        assertEquals("de", p2.meta.code)
        assertEquals("en", p2.meta.fallbackCode)
        assertEquals("Startseite", p2.strings["nav_home"])

        // Invalid packs rejected cleanly
        assertTrue(LanguageManager.parseLanguagePackJson("""{"code":"invalid_code_123","name":"X","strings":{"a":"b"}}""").isFailure)
        assertTrue(LanguageManager.parseLanguagePackJson("""{"code":"es","name":"Español","strings":{}}""").isFailure)
        assertTrue(LanguageManager.parseLanguagePackJson("not json").isFailure)
    }

    @Test
    fun utcLabelFormattingCoversNegativeZeroAndPositiveOffsets() {
        assertEquals("UTC-12", UiScaleHelper.formatUtcLabel(-12))
        assertEquals("UTC-5", UiScaleHelper.formatUtcLabel(-5))
        assertEquals("UTC+0", UiScaleHelper.formatUtcLabel(0))
        assertEquals("UTC+3", UiScaleHelper.formatUtcLabel(3))
        assertEquals("UTC+14", UiScaleHelper.formatUtcLabel(14))
    }
}
