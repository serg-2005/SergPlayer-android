package com.sergplayer.lite.tv

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.ChannelLogoUtils
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.R
import com.sergplayer.lite.ui.UiHomeRow
import com.sergplayer.lite.ui.UiMediaItem
import com.sergplayer.lite.ui.isLowQualityRelease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Publishes sergPlayer Lite vitrine rows as native Android TV Home Screen Channels
 * (`TvContractCompat` Preview Channels & Preview Programs, API 26+ Leanback).
 *
 * Card description format (respecting Android TV's 256-char `COLUMN_SHORT_DESCRIPTION` limit):
 *   `<Дата публикации> · <Страна> · <Тип медиа> · <Качество>\n<Первая строка описания…>`
 * Clicking any card launches `MainActivity` via `sergplayer://card?...` directly into the
 * item's description & releases screen.
 */
object TvChannelManager {
    private const val TAG = "TvChannelManager"
    private const val PREFS = "serg_tv_channels"
    private const val KEY_ENABLED_ROWS = "enabled_row_ids"
    private const val KEY_INITIALIZED = "channels_prefs_init"
    private const val PROVIDER_PREFIX = "serg_row_"
    private const val MAX_SHORT_DESC_CHARS = 256
    private const val MAX_LONG_DESC_CHARS = 1000
    private const val MAX_PROGRAMS_PER_CHANNEL = 20

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncLock = Any()
    @Volatile
    private var lastLoadedRows: List<UiHomeRow> = emptyList()

    data class ChannelOption(val id: String, val title: String)

    fun isSupported(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    fun defaultChannelOptions(ctx: Context): List<ChannelOption> {
        val dynamic = lastLoadedRows.map { ChannelOption(it.id, it.title) }
        if (dynamic.isNotEmpty()) return dynamic
        return listOf(
            ChannelOption("movies", ctx.getString(R.string.home_row_movies)),
            ChannelOption("series", ctx.getString(R.string.home_row_series)),
            ChannelOption("series_ru", ctx.getString(R.string.home_row_series_ru)),
            ChannelOption("cartoons", ctx.getString(R.string.home_row_cartoons)),
            ChannelOption("tvshows", ctx.getString(R.string.home_row_tvshows)),
            ChannelOption("humor", ctx.getString(R.string.home_row_humor)),
            ChannelOption("top_rated", ctx.getString(R.string.home_row_top_rated)),
            ChannelOption("watching", ctx.getString(R.string.home_row_watching)),
            ChannelOption("uhd", ctx.getString(R.string.home_row_uhd)),
        )
    }

    fun getEnabledRowIds(ctx: Context): Set<String> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.getBoolean(KEY_INITIALIZED, false)) {
            val defaults = setOf("movies", "series")
            p.edit()
                .putBoolean(KEY_INITIALIZED, true)
                .putStringSet(KEY_ENABLED_ROWS, defaults)
                .apply()
            return defaults
        }
        return p.getStringSet(KEY_ENABLED_ROWS, emptySet())?.toSet() ?: emptySet()
    }

    fun setEnabledRowIds(ctx: Context, ids: Set<String>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_INITIALIZED, true)
            .putStringSet(KEY_ENABLED_ROWS, ids.toSet())
            .apply()
    }

    fun syncFromHomeRowsAsync(ctx: Context, rows: List<UiHomeRow>) {
        if (rows.isNotEmpty()) {
            lastLoadedRows = rows
        }
        if (!isSupported(ctx) || rows.isEmpty()) return
        val appCtx = ctx.applicationContext
        bgScope.launch {
            runCatching { syncRowsBlocking(appCtx, rows) }
                .onFailure { Log.w(TAG, "syncFromHomeRowsAsync failed: ${it.message}") }
        }
    }

    fun syncNowBlocking(ctx: Context): Int {
        if (!isSupported(ctx)) return 0
        val rows = lastLoadedRows.ifEmpty { loadVitrineRowsBlocking(ctx) }
        if (rows.isEmpty()) return 0
        lastLoadedRows = rows
        return syncRowsBlocking(ctx.applicationContext, rows)
    }

    fun syncInBackground(ctx: Context) {
        if (!isSupported(ctx)) return
        val appCtx = ctx.applicationContext
        bgScope.launch {
            runCatching { syncNowBlocking(appCtx) }
                .onFailure { Log.w(TAG, "syncInBackground failed: ${it.message}") }
        }
    }

    private fun loadVitrineRowsBlocking(ctx: Context): List<UiHomeRow> {
        val resp = CoreBridge.callSync("home.load", JSONObject().put("refresh", false))
        if (!resp.optBoolean("ok")) return emptyList()
        val kpPrefix = ctx.getString(R.string.home_kp)
        val data = CoreBridge.optDataObject(resp)
        val rowsArr = data.optJSONArray("rows") ?: JSONArray()
        val parsed = mutableListOf<UiHomeRow>()
        for (i in 0 until rowsArr.length()) {
            val r = rowsArr.optJSONObject(i) ?: continue
            val rid = r.optString("id", "row_$i")
            val rtitle = rowDisplayTitle(ctx, rid, r.optString("title", rid))
            val itemsArr = r.optJSONArray("items") ?: JSONArray()
            val items = mutableListOf<UiMediaItem>()
            for (j in 0 until itemsArr.length()) {
                val obj = itemsArr.optJSONObject(j) ?: continue
                val ui = UiMediaItem.fromVitrineItem(rid, obj, kpPrefix)
                if ((rid == "top_rated" || rid == "watching") && isLowQualityRelease(ui)) continue
                items.add(ui)
            }
            if (items.isNotEmpty()) {
                parsed.add(UiHomeRow(rid, rtitle, items, total = r.optInt("total", items.size)))
            }
        }
        return parsed
    }

    @SuppressLint("RestrictedApi")
    private fun syncRowsBlocking(ctx: Context, rows: List<UiHomeRow>): Int = synchronized(syncLock) {
        val enabledIds = getEnabledRowIds(ctx)
        val existingByProvider = queryExistingChannels(ctx)

        // Remove any previously published channel that the user unchecked
        for ((provId, chId) in existingByProvider) {
            if (!provId.startsWith(PROVIDER_PREFIX)) continue
            val rowId = provId.removePrefix(PROVIDER_PREFIX)
            if (rowId !in enabledIds) {
                try {
                    ctx.contentResolver.delete(TvContractCompat.buildChannelUri(chId), null, null)
                } catch (e: Throwable) {
                    Log.w(TAG, "Failed to delete channel $chId: ${e.message}")
                }
            }
        }

        val rowsToPublish = rows.filter { it.id in enabledIds && it.items.isNotEmpty() }
        if (rowsToPublish.isEmpty()) return 0

        val logoBmp = runCatching {
            BitmapFactory.decodeResource(ctx.resources, R.mipmap.ic_launcher)
        }.getOrNull()

        var publishedCount = 0
        rowsToPublish.forEachIndexed { rowIdx, row ->
            val providerId = "$PROVIDER_PREFIX${row.id}"
            val channelTitle = "sergPlayer • ${row.title}"
            val appLinkUri = Uri.Builder()
                .scheme("sergplayer")
                .authority("home")
                .appendQueryParameter("row", row.id)
                .build()

            val existingId = existingByProvider[providerId]
            val channelId = if (existingId != null) {
                val updated = Channel.Builder()
                    .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                    .setDisplayName(channelTitle)
                    .setAppLinkIntentUri(appLinkUri)
                    .setInternalProviderId(providerId)
                    .build()
                try {
                    ctx.contentResolver.update(
                        TvContractCompat.buildChannelUri(existingId),
                        updated.toContentValues(),
                        null,
                        null,
                    )
                } catch (_: Throwable) {
                }
                existingId
            } else {
                val created = Channel.Builder()
                    .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                    .setDisplayName(channelTitle)
                    .setAppLinkIntentUri(appLinkUri)
                    .setInternalProviderId(providerId)
                    .build()
                val uri = try {
                    ctx.contentResolver.insert(TvContractCompat.Channels.CONTENT_URI, created.toContentValues())
                } catch (e: Throwable) {
                    Log.w(TAG, "Failed to insert channel $providerId: ${e.message}")
                    null
                } ?: return@forEachIndexed
                val newId = ContentUris.parseId(uri)
                if (logoBmp != null) {
                    runCatching { ChannelLogoUtils.storeChannelLogo(ctx, newId, logoBmp) }
                }
                if (rowIdx == 0) {
                    runCatching { TvContractCompat.requestChannelBrowsable(ctx, newId) }
                }
                newId
            }

            // Clear all existing preview programs in this channel.
            // Note: Android TV's TvProvider forbids WHERE selection on PreviewPrograms.CONTENT_URI
            // for third-party apps (throws SecurityException), so we MUST use the channel-scoped URI
            // and fall back to per-program URI deletion.
            clearChannelPrograms(ctx, channelId)

            val seenKeys = HashSet<String>()
            val items = row.items.filter { item ->
                val key = item.id.ifBlank { item.cardUrl.ifBlank { item.url } }.ifBlank { item.cleanTitle }
                seenKeys.add(key)
            }.take(MAX_PROGRAMS_PER_CHANNEL)
            items.forEachIndexed { idx, item ->
                try {
                    val prog = buildPreviewProgram(ctx, channelId, row, item, weight = items.size - idx)
                    ctx.contentResolver.insert(
                        TvContractCompat.PreviewPrograms.CONTENT_URI,
                        prog.toContentValues(),
                    )
                } catch (e: Throwable) {
                    Log.w(TAG, "Insert program failed (${item.cleanTitle}): ${e.message}")
                }
            }
            publishedCount++
        }
        publishedCount
    }

    @SuppressLint("RestrictedApi")
    private fun clearChannelPrograms(ctx: Context, channelId: Long) {
        val channelProgsUri = TvContractCompat.buildPreviewProgramsUriForChannel(channelId)
        try {
            ctx.contentResolver.delete(channelProgsUri, null, null)
        } catch (e: Throwable) {
            Log.w(TAG, "Bulk delete channel $channelId programs failed: ${e.message}")
        }
        // Fallback/verification: delete any remaining program rows individually by _ID
        val remainingIds = mutableListOf<Long>()
        try {
            ctx.contentResolver.query(
                channelProgsUri,
                arrayOf(TvContractCompat.PreviewPrograms._ID),
                null,
                null,
                null,
            )?.use { c ->
                val idIdx = c.getColumnIndex(TvContractCompat.PreviewPrograms._ID)
                while (c.moveToNext()) {
                    val pid = if (idIdx >= 0) c.getLong(idIdx) else -1L
                    if (pid > 0L) remainingIds.add(pid)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Query remaining programs for channel $channelId failed: ${e.message}")
        }
        for (pid in remainingIds) {
            try {
                ctx.contentResolver.delete(TvContractCompat.buildPreviewProgramUri(pid), null, null)
            } catch (e: Throwable) {
                Log.w(TAG, "Delete program $pid failed: ${e.message}")
            }
        }
    }

    @SuppressLint("RestrictedApi")
    private fun queryExistingChannels(ctx: Context): Map<String, Long> {
        val map = LinkedHashMap<String, Long>()
        val projection = arrayOf(
            TvContractCompat.Channels._ID,
            TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID,
        )
        try {
            ctx.contentResolver.query(
                TvContractCompat.Channels.CONTENT_URI,
                projection,
                null,
                null,
                null,
            )?.use { c ->
                val idIdx = c.getColumnIndex(TvContractCompat.Channels._ID)
                val provIdx = c.getColumnIndex(TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID)
                while (c.moveToNext()) {
                    val id = if (idIdx >= 0) c.getLong(idIdx) else -1L
                    val prov = if (provIdx >= 0) c.getString(provIdx).orEmpty() else ""
                    if (id > 0L && prov.isNotEmpty()) {
                        map[prov] = id
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "queryExistingChannels failed: ${e.message}")
        }
        return map
    }

    @SuppressLint("RestrictedApi")
    private fun buildPreviewProgram(
        ctx: Context,
        channelId: Long,
        row: UiHomeRow,
        item: UiMediaItem,
        weight: Int,
    ): PreviewProgram {
        val pubDate = resolvePublishDate(item)
        val mediaTypeLabel = resolveMediaTypeLabel(ctx, row.id, item)
        val metaLine = listOf(
            pubDate,
            item.country.trim(),
            mediaTypeLabel,
            item.quality.trim(),
        ).filter { it.isNotEmpty() }.joinToString(" · ")

        val rawDesc = cleanDescriptionText(item.description)
        val firstLine = extractFirstLine(rawDesc)

        val shortDesc = buildBoundedShortDescription(metaLine, firstLine, MAX_SHORT_DESC_CHARS)
        val longDesc = buildBoundedShortDescription(metaLine, rawDesc, MAX_LONG_DESC_CHARS)

        val programType = resolveTvProgramType(row.id, item)
        val intentUri = buildCardDeepLink(item, row.title)

        val builder = PreviewProgram.Builder()
            .setChannelId(channelId)
            .setType(programType)
            .setTitle(item.cleanTitle)
            .setDescription(shortDesc)
            .setLongDescription(longDesc)
            .setIntentUri(intentUri)
            .setInternalProviderId(item.id.ifBlank { item.url })
            .setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_2_3)
            .setWeight(weight)

        if (pubDate.isNotEmpty()) {
            builder.setReleaseDate(pubDate)
        }
        if (item.logo.startsWith("http://", ignoreCase = true) || item.logo.startsWith("https://", ignoreCase = true)) {
            builder.setPosterArtUri(Uri.parse(item.logo))
        }
        if (item.genres.isNotEmpty()) {
            builder.setGenre(item.genres)
        }
        return builder.build()
    }

    private fun buildCardDeepLink(item: UiMediaItem, categoryTitle: String): Uri {
        val cardUrl = item.cardUrl.ifBlank { item.url }
        return Uri.Builder()
            .scheme("sergplayer")
            .authority("card")
            .appendQueryParameter("url", cardUrl)
            .appendQueryParameter("title", item.cleanTitle)
            .appendQueryParameter("poster", item.logo)
            .appendQueryParameter("desc", item.description.take(600))
            .appendQueryParameter("cat", categoryTitle)
            .build()
    }

    private fun resolvePublishDate(item: UiMediaItem): String {
        val raw = item.raw
        val dateStr = raw.optString("pubDate", "")
            .ifBlank { raw.optString("publishedAt", "") }
            .ifBlank { raw.optString("releaseDate", "") }
            .ifBlank { raw.optString("date", "") }
            .trim()
        if (dateStr.isNotEmpty()) {
            val iso = Regex("""^(\d{4})-(\d{2})-(\d{2})""").find(dateStr)
            if (iso != null) {
                return "${iso.groupValues[3]}.${iso.groupValues[2]}.${iso.groupValues[1]}"
            }
            return dateStr.take(16)
        }
        val ts = raw.optLong("addedAt", 0L).takeIf { it > 0L } ?: raw.optLong("updatedAt", 0L)
        if (ts > 1_000_000_000L) {
            val ms = if (ts > 10_000_000_000L) ts else ts * 1000L
            return SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(ms))
        }
        return item.year.trim()
    }

    private fun resolveMediaTypeLabel(ctx: Context, rowId: String, item: UiMediaItem): String {
        val ck = item.raw.optString("catalogKind", "").lowercase(Locale.US)
        val g = item.genres.lowercase(Locale.getDefault())
        return when {
            ck == "cartoon" || rowId == "cartoons" || g.contains("мультфильм") -> ctx.getString(R.string.tv_type_cartoon)
            ck == "anime" || g.contains("аниме") -> ctx.getString(R.string.tv_type_anime)
            ck == "tvshow" || rowId == "tvshows" -> ctx.getString(R.string.tv_type_tvshow)
            ck == "humor" || rowId == "humor" -> ctx.getString(R.string.tv_type_humor)
            ck == "doc" || g.contains("документал") -> ctx.getString(R.string.tv_type_doc)
            ck == "series" || rowId == "series" || rowId == "ru_series" -> ctx.getString(R.string.tv_type_series)
            else -> ctx.getString(R.string.tv_type_movie)
        }
    }

    private fun resolveTvProgramType(rowId: String, item: UiMediaItem): Int {
        val ck = item.raw.optString("catalogKind", "").lowercase(Locale.US)
        return when {
            ck == "series" || ck == "tvshow" || ck == "humor" || ck == "anime" ||
                rowId == "series" || rowId == "ru_series" || rowId == "tvshows" || rowId == "humor" ->
                TvContractCompat.PreviewProgramColumns.TYPE_TV_SERIES
            else -> TvContractCompat.PreviewProgramColumns.TYPE_MOVIE
        }
    }

    private fun cleanDescriptionText(raw: String): String = raw
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&quot;", "\"")
        .replace("&amp;", "&")
        .replace(Regex("""[ \t]+"""), " ")
        .trim()

    private fun extractFirstLine(clean: String): String {
        if (clean.isEmpty()) return ""
        val firstLine = clean.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        return firstLine
    }

    private fun buildBoundedShortDescription(metaLine: String, body: String, maxChars: Int): String {
        if (metaLine.isEmpty()) return ellipsize(body, maxChars)
        if (body.isEmpty()) return ellipsize(metaLine, maxChars)
        val sep = "\n"
        val budget = maxChars - metaLine.length - sep.length
        if (budget < 12) return ellipsize(metaLine, maxChars)
        return metaLine + sep + ellipsize(body, budget)
    }

    private fun ellipsize(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 1) return text.take(maxChars)
        val cut = text.take(maxChars - 1)
        val lastSpace = cut.lastIndexOf(' ')
        val trimmed = if (lastSpace > (maxChars * 2) / 3) cut.substring(0, lastSpace) else cut
        return "${trimmed.trimEnd('.', ',', ';', ':', ' ')}…"
    }

    private fun rowDisplayTitle(ctx: Context, id: String, fallback: String): String = when (id) {
        "movies" -> ctx.getString(R.string.home_row_movies)
        "series" -> ctx.getString(R.string.home_row_series)
        "series_ru", "ru_series" -> ctx.getString(R.string.home_row_series_ru)
        "cartoons" -> ctx.getString(R.string.home_row_cartoons)
        "tvshows" -> ctx.getString(R.string.home_row_tvshows)
        "humor" -> ctx.getString(R.string.home_row_humor)
        "top_rated" -> ctx.getString(R.string.home_row_top_rated)
        "watching" -> ctx.getString(R.string.home_row_watching)
        "uhd", "4k" -> ctx.getString(R.string.home_row_uhd)
        else -> fallback.ifBlank { id }
    }
}
