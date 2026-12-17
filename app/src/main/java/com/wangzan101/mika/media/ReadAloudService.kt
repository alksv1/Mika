package com.wangzan101.mika.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.diag.MikaLog
import com.wangzan101.mika.enterForeground
import com.wangzan101.mika.voice.VoicePlayback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** null 时撤下媒体通知，包括结束、出错和被普通音频替换。 */
internal fun VoicePlayback.readingMediaState(reading: Boolean): Int? = if (!reading) null else when (this) {
    VoicePlayback.Loading -> PlaybackState.STATE_BUFFERING
    VoicePlayback.Playing -> PlaybackState.STATE_PLAYING
    VoicePlayback.Idle, is VoicePlayback.Error -> null
}

/** 通知只带控制，不把回答正文交给锁屏。播放和取消仍归进程里的 VoicePlayer。 */
class ReadAloudService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = current
        if (notification == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!enterForeground(ID, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, Build.VERSION_CODES.Q) { notification }) {
            post(this, notification)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "mika_read_aloud"
        private const val ID = 90_123
        private const val STOP = "stop_reading"

        // 和服务回调一样只在主线程读写。服务启动时重新取当前通知，快速停止或换读时不会复活旧通知。
        private var current: Notification? = null

        internal fun observe(app: MikaApp) {
            app.appScope.launch(Dispatchers.Main) {
                val service = Intent(app, ReadAloudService::class.java)
                val manager = app.getSystemService(NotificationManager::class.java)
                var session: MediaSession? = null
                combine(app.voicePlayer.state, app.voicePlayer.reading) { playback, reading ->
                    playback.readingMediaState(reading)
                }.distinctUntilChanged().collect { state ->
                    try {
                        val active = session
                        if (state == null) {
                            if (active == null) return@collect
                            current = null
                            session = null
                            active.release()
                            app.stopService(service)
                            manager.cancel(ID)
                        } else if (active != null) {
                            active.setPlaybackState(playbackState(app, state))
                        } else {
                            val media = MediaSession(app, CHANNEL)
                            session = media
                            media.setPlaybackState(playbackState(app, state))
                            val notice = notification(app, media)
                            current = notice
                            // 后台完成的回答可能遇到系统限制启动前台服务，仍保留媒体通知的停止入口。
                            runCatching { app.startForegroundService(service) }.onFailure { post(app, notice) }
                        }
                    } catch (e: RuntimeException) {
                        MikaLog.w(CHANNEL, "Could not update read-aloud controls", e)
                    }
                }
            }
        }

        private fun post(context: Context, notice: Notification) {
            try {
                context.getSystemService(NotificationManager::class.java).notify(ID, notice)
            } catch (e: SecurityException) {
                MikaLog.w(CHANNEL, "Could not post read-aloud notification", e)
            }
        }

        // Android 13 起锁屏从 PlaybackState 取按钮，旧系统从 MediaStyle 取。
        private fun playbackState(app: MikaApp, state: Int) = PlaybackState.Builder()
            .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
            .setActions(PlaybackState.ACTION_STOP or PlaybackState.ACTION_PAUSE)
            .addCustomAction(STOP, app.getString(R.string.chat_audio_stop), R.drawable.ic_stop_reading)
            .build()

        private fun notification(app: MikaApp, session: MediaSession): Notification {
            val title = app.getString(R.string.voice_hub_tts)
            val stop = app.getString(R.string.chat_audio_stop)
            app.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
            session.setCallback(object : MediaSession.Callback() {
                override fun onStop() = app.stopReading()
                override fun onPause() = app.stopReading()
                override fun onCustomAction(action: String, extras: Bundle?) {
                    if (action == STOP) app.stopReading()
                }
            })
            session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title).build())
            session.isActive = true
            val action = PendingIntent.getBroadcast(
                app, ID, Intent(app, StopReadingReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(Notification.Action.Builder(Icon.createWithResource(app, R.drawable.ic_stop_reading), stop, action).build())
                .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0))
                .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
                .build()
        }
    }
}

private fun MikaApp.stopReading() {
    if (voicePlayer.reading.value) voicePlayer.stop()
}

class StopReadingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        (context.applicationContext as MikaApp).stopReading()
    }
}
