package com.sergplayer.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ultra-lean RGB_565 poster loader with strict bounded LRU cache (12 MB on 1 GB RAM)
 * fetching through Rust TLS 1.3 + disk cache + catalog-mirror + Edge /img failover.
 */
object PosterLoader {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var cache: LruCache<String, Bitmap>
    private var placeholder: ColorDrawable = ColorDrawable(Color.parseColor("#FF192438"))
    private var placeholderResId: Int = R.drawable.poster_placeholder

    fun init(@Suppress("UNUSED_PARAMETER") context: Context, totalRamMb: Long, isLowRam: Boolean) {
        val maxKb = if (isLowRam || totalRamMb <= 1280L) 12 * 1024 else 24 * 1024
        cache = object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    fun evictAll() {
        if (::cache.isInitialized) {
            cache.evictAll()
        }
    }

    fun load(
        target: ImageView,
        url: String?,
        reqW: Int = 220,
        reqH: Int = 320,
        showPlaceholder: Boolean = true,
        preserveAlpha: Boolean = false,
        onFail: (() -> Unit)? = null,
    ) {
        val clean = url?.trim().orEmpty()
        target.tag = clean
        if (clean.isEmpty()) {
            if (showPlaceholder) target.setImageResource(placeholderResId)
            onFail?.invoke()
            return
        }
        val key = "$clean#${reqW}x$reqH${if (preserveAlpha) "#a" else ""}"
        if (::cache.isInitialized) {
            cache.get(key)?.let { bmp ->
                target.setImageBitmap(bmp)
                return
            }
        }
        if (showPlaceholder) target.setImageResource(placeholderResId)
        scope.launch {
            val bytes = CoreBridge.fetchImageBytes(clean)
            val bmp = if (bytes != null) decodeSampled(bytes, reqW, reqH, preserveAlpha) else null
            if (bmp == null) {
                if (onFail != null) {
                    withContext(Dispatchers.Main) {
                        if (target.tag == clean) onFail()
                    }
                }
                return@launch
            }
            if (::cache.isInitialized) {
                cache.put(key, bmp)
            }
            withContext(Dispatchers.Main) {
                if (target.tag == clean) {
                    target.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun decodeSampled(bytes: ByteArray, reqW: Int, reqH: Int, preserveAlpha: Boolean): Bitmap? {
        return try {
            val isLowRam = try { SergApp.instance.isLowRam } catch (_: Throwable) { false }
            val isSmallIcon = reqW <= 120 && reqH <= 120
            val targetW = if (isSmallIcon) reqW.coerceAtLeast(120) else reqW.coerceAtLeast(if (isLowRam) 240 else 360)
            val targetH = if (isSmallIcon) reqH.coerceAtLeast(120) else reqH.coerceAtLeast(if (isLowRam) 360 else 520)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var inSample = 1
            val h = bounds.outHeight
            val w = bounds.outWidth
            if (h > targetH || w > targetW) {
                val halfH = h / 2
                val halfW = w / 2
                while ((halfH / inSample) >= targetH && (halfW / inSample) >= targetW) {
                    inSample *= 2
                }
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = inSample.coerceAtLeast(1)
                inPreferredConfig = if (preserveAlpha || !isLowRam) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: OutOfMemoryError) {
            evictAll()
            null
        } catch (_: Throwable) {
            null
        }
    }
}
