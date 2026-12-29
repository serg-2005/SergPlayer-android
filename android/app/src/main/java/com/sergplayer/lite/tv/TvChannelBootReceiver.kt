package com.sergplayer.lite.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Receives `android.media.tv.action.INITIALIZE_PROGRAMS` from Android TV Launcher
 * to publish enabled sergPlayer vitrine channels on boot / install.
 */
class TvChannelBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != "android.media.tv.action.INITIALIZE_PROGRAMS") return
        if (TvChannelManager.isSupported(context)) {
            TvChannelManager.syncInBackground(context)
        }
    }
}
