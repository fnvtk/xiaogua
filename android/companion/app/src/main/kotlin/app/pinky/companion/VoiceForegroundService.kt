package app.pinky.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps 小乖's realtime voice session alive while the app UI is in the
 * background or swiped away. The actual WebSocket, microphone, audio
 * playback and phone-control dispatch live in [VoiceSessionManager]; this
 * service only owns the foreground notification and process lifetime.
 */
class VoiceForegroundService : Service(), VoiceSessionManager.Listener {
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat(notification("语音会话进行中"))
        VoiceSessionManager.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                VoiceSessionManager.stop()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MUTE -> {
                VoiceSessionManager.toggleMute()
                updateNotification()
            }
            ACTION_RETRY -> {
                VoiceSessionManager.retry()
                updateNotification()
            }
            else -> {
                val autotest = intent?.getBooleanExtra(EXTRA_AUTOTEST, false) ?: false
                if (!VoiceSessionManager.running) VoiceSessionManager.start(this, autotest)
                updateNotification()
            }
        }
        return START_STICKY
    }

    override fun onVoiceState(state: VoiceSessionManager.State, muted: Boolean) {
        updateNotification()
    }

    override fun onControlStatus(text: String, ok: Boolean) {}

    override fun onDestroy() {
        VoiceSessionManager.removeListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(n: Notification) {
        if (foregroundStarted) return
        foregroundStarted = true
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun stopForegroundCompat() {
        if (!foregroundStarted) return
        foregroundStarted = false
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
    }

    private fun updateNotification() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification(notificationText()))
    }

    private fun notificationText(): String {
        if (VoiceSessionManager.muted) return "麦克风已静音"
        return when (VoiceSessionManager.state) {
            VoiceSessionManager.State.CONNECTING -> "正在连接语音服务…"
            VoiceSessionManager.State.LISTENING -> "正在聆听，可直接说话"
            VoiceSessionManager.State.THINKING -> "小乖正在处理…"
            VoiceSessionManager.State.SPEAKING -> "小乖正在回答…"
            VoiceSessionManager.State.ERROR -> "连接异常，点按重试"
            VoiceSessionManager.State.IDLE -> "语音会话已结束"
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val mute = PendingIntent.getService(
            this,
            2,
            Intent(this, VoiceForegroundService::class.java).setAction(ACTION_MUTE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            3,
            Intent(this, VoiceForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pinky)
            .setContentTitle("小乖语音")
            .setContentText(text)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, if (VoiceSessionManager.muted) "取消静音" else "静音", mute).build())
            .addAction(Notification.Action.Builder(null, "结束", stop).build())
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "语音会话", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    companion object {
        const val ACTION_STOP = "app.pinky.companion.voice.STOP"
        const val ACTION_MUTE = "app.pinky.companion.voice.MUTE"
        const val ACTION_RETRY = "app.pinky.companion.voice.RETRY"
        const val EXTRA_AUTOTEST = "app.pinky.companion.voice.AUTOTEST"
        private const val CHANNEL_ID = "voice_session"
        private const val NOTIFICATION_ID = 4201

        fun start(context: Context, autotest: Boolean = false) {
            val i = Intent(context.applicationContext, VoiceForegroundService::class.java)
                .putExtra(EXTRA_AUTOTEST, autotest)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(i) else context.startService(i)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context.applicationContext, VoiceForegroundService::class.java))
        }
    }
}
