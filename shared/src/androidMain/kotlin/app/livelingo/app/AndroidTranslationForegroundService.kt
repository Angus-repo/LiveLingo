package app.livelingo.app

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.livelingo.core.AudioSource
import java.lang.ref.WeakReference
import kotlinx.coroutines.CompletableDeferred

/**
 * User-started foreground service for the currently selected audio and optional video inputs.
 *
 * The AppController, websocket, and AudioRecord are process-owned by AndroidSessionRegistry.
 * This service provides Android's required foreground execution contract and a Stop action.
 * Never silently restart recording after a process kill, reboot, or package upgrade.
 */
class AndroidTranslationForegroundService : Service() {
    private var runningRequest = -1L
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val request = intent.getLongExtra(EXTRA_REQUEST, -1L)
                if (request != latestRequest || requestedStop) {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
                runningRequest = request
                try {
                    val source = AudioSource.entries.find { it.name == intent.getStringExtra(EXTRA_SOURCE) }
                        ?: throw IllegalArgumentException("Missing audio source")
                    val camera = intent.getBooleanExtra(EXTRA_CAMERA, false)
                    promote(source, if (camera) LiveVideoSource.CAMERA else null)
                    activeService = WeakReference(this)
                    isActive = true
                    pendingStart?.complete(Unit)
                } catch (failure: Exception) {
                    pendingStart?.completeExceptionally(failure)
                    stopSelf()
                }
            }
            ACTION_STOP -> {
                AndroidSessionRegistry.stopFromNotification()
                // The controller drains and saves the final transcript, then stops this service.
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun promote(source: AudioSource, video: LiveVideoSource?) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "LiveLingo 即時翻譯", NotificationManager.IMPORTANCE_LOW).apply {
                description = "背景翻譯時顯示目前音源與停止按鈕"
                setShowBadge(false)
            }
        )
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openIntent = launch?.let {
            PendingIntent.getActivity(this, 10, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val stopIntent = PendingIntent.getService(
            this, 11,
            Intent(this, AndroidTranslationForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("LiveLingo 正在進行即時翻譯")
            .setContentText(when {
                video == LiveVideoSource.CAMERA -> "麥克風與相機翻譯模式，可隨時停止"
                video == LiveVideoSource.SCREEN -> "麥克風與螢幕分享模式，鎖定螢幕可能中斷分享"
                source == AudioSource.TEAMS_CAPTIONS -> "正在讀取選取的字幕範圍，可隨時停止"
                source.isPlayback -> "音源：${source.label}；鎖定螢幕可能停止擷取"
                else -> "音源：麥克風；可切換 App 或鎖定螢幕"
            })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_media_pause, "停止並儲存", stopIntent)
            .apply { if (openIntent != null) setContentIntent(openIntent) }
            .build()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification,
            audioForegroundServiceType(source, Build.VERSION.SDK_INT, video)
        )
    }

    override fun onDestroy() {
        if (activeService?.get() === this) activeService = null
        // An old stop/start command must not cancel a newer recording request.
        if (runningRequest != latestRequest && !requestedStop) {
            super.onDestroy()
            return
        }
        val voluntary = requestedStop
        isActive = false
        pendingStart?.let {
            if (!it.isCompleted) it.completeExceptionally(IllegalStateException("背景翻譯服務提前結束。"))
        }
        pendingStart = null
        requestedStop = false
        if (!voluntary) AndroidSessionRegistry.stopFromNotification()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "app.livelingo.action.START_BACKGROUND_TRANSLATION"
        const val ACTION_STOP = "app.livelingo.action.STOP_BACKGROUND_TRANSLATION"
        private const val CHANNEL_ID = "livelingo_background_translation"
        private const val NOTIFICATION_ID = 9014
        private const val EXTRA_SOURCE = "audio_source"
        private const val EXTRA_CAMERA = "camera"
        private const val EXTRA_REQUEST = "start_request"
        @Volatile private var latestRequest = 0L

        @Volatile var isActive: Boolean = false
            private set
        @Volatile private var requestedStop = false
        @Volatile private var pendingStart: CompletableDeferred<Unit>? = null
        private var activeService: WeakReference<AndroidTranslationForegroundService>? = null

        /** Must be called while the Activity is visible (Android 14+ microphone permission). */
        fun requestStart(context: Context, source: AudioSource, camera: Boolean = false): CompletableDeferred<Unit> {
            val waiter = CompletableDeferred<Unit>()
            val request = ++latestRequest
            isActive = false
            pendingStart = waiter
            requestedStop = false
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AndroidTranslationForegroundService::class.java).setAction(ACTION_START)
                        .putExtra(EXTRA_CAMERA, camera)
                        .putExtra(EXTRA_SOURCE, source.name).putExtra(EXTRA_REQUEST, request)
                )
            } catch (failure: Exception) {
                waiter.completeExceptionally(failure)
            }
            return waiter
        }

        // Called on main after consent. Selecting another app may have hidden LiveLingo,
        // so add projection to the existing mic service instead of starting a new one.
        internal fun enableScreenSharing(request: CompletableDeferred<Unit>) {
            val service = activeService?.get()
            if (service == null || !isActive || requestedStop || pendingStart !== request || service.runningRequest != latestRequest)
                throw AudioCaptureFailure("翻譯服務已停止，請重新開始畫面分享。")
            service.promote(AudioSource.MICROPHONE, LiveVideoSource.SCREEN)
        }

        fun requestStop(context: Context) {
            ++latestRequest // Invalidate even a start intent that has not reached onStartCommand yet.
            isActive = false
            requestedStop = true
            pendingStart?.let {
                if (!it.isCompleted) it.completeExceptionally(IllegalStateException("翻譯已停止。"))
            }
            context.stopService(Intent(context, AndroidTranslationForegroundService::class.java))
        }
    }
}

internal fun audioForegroundServiceType(source: AudioSource, sdk: Int, video: LiveVideoSource? = null): Int = when {
    video != null -> {
        require(source == AudioSource.MICROPHONE)
        val mic = if (sdk >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val visual = when (video) {
            LiveVideoSource.CAMERA -> if (sdk >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
            LiveVideoSource.SCREEN -> if (sdk >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            else -> throw IllegalArgumentException("Unsupported video source")
        }
        mic or visual
    }
    source == AudioSource.TEAMS_CAPTIONS -> {
        require(sdk >= 34)
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    }
    source.isPlayback -> {
        require(sdk >= 29) { "Playback capture requires Android 10" }
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
    }
    sdk >= 30 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    else -> 0 // microphone type was introduced in Android 11.
}
