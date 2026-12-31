package com.hatvpip.receiver

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import org.json.JSONObject

/**
 * Exists only so Android will let the app see media sessions once the owner grants
 * notification access. It handles no notifications.
 */
class TvMediaAccessService : NotificationListenerService()

/** Whether the TV is awake and whether something other than this app is playing. */
object TvState {
    fun toJson(context: Context): JSONObject {
        val screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive
        val fromSessions = playingFromSessions(context)
        val playing = fromSessions
            // Without access, fall back to "is audio playing", which can't tell
            // whose audio it is, so it is unknown while our own popup plays.
            ?: context.getSystemService(AudioManager::class.java)
                ?.isMusicActive
                ?.takeUnless { ReceiverRuntimeState.snapshot().isPlaying }
        return JSONObject()
            .put("screenOn", screenOn)
            .put("mediaPlaying", playing)
            .put("mediaSource", if (fromSessions != null) "session" else "audio")
    }

    /** Null when notification access has not been granted. */
    private fun playingFromSessions(context: Context): Boolean? {
        val manager = context.getSystemService(MediaSessionManager::class.java) ?: return null
        return try {
            manager
                .getActiveSessions(ComponentName(context, TvMediaAccessService::class.java))
                .any {
                    it.packageName != context.packageName &&
                        it.playbackState?.state == PlaybackState.STATE_PLAYING
                }
        } catch (_: SecurityException) {
            null
        }
    }
}
