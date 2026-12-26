package com.sergplayer.lite.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import com.sergplayer.lite.R
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Full native port of `aSergPlayer4/app/src/core/skins.ts`.
 * Includes all 10 built-in skins (`default`, `oled`, `midnight`, `graphite`,
 * `forest`, `ocean`, `wine`, `sand`, `classic` ForkPlayer, `neon`) plus
 * user-imported JSON skins (`schema: 1`).
 *
 * Uses zero-cost procedural drawables for 9 skins, and decodes
 * `bg_skin_classic.jpg` downsampled as RGB_565 ONLY while `classic` is active.
 */
object ThemeEngine {

    data class SkinTokens(
        val bg0: Int,
        val bg1: Int,
        val bg2: Int,
        val surface: Int,
        val surface2: Int,
        val surface3: Int,
        val stroke: Int,
        val strokeStrong: Int,
        val text: Int,
        val text2: Int,
        val text3: Int,
        val accent: Int,
        val accent2: Int,
        val accentSoft: Int,
        val danger: Int,
        val ok: Int,
        val warn: Int,
        val glow1: Int,
        val glow2: Int,
    )

    data class SkinDef(
        val id: String,
        val name: String,
        val descRu: String,
        val descEn: String,
        val radius: String, // "sharp" | "soft" | "round"
        val font: String,   // "sans" | "serif" | "mono"
        val body: String,   // "gradient" | "flat"
        val isClassic: Boolean,
        val builtin: Boolean,
        val scrim: Int,
        val tokens: SkinTokens,
    )

    private val BASE = SkinTokens(
        bg0 = c("#070b12"),
        bg1 = c("#0b111c"),
        bg2 = c("#111a28"),
        surface = rgba(255, 255, 255, 0.055f),
        surface2 = rgba(255, 255, 255, 0.09f),
        surface3 = rgba(255, 255, 255, 0.14f),
        stroke = rgba(255, 255, 255, 0.11f),
        strokeStrong = rgba(255, 255, 255, 0.22f),
        text = c("#eef3fb"),
        text2 = c("#a7b6cb"),
        text3 = c("#7286a1"),
        accent = c("#5b8cff"),
        accent2 = c("#8b5cf6"),
        accentSoft = rgba(91, 140, 255, 0.35f),
        danger = c("#f05252"),
        ok = c("#34d399"),
        warn = c("#fbbf24"),
        glow1 = rgba(91, 140, 255, 0.18f),
        glow2 = rgba(139, 92, 246, 0.14f),
    )

