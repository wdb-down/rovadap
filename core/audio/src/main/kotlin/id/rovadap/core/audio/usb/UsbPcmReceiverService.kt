package id.rovadap.core.audio.usb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import id.rovadap.core.audio.device.AudioOutputMonitor
import id.rovadap.core.audio.pipeline.DspEngineHolder

/**
 * Dedicated Foreground Service hosting [UsbPcmReceiverEngine] with PARTIAL_WAKE_LOCK,
 * ACTION_AUDIO_BECOMING_NOISY headphone-unplug guard, and persistent status notification.
 */
class UsbPcmReceiverService : Service() {

    private var engine: UsbPcmReceiverEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastNotifiedStatus: UsbReceiverStatus? = null

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                stopAndTeardown()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DspEngineHolder.ensureInitialized(this)
        ensureNotificationChannel()

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "RovaDAP:UsbPcmReceiverWakeLock"
        ).apply { setReferenceCounted(false) }

        val outputMonitor = AudioOutputMonitor(this)
        engine = UsbPcmReceiverEngine(
            outputMonitor = outputMonitor,
            dspKernel = DspEngineHolder.usbReceiverDspKernel,
            onStateUpdated = { uiState ->
                UsbReceiverController.publishState(uiState)
                if (uiState.status != lastNotifiedStatus) {
                    lastNotifiedStatus = uiState.status
                    mainHandler.post { updateNotification(uiState) }
                }
            },
            onStreamStarted = {
                mainHandler.post {
                    UsbReceiverController.onUsbReceiverStartingOrStreaming?.invoke()
                }
            }
        )
        activeEngine = engine

        ContextCompat.registerReceiver(
            this,
            becomingNoisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAndTeardown()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val port = intent?.getIntExtra(EXTRA_PORT, UsbPcmProtocol.DEFAULT_PORT)
                    ?: UsbReceiverController.loadSavedPort(this)
                val profileName = intent?.getStringExtra(EXTRA_PROFILE)
                val profile = if (profileName != null) {
                    UsbLatencyProfile.fromNameOrDefault(profileName)
                } else {
                    UsbReceiverController.loadSavedLatencyProfile(this)
                }

                startInForeground(
                    UsbReceiverUiState(
                        status = UsbReceiverStatus.WAITING_FOR_PC,
                        port = port,
                        latencyProfile = profile
                    )
                )
                acquireWakeLockSafe()
                engine?.start(port, profile)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startInForeground(state: UsbReceiverUiState) {
        val notification = buildNotification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(state: UsbReceiverUiState) {
        if (state.status == UsbReceiverStatus.OFF) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun buildNotification(state: UsbReceiverUiState): Notification {
        val title = when (state.status) {
            UsbReceiverStatus.STREAMING_LIVE -> "RovaDAP USB Audio: STREAMING LIVE"
            UsbReceiverStatus.WAITING_FOR_PC -> "RovaDAP USB Audio: Waiting for PC"
            UsbReceiverStatus.OFF -> "RovaDAP USB Audio: Stopped"
        }
        val text = when (state.status) {
            UsbReceiverStatus.STREAMING_LIVE ->
                "${state.formattedSampleRate()} • ${state.inputEncodingLabel} • ${state.latencyProfile.label}"
            UsbReceiverStatus.WAITING_FOR_PC ->
                "127.0.0.1:${state.port} (adb reverse tcp:${state.port})"
            UsbReceiverStatus.OFF -> ""
        }

        val stopIntent = Intent(this, UsbPcmReceiverService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentPendingIntent = if (launchIntent != null) {
            PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            null
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(contentPendingIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "USB Audio Receiver",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "PC USB Audio Receiver lossless stream status"
                    setSound(null, null)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun acquireWakeLockSafe() {
        try {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLockSafe() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopAndTeardown() {
        engine?.stop()
        releaseWakeLockSafe()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: Throwable) {
        }
        engine?.stop()
        if (activeEngine === engine) {
            activeEngine = null
        }
        engine = null
        releaseWakeLockSafe()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "id.rovadap.core.audio.usb.START"
        const val ACTION_STOP = "id.rovadap.core.audio.usb.STOP"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_PROFILE = "extra_profile"

        private const val CHANNEL_ID = "rovadap_usb_receiver"
        private const val NOTIFICATION_ID = 4821

        @Volatile
        private var activeEngine: UsbPcmReceiverEngine? = null

        fun updateLatencyProfile(profile: UsbLatencyProfile) {
            activeEngine?.updateLatencyProfile(profile)
        }
    }
}
