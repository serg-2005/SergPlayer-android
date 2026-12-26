package com.sergplayer.lite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object CoreBridge {
    private var loaded = false
    private var initialized = false

    @JvmStatic
    private external fun nativeInit(
        dataDir: String,
        cacheDir: String,
        totalRamMb: Long,
        isLowRam: Boolean,
    ): Boolean

    @JvmStatic
    private external fun nativeCall(method: String, payloadJson: String): String

    @JvmStatic
    private external fun nativeFetchImageBytes(url: String): ByteArray?

    @JvmStatic
    private external fun nativeTrimMemory(level: Int)

    @JvmStatic
    private external fun nativeShutdown()

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("sergcore")
            loaded = true
            true
        } catch (t: Throwable) {
            android.util.Log.e("CoreBridge", "Failed to load libsergcore.so", t)
            false
        }
    }

    @Synchronized
    fun init(dataDir: String, cacheDir: String, totalRamMb: Long, isLowRam: Boolean): Boolean {
        if (initialized) return true
        if (!ensureLoaded()) return false
        initialized = nativeInit(dataDir, cacheDir, totalRamMb, isLowRam)
        return initialized
    }

    fun callSync(method: String, payload: JSONObject = JSONObject()): JSONObject {
        if (!initialized) {
            return JSONObject().put("ok", false).put("error", "Core not initialized")
        }
        return try {
            val raw = nativeCall(method, payload.toString())
            JSONObject(raw)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "JNI call error")
        }
    }

    suspend fun call(method: String, payload: JSONObject = JSONObject()): JSONObject =
        withContext(Dispatchers.IO) { callSync(method, payload) }

    suspend fun fetchImageBytes(url: String): ByteArray? = withContext(Dispatchers.IO) {
        if (!initialized || url.isBlank()) return@withContext null
        try {
            nativeFetchImageBytes(url)
        } catch (_: Throwable) {
            null
        }
    }

    fun trimMemory(level: Int) {
        if (initialized) {
            try {
                nativeTrimMemory(level)
            } catch (_: Throwable) {
            }
        }
    }

    fun shutdown() {
        if (initialized) {
            try {
                nativeShutdown()
            } catch (_: Throwable) {
            }
        }
    }

    fun optDataObject(resp: JSONObject): JSONObject = resp.optJSONObject("data") ?: JSONObject()
    fun optDataArray(resp: JSONObject): JSONArray = resp.optJSONArray("data") ?: JSONArray()
}