    val builtInSkins: List<SkinDef> = listOf(
        SkinDef(
            id = "default",
            name = "sergPlayer Dark",
            descRu = "Базовый тёмный скин sergPlayer с синим акцентом.",
            descEn = "Default dark sergPlayer skin with blue accent.",
            radius = "soft", font = "sans", body = "gradient", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE,
        ),
        SkinDef(
            id = "oled",
            name = "OLED Black",
            descRu = "Чистый чёрный фон для OLED-панелей; минимум свечения.",
            descEn = "Pure black background for OLED screens; minimal glow.",
            radius = "soft", font = "sans", body = "flat", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = c("#000000"), bg1 = c("#000000"), bg2 = c("#070707"),
                surface = rgba(255, 255, 255, 0.035f),
                surface2 = rgba(255, 255, 255, 0.06f),
                surface3 = rgba(255, 255, 255, 0.1f),
                stroke = rgba(255, 255, 255, 0.12f),
                strokeStrong = rgba(255, 255, 255, 0.24f),
                text = c("#f5f5f5"), text2 = c("#b7b7b7"), text3 = c("#818181"),
                accent = c("#f2f2f2"), accent2 = c("#9aa0a6"),
                accentSoft = rgba(242, 242, 242, 0.25f),
                glow1 = Color.TRANSPARENT, glow2 = Color.TRANSPARENT,
            ),
        ),
        SkinDef(
            id = "midnight",
            name = "Midnight Blue",
            descRu = "Глубокий синий фон с голубым акцентом.",
            descEn = "Deep navy background with cyan-blue accent.",
            radius = "round", font = "sans", body = "gradient", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = c("#030814"), bg1 = c("#061226"), bg2 = c("#0a1c38"),
                surface = rgba(125, 180, 255, 0.07f),
                surface2 = rgba(125, 180, 255, 0.11f),
                surface3 = rgba(125, 180, 255, 0.17f),
                stroke = rgba(125, 180, 255, 0.16f),
                strokeStrong = rgba(125, 180, 255, 0.3f),
                text = c("#eef5ff"), text2 = c("#a8bdd9"), text3 = c("#7189a8"),
                accent = c("#38bdf8"), accent2 = c("#6366f1"),
                accentSoft = rgba(56, 189, 248, 0.32f),
                glow1 = rgba(56, 189, 248, 0.2f), glow2 = rgba(99, 102, 241, 0.18f),
            ),
        ),
        SkinDef(
            id = "graphite",
            name = "Graphite Orange",
            descRu = "Графитовый интерфейс с оранжевым акцентом и резкими углами.",
            descEn = "Graphite interface with orange accent and sharp corners.",
            radius = "sharp", font = "sans", body = "gradient", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = c("#101010"), bg1 = c("#151515"), bg2 = c("#1e1e1e"),
                surface = rgba(255, 255, 255, 0.05f),
                surface2 = rgba(255, 255, 255, 0.08f),
                surface3 = rgba(255, 255, 255, 0.13f),
                stroke = rgba(255, 255, 255, 0.13f),
                strokeStrong = rgba(255, 255, 255, 0.24f),
                text = c("#f2f2f2"), text2 = c("#b9b9b9"), text3 = c("#858585"),
                accent = c("#f97316"), accent2 = c("#fbbf24"),
                accentSoft = rgba(249, 115, 22, 0.32f),
                glow1 = rgba(249, 115, 22, 0.17f), glow2 = rgba(251, 191, 36, 0.1f),
            ),
        ),
        SkinDef(
            id = "forest",
            name = "Deep Forest",
            descRu = "Тёмно-зелёный скин с мягким лаймовым свечением.",
            descEn = "Dark forest green skin with soft lime glow.",
            radius = "soft", font = "sans", body = "gradient", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = c("#06110b"), bg1 = c("#0a1b12"), bg2 = c("#10281a"),
                surface = rgba(110, 230, 160, 0.06f),
                surface2 = rgba(110, 230, 160, 0.1f),
                surface3 = rgba(110, 230, 160, 0.16f),
                stroke = rgba(110, 230, 160, 0.14f),
                strokeStrong = rgba(110, 230, 160, 0.26f),
                text = c("#effff5"), text2 = c("#b0c9ba"), text3 = c("#7b9685"),
                accent = c("#4ade80"), accent2 = c("#22c55e"),
                accentSoft = rgba(74, 222, 128, 0.3f),
                glow1 = rgba(74, 222, 128, 0.16f), glow2 = rgba(34, 197, 94, 0.12f),
            ),
        ),
        SkinDef(
            id = "ocean",
            name = "Ocean Teal",
            descRu = "Морской бирюзовый скин с плавными формами.",
            descEn = "Deep ocean teal skin with smooth rounded shapes.",
            radius = "round", font = "sans", body = "gradient", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = c("#041216"), bg1 = c("#06232a"), bg2 = c("#0a333d"),
                surface = rgba(94, 234, 212, 0.06f),
                surface2 = rgba(94, 234, 212, 0.1f),
                surface3 = rgba(94, 234, 212, 0.16f),
                stroke = rgba(94, 234, 212, 0.15f),
                strokeStrong = rgba(94, 234, 212, 0.27f),
                text = c("#effcff"), text2 = c("#a9c9cf"), text3 = c("#71949b"),
                accent = c("#2dd4bf"), accent2 = c("#0ea5e9"),
                accentSoft = rgba(45, 212, 191, 0.3f),
                glow1 = rgba(45, 212, 191, 0.17f), glow2 = rgba(14, 165, 233, 0.14f),
            ),
        ),
        SkinDef(
            id = "wine",
            name = "Wine Rose",
            descRu = "Винный фон с розово-красным акцентом.",
            descEn = "Burgundy background with rose-crimson accent.",
            radius = "soft", font = "serif", body = "gradient", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = c("#15070c"), bg1 = c("#210a14"), bg2 = c("#30101e"),
                surface = rgba(255, 160, 190, 0.06f),
                surface2 = rgba(255, 160, 190, 0.1f),
                surface3 = rgba(255, 160, 190, 0.16f),
                stroke = rgba(255, 160, 190, 0.14f),
                strokeStrong = rgba(255, 160, 190, 0.26f),
                text = c("#fff0f5"), text2 = c("#d0aab9"), text3 = c("#9b7484"),
                accent = c("#fb7185"), accent2 = c("#e11d48"),
                accentSoft = rgba(251, 113, 133, 0.3f),
                glow1 = rgba(251, 113, 133, 0.17f), glow2 = rgba(225, 29, 72, 0.13f),
            ),
        ),
        SkinDef(
            id = "sand",
            name = "Desert Sand",
            descRu = "Тёплый тёмно-песочный интерфейс с янтарным акцентом.",
            descEn = "Warm dark sand interface with amber accent.",
            radius = "sharp", font = "serif", body = "gradient", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = c("#191208"), bg1 = c("#241a0d"), bg2 = c("#312410"),
                surface = rgba(255, 215, 150, 0.06f),
                surface2 = rgba(255, 215, 150, 0.1f),
                surface3 = rgba(255, 215, 150, 0.16f),
                stroke = rgba(255, 215, 150, 0.15f),
                strokeStrong = rgba(255, 215, 150, 0.27f),
                text = c("#fffaf0"), text2 = c("#d0bda3"), text3 = c("#99866c"),
                accent = c("#fbbf24"), accent2 = c("#f97316"),
                accentSoft = rgba(251, 191, 36, 0.3f),
                glow1 = rgba(251, 191, 36, 0.16f), glow2 = rgba(249, 115, 22, 0.12f),
            ),
        ),
        SkinDef(
            id = "classic",
            name = "ForkPlayer",
            descRu = "Стиль медиаплеера ForkPlayer",
            descEn = "ForkPlayer media player style",
            radius = "sharp", font = "sans", body = "flat", isClassic = true, builtin = true,
            scrim = rgba(0, 10, 30, 0.22f),
            tokens = BASE.copy(
                bg0 = c("#003a66"), bg1 = c("#001d36"), bg2 = c("#0a4a78"),
                surface = rgba(180, 220, 255, 0.08f),
                surface2 = rgba(180, 220, 255, 0.13f),
                surface3 = rgba(180, 220, 255, 0.2f),
                stroke = rgba(180, 220, 255, 0.2f),
                strokeStrong = rgba(180, 220, 255, 0.35f),
                text = c("#f2f7ff"), text2 = c("#cfdfef"), text3 = c("#9db7cd"),
                accent = c("#a9d6f5"), accent2 = c("#c72418"),
                accentSoft = rgba(169, 214, 245, 0.35f),
                danger = c("#c72418"), ok = c("#8fd694"), warn = c("#e5c36b"),
                glow1 = Color.TRANSPARENT, glow2 = Color.TRANSPARENT,
            ),
        ),
        SkinDef(
            id = "neon",
            name = "Neon Night",
            descRu = "Неоновый фиолетовый скин с яркими розовыми и циановыми акцентами.",
            descEn = "Neon violet skin with vivid pink and cyan accents.",
            radius = "round", font = "sans", body = "gradient", isClassic = false, builtin = true,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = c("#090014"), bg1 = c("#120022"), bg2 = c("#1b0030"),
                surface = rgba(255, 90, 240, 0.06f),
                surface2 = rgba(255, 90, 240, 0.1f),
                surface3 = rgba(255, 90, 240, 0.16f),
                stroke = rgba(255, 90, 240, 0.15f),
                strokeStrong = rgba(255, 90, 240, 0.27f),
                text = c("#fdf0ff"), text2 = c("#c8a6d4"), text3 = c("#92749e"),
                accent = c("#ff3df2"), accent2 = c("#22d3ee"),
                accentSoft = rgba(255, 61, 242, 0.3f),
                glow1 = rgba(255, 61, 242, 0.18f), glow2 = rgba(34, 211, 238, 0.14f),
            ),
        ),
    )

    private var customSkins: List<SkinDef> = emptyList()
    var active: SkinDef = builtInSkins[0]
        private set

    private var classicBgBmp: Bitmap? = null

    val tokens: SkinTokens get() = active.tokens

    val isRussian: Boolean
        get() = Locale.getDefault().language != "en"

    fun applyFromSettings(skinId: String, customJson: String) {
        customSkins = parseCustomSkins(customJson)
        val found = allSkins().firstOrNull { it.id == skinId } ?: builtInSkins[0]
        if (!found.isClassic) releaseClassicBackdrop()
        active = found
    }

    fun allSkins(): List<SkinDef> = builtInSkins + customSkins

    fun customSkinsRaw(): List<SkinDef> = customSkins

    fun releaseClassicBackdrop() {
        classicBgBmp?.let {
            if (!it.isRecycled) it.recycle()
        }
        classicBgBmp = null
    }

    fun typeface(bold: Boolean = false): Typeface {
        val base = when (active.font) {
            "serif" -> Typeface.SERIF
            "mono" -> Typeface.MONOSPACE
            else -> Typeface.SANS_SERIF
        }
        return if (bold) Typeface.create(base, Typeface.BOLD) else base
    }

    fun radiusDp(kind: String = "card"): Int = when (active.radius) {
        "sharp" -> if (kind == "pill") 4 else 2
        "round" -> when (kind) {
            "card" -> 16
            "pill" -> 999
            "dialog" -> 22
            else -> 12
        }
        else -> when (kind) {
            "card" -> 10
            "pill" -> 999
            "dialog" -> 16
            else -> 8
        }
    }

    private fun px(ctx: Context, dpVal: Int): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dpVal.toFloat(), ctx.resources.displayMetrics)

    fun dp(ctx: Context, v: Int): Int = px(ctx, v).toInt()

    fun rootBackgroundDrawable(ctx: Context): Drawable {
        if (active.isClassic) {
            val bmp = ensureClassicBackdrop(ctx)
            if (bmp != null) {
                return LayerDrawable(
                    arrayOf(
                        BitmapDrawable(ctx.resources, bmp).apply {
                            setTargetDensity(ctx.resources.displayMetrics)
                        },
                        ColorDrawable(active.scrim),
                    ),
                )
            }
        }
        val t = tokens
        if (active.body == "flat") {
            return ColorDrawable(t.bg0)
        }
        val base = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(t.bg1, t.bg0, t.bg2),
        )
        val glow = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = ctx.resources.displayMetrics.widthPixels * 0.65f
            setGradientCenter(0.18f, 0.12f)
            colors = intArrayOf(t.glow1, Color.TRANSPARENT)
        }
        val glow2 = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = ctx.resources.displayMetrics.widthPixels * 0.55f
            setGradientCenter(0.88f, 0.85f)
            colors = intArrayOf(t.glow2, Color.TRANSPARENT)
        }
        return LayerDrawable(arrayOf(base, glow, glow2))
    }

    private fun ensureClassicBackdrop(ctx: Context): Bitmap? {
        classicBgBmp?.let { if (!it.isRecycled) return it }
        return try {
            val dm = ctx.resources.displayMetrics
            val opts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeResource(ctx.resources, R.drawable.bg_skin_classic, opts)
            var sample = 1
            while (opts.outWidth / sample > dm.widthPixels || opts.outHeight / sample > dm.heightPixels) {
                sample *= 2
            }
            val decode = BitmapFactory.Options().apply {
                inSampleSize = sample.coerceAtLeast(1)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeResource(ctx.resources, R.drawable.bg_skin_classic, decode)
            classicBgBmp = bmp
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    fun panelDrawable(ctx: Context, elevated: Boolean = false, radiusKind: String = "card"): Drawable {
        val t = tokens
        return GradientDrawable().apply {
            setColor(if (elevated) blendAlpha(t.bg2, 0.92f) else blendAlpha(t.bg1, 0.82f))
            setStroke(px(ctx, 1).toInt().coerceAtLeast(1), t.stroke)
            cornerRadius = px(ctx, radiusDp(radiusKind))
        }
    }

    fun topbarDrawable(ctx: Context): Drawable {
        val t = tokens
        val fill = if (active.isClassic) rgba(0, 26, 52, 0.72f) else blendAlpha(t.bg1, 0.92f)
        val border = GradientDrawable().apply { setColor(t.stroke) }
        val bg = GradientDrawable().apply { setColor(fill) }
        return LayerDrawable(arrayOf(bg, border)).apply {
            setLayerInset(1, 0, 0, 0, 0)
            // Bottom hairline via gravity? Simpler: wrap in inset
        }.let {
            val bar = GradientDrawable().apply { setColor(fill) }
            val line = GradientDrawable().apply { setColor(t.stroke) }
            LayerDrawable(arrayOf(line, bar)).apply {
                setLayerInset(1, 0, 0, 0, dp(ctx, 1).coerceAtLeast(1))
            }
        }
    }

    fun railDrawable(ctx: Context): Drawable {
        val t = tokens
        val fill = if (active.isClassic) rgba(0, 28, 56, 0.95f) else blendAlpha(t.bg1, 0.97f)
        val line = GradientDrawable().apply { setColor(t.strokeStrong) }
        val bar = GradientDrawable().apply {
            setColor(fill)
            cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, px(ctx, 16), px(ctx, 16), px(ctx, 16), px(ctx, 16))
        }
        return LayerDrawable(arrayOf(line, bar)).apply {
            setLayerInset(1, 0, 0, 0, dp(ctx, 1).coerceAtLeast(1))
        }
    }

    fun earTabDrawable(ctx: Context): StateListDrawable {
        val t = tokens
        val r = px(ctx, 12)
        val radii = floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r)
        val focused = GradientDrawable().apply {
            setColor(t.accent)
            cornerRadii = radii
        }
        val normal = GradientDrawable().apply {
            setColor(blendAlpha(t.bg2, 0.92f))
            setStroke(dp(ctx, 1).coerceAtLeast(1), t.strokeStrong)
            cornerRadii = radii
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun cardSelector(ctx: Context): StateListDrawable {
        val t = tokens
        val rad = px(ctx, radiusDp("card"))
        val focused = GradientDrawable().apply {
            setColor(t.surface3)
            setStroke(dp(ctx, 2).coerceAtLeast(2), t.accent)
            cornerRadius = rad
        }
        val selected = GradientDrawable().apply {
            setColor(t.surface2)
            setStroke(dp(ctx, 1).coerceAtLeast(1), t.strokeStrong)
            cornerRadius = rad
        }
        val normal = GradientDrawable().apply {
            setColor(t.surface)
            setStroke(dp(ctx, 1).coerceAtLeast(1), t.stroke)
            cornerRadius = rad
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(android.R.attr.state_selected), selected)
            addState(intArrayOf(), normal)
        }
    }

    fun buttonSelector(ctx: Context, primary: Boolean = false): StateListDrawable {
        val t = tokens
        val rad = px(ctx, radiusDp("btn"))
        val focusFill = when {
            active.isClassic && primary -> blendAlpha(t.accent, 0.42f)
            primary -> t.accent
            else -> t.accentSoft
        }
        val focused = GradientDrawable().apply {
            setColor(focusFill)
            setStroke(dp(ctx, 2).coerceAtLeast(2), t.accent)
            cornerRadius = rad
        }
        val selected = GradientDrawable().apply {
            setColor(t.accentSoft)
            setStroke(dp(ctx, 1).coerceAtLeast(1), t.accent)
            cornerRadius = rad
        }
        val normal = GradientDrawable().apply {
            setColor(if (primary) blendAlpha(t.accent, 0.32f) else t.surface2)
            setStroke(dp(ctx, 1).coerceAtLeast(1), if (primary) t.accent else t.stroke)
            cornerRadius = rad
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(android.R.attr.state_selected), selected)
            addState(intArrayOf(), normal)
        }
    }

    /**
     * Top-bar menu button selector:
     *  - Focused by D-pad (`state_focused` / `state_pressed`): solid white fill (`#FFFFFFFF`).
     *  - Current active tab (`state_selected`, unfocused): transparent (white text/icon only, no border/fill).
     *  - Resting (inactive, unfocused): completely transparent (no background, no border).
     */
    fun topNavButtonSelector(ctx: Context): StateListDrawable {
        val rad = px(ctx, radiusDp("btn"))
        val focusedFill = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = rad
        }
        val resting = ColorDrawable(Color.TRANSPARENT)

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedFill)
            addState(intArrayOf(android.R.attr.state_pressed), focusedFill)
            addState(intArrayOf(), resting)
        }
    }

    /** Dark slate color for inactive top-bar menu text/icons embossed into the panel. */
    fun topNavRestingEmbossedColor(): Int {
        val t = tokens
        // Blend 58% of muted text3 with 42% of panel bg2 for a dark stamped-into-panel tone across all skins
        val r = (Color.red(t.text3) * 0.68f + Color.red(t.bg2) * 0.32f).toInt().coerceIn(58, 130)
        val g = (Color.green(t.text3) * 0.68f + Color.green(t.bg2) * 0.32f).toInt().coerceIn(64, 140)
        val b = (Color.blue(t.text3) * 0.68f + Color.blue(t.bg2) * 0.32f).toInt().coerceIn(74, 158)
        return Color.rgb(r, g, b)
    }

    fun topNavActiveDarkColor(): Int = c("#111827")

    fun railItemSelector(ctx: Context): StateListDrawable {
        val t = tokens
        val rad = px(ctx, radiusDp("btn"))
        val focused = GradientDrawable().apply {
            setColor(t.accent)
            setStroke(dp(ctx, 2).coerceAtLeast(2), Color.WHITE)
            cornerRadius = rad
        }
        val selected = GradientDrawable().apply {
            setColor(t.accentSoft)
            setStroke(dp(ctx, 1).coerceAtLeast(1), t.accent)
            cornerRadius = rad
        }
        val normal = GradientDrawable().apply {
            setColor(t.surface)
            setStroke(dp(ctx, 1).coerceAtLeast(1), t.stroke)
            cornerRadius = rad
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(android.R.attr.state_selected), selected)
            addState(intArrayOf(), normal)
        }
    }

    fun chipDrawable(ctx: Context, bgColor: Int = tokens.surface2, strokeColor: Int = tokens.stroke): Drawable =
        GradientDrawable().apply {
            setColor(bgColor)
            setStroke(dp(ctx, 1).coerceAtLeast(1), strokeColor)
            cornerRadius = px(ctx, radiusDp("pill"))
        }

    fun dialogBgDrawable(ctx: Context): Drawable {
        val t = tokens
        return GradientDrawable().apply {
            setColor(blendAlpha(t.bg1, 0.96f))
            setStroke(dp(ctx, 1).coerceAtLeast(1), t.strokeStrong)
            cornerRadius = px(ctx, radiusDp("dialog"))
        }
    }

    /** Returns Pair(trackColor, fillColor). Classic skin uses red `#c72418` progress! */
    fun progressColors(): Pair<Int, Int> {
        val t = tokens
        val fill = if (active.isClassic) c("#c72418") else t.accent
        return rgba(255, 255, 255, 0.18f) to fill
    }

    fun focusedTextColor(focused: Boolean, selected: Boolean = false): Int {
        val t = tokens
        return if (focused || selected) {
            if (!active.isClassic && isLight(t.accent) && focused) c("#0b111c") else Color.WHITE
        } else {
            t.text
        }
    }

    private fun isLight(color: Int): Boolean {
        val lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
        return lum > 185
    }

    fun blendAlpha(color: Int, alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 1f) * 255f).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    private fun rgba(r: Int, g: Int, b: Int, a: Float): Int =
        Color.argb((a.coerceIn(0f, 1f) * 255f).toInt(), r, g, b)

    private fun c(hex: String): Int = try {
        Color.parseColor(hex)
    } catch (_: Throwable) {
        Color.BLACK
    }

    private fun parseCssColor(raw: String?, fallback: Int): Int {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return fallback
        if (s.equals("transparent", ignoreCase = true)) return Color.TRANSPARENT
        if (s.startsWith("#")) {
            return try {
                if (s.length == 4) {
                    val r = s[1].toString().repeat(2)
                    val g = s[2].toString().repeat(2)
                    val b = s[3].toString().repeat(2)
                    Color.parseColor("#$r$g$b")
                } else Color.parseColor(s)
            } catch (_: Throwable) {
                fallback
            }
        }
        val m = Regex("""rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([\d.]+))?\s*\)""", RegexOption.IGNORE_CASE).find(s)
        if (m != null) {
            val r = m.groupValues[1].toIntOrNull()?.coerceIn(0, 255) ?: 0
            val g = m.groupValues[2].toIntOrNull()?.coerceIn(0, 255) ?: 0
            val b = m.groupValues[3].toIntOrNull()?.coerceIn(0, 255) ?: 0
            val a = m.groupValues.getOrNull(4)?.toFloatOrNull() ?: 1f
            return rgba(r, g, b, a)
        }
        return fallback
    }

    fun parseCustomSkins(json: String?): List<SkinDef> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            val out = mutableListOf<SkinDef>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                skinFromJson(o)?.let { out.add(it) }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun skinFromJson(o: JSONObject): SkinDef? {
        val id = o.optString("id", "").trim()
        val name = o.optString("name", "").trim()
        val tok = o.optJSONObject("tokens") ?: return null
        if (id.isEmpty() || name.isEmpty()) return null
        val desc = o.optString("description", "")
        return SkinDef(
            id = id,
            name = name,
            descRu = desc,
            descEn = desc,
            radius = o.optString("radius", "soft"),
            font = o.optString("font", "sans"),
            body = o.optString("body", "gradient"),
            isClassic = false,
            builtin = false,
            scrim = Color.TRANSPARENT,
            tokens = BASE.copy(
                bg0 = parseCssColor(tok.optString("bg0"), BASE.bg0),
                bg1 = parseCssColor(tok.optString("bg1"), BASE.bg1),
                bg2 = parseCssColor(tok.optString("bg2"), BASE.bg2),
                surface = parseCssColor(tok.optString("surface"), BASE.surface),
                surface2 = parseCssColor(tok.optString("surface2"), BASE.surface2),
                surface3 = parseCssColor(tok.optString("surface3"), BASE.surface3),
                stroke = parseCssColor(tok.optString("stroke"), BASE.stroke),
                strokeStrong = parseCssColor(tok.optString("strokeStrong"), BASE.strokeStrong),
                text = parseCssColor(tok.optString("text"), BASE.text),
                text2 = parseCssColor(tok.optString("text2"), BASE.text2),
                text3 = parseCssColor(tok.optString("text3"), BASE.text3),
                accent = parseCssColor(tok.optString("accent"), BASE.accent),
                accent2 = parseCssColor(tok.optString("accent2"), BASE.accent2),
                accentSoft = parseCssColor(tok.optString("accentSoft"), blendAlpha(parseCssColor(tok.optString("accent"), BASE.accent), 0.32f)),
                danger = parseCssColor(tok.optString("danger"), BASE.danger),
                ok = parseCssColor(tok.optString("ok"), BASE.ok),
                warn = parseCssColor(tok.optString("warn"), BASE.warn),
                glow1 = parseCssColor(tok.optString("glow1"), BASE.glow1),
                glow2 = parseCssColor(tok.optString("glow2"), BASE.glow2),
            ),
        )
    }
}
