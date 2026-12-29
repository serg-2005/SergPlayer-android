package com.sergplayer.lite.player

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.sergplayer.lite.PosterLoader
import com.sergplayer.lite.R
import com.sergplayer.lite.SeedpipeService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Launches external players (Vimu, JustPlayer, or Android system chooser)
 * passing Seedpipe localhost HTTP stream URL, title, headers, subtitles and
 * start position, and extracts returned position/duration for Continue Watching.
 */
object ExternalPlayerLauncher {
    const val REQ_EXTERNAL_PLAYER = 9044
    const val PKG_VIMU = "net.gtvbox.videoplayer"
    const val PKG_JUST = "com.brouken.player"

    fun launch(
        activity: Activity,
        playerMode: String,
        streamUrl: String,
        title: String,
        startPosMs: Long,
        headersJson: String,
        subtitlesJson: String,
    ): Boolean {
        // Evict poster cache immediately so 1 GB TV boxes give max RAM to Seedpipe + external player.
        PosterLoader.evictAll()
        val needsSeedpipe = streamUrl.contains("127.0.0.1") &&
            (streamUrl.contains("/stream/") || streamUrl.contains("/relay"))
        if (needsSeedpipe) {
            SeedpipeService.start(activity)
        }

        val uri = Uri.parse(streamUrl)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            putExtra("title", title)
            putExtra("name", title)
            putExtra("forcename", title)
            putExtra("return_result", true)
            if (startPosMs > 0L) {
                putExtra("position", startPosMs.toInt())
                putExtra("startfrom", startPosMs)
            }
            putExtra("secure_uri", true)
            applyHeaders(this, headersJson)
            applySubtitles(this, subtitlesJson)
        }

        val targetPkg = when (playerMode) {
            "vimu" -> PKG_VIMU
            "justplayer" -> PKG_JUST
            else -> null
        }

        return try {
            if (targetPkg != null) {
                val pm = activity.packageManager
                if (pm.getLaunchIntentForPackage(targetPkg) == null) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.player_not_installed, targetPkg),
                        Toast.LENGTH_LONG,
                    ).show()
                    activity.startActivityForResult(
                        Intent.createChooser(intent, title),
                        REQ_EXTERNAL_PLAYER,
                    )
                    true
                } else {
                    intent.setPackage(targetPkg)
                    activity.startActivityForResult(intent, REQ_EXTERNAL_PLAYER)
                    true
                }
            } else {
                activity.startActivityForResult(
                    Intent.createChooser(intent, title),
                    REQ_EXTERNAL_PLAYER,
                )
                true
            }
        } catch (t: Throwable) {
            Toast.makeText(activity, t.message ?: "External player error", Toast.LENGTH_LONG).show()
            false
        }
    }

    /** Returns Pair(positionMs, durationMs) parsed from Vimu / JustPlayer / MX result intents. */
    fun extractResult(data: Intent?): Pair<Long, Long> {
        if (data == null) return 0L to 0L
        val posInt = data.getIntExtra("position", -1)
        val posLong = if (posInt >= 0) posInt.toLong() else data.getLongExtra("position", 0L)
        val durInt = data.getIntExtra("duration", -1)
        val durLong = if (durInt >= 0) durInt.toLong() else data.getLongExtra("duration", 0L)
        return posLong.coerceAtLeast(0L) to durLong.coerceAtLeast(0L)
    }

    private fun applyHeaders(intent: Intent, headersJson: String) {
        try {
            val obj = JSONObject(headersJson.ifBlank { "{}" })
            if (obj.length() == 0) return
            val arr = ArrayList<String>()
            val bundle = Bundle()
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = obj.optString(k, "")
                if (v.isNotEmpty()) {
                    arr.add(k)
                    arr.add(v)
                    bundle.putString(k, v)
                }
            }
            // MX/JustPlayer expects alternating key/value array; Vimu reads headers & Bundle.
            intent.putExtra("headers", arr.toTypedArray())
            intent.putExtra("android.media.intent.extra.HTTP_HEADERS", bundle)
        } catch (_: Throwable) {
        }
    }

    private fun applySubtitles(intent: Intent, subtitlesJson: String) {
        try {
            val arr = JSONArray(subtitlesJson.ifBlank { "[]" })
            if (arr.length() == 0) return
            val uris = ArrayList<Uri>()
            val names = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val sub = arr.optJSONObject(i) ?: continue
                val u = sub.optString("url", "")
                if (u.startsWith("http")) {
                    uris.add(Uri.parse(u))
                    names.add(sub.optString("label", sub.optString("lang", "Sub ${i + 1}")))
                }
            }
            if (uris.isNotEmpty()) {
                intent.putExtra("subs", uris.toTypedArray())
                intent.putExtra("subs.name", names.toTypedArray())
            }
        } catch (_: Throwable) {
        }
    }
}
