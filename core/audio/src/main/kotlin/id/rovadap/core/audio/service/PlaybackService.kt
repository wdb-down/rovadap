package id.rovadap.core.audio.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import id.rovadap.core.audio.online.ChunkedDataSource
import id.rovadap.core.audio.online.ONLINE_USER_AGENT
import id.rovadap.core.audio.online.OnlineResolvingHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import id.rovadap.core.audio.online.StreamCacheHolder
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import id.rovadap.core.audio.controller.SleepTimerController
import id.rovadap.core.audio.device.AudioDeviceInfoMapper
import id.rovadap.core.audio.pipeline.AudiophileAudioSink
import id.rovadap.core.audio.pipeline.DspEngineHolder
import id.rovadap.core.audio.usb.UsbReceiverController
import id.rovadap.core.dap.DapSettingsRepository
import id.rovadap.core.dap.RootVolumeKeyMonitor
import id.rovadap.core.dap.VolumeKeyGestureDetector
import id.rovadap.core.dap.VolumeSkipAction
import kotlinx.coroutines.delay

/**
 * Lightweight Media3 Foreground Service for stable screen-off gapless Hi-Res playback
 * routed through the zero-allocation 32-bit float DSP AudioSink, with:
 * - Screen-off physical volume skip (Non-Root double-tap OR opt-in Root long-press)
 * - USB DAC disconnect auto-pause safeguard
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private lateinit var audioManager: AudioManager
    private lateinit var powerManager: PowerManager
    private lateinit var dapSettingsRepo: DapSettingsRepository

    private var rootVolumeMonitor: RootVolumeKeyMonitor? = null
    private val nonRootVolumeDetector = VolumeKeyGestureDetector(doubleTapWindowMs = 400L)
    private var lastObservedVolume: Int = 0
    private var ignoreNextVolumeBroadcast = false
    private var isScreenOff = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOff = true
                    lastObservedVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    refreshScreenOffVolumeMonitor()
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOff = false
                    refreshScreenOffVolumeMonitor()
                }
                VOLUME_CHANGED_ACTION -> {
                    if (!isScreenOff) return
                    val player = mediaSession?.player ?: return
                    if (!player.isPlaying) return
                    val settings = dapSettingsRepo.current()
                    if (settings.rootVolumeLongPress || !settings.screenOffVolumeSkipNonRoot) return

                    val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
                    if (stream != AudioManager.STREAM_MUSIC) return

                    val newVol = intent.getIntExtra(
                        EXTRA_VOLUME_STREAM_VALUE,
                        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    )
                    if (ignoreNextVolumeBroadcast) {
                        ignoreNextVolumeBroadcast = false
                        lastObservedVolume = newVol
                        return
                    }

                    val prevVol = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, lastObservedVolume)
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val result = nonRootVolumeDetector.onVolumeChanged(
                        previousVolume = prevVol,
                        newVolume = newVol,
                        maxVolume = maxVol,
                        nowMs = System.currentTimeMillis()
                    )
                    lastObservedVolume = newVol

                    if (result.action != VolumeSkipAction.NONE) {
                        result.restoreVolumeTo?.let { restoreVol ->
                            if (restoreVol != newVol) {
                                ignoreNextVolumeBroadcast = true
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol, 0)
                                lastObservedVolume = restoreVol
                            }
                        }
                        when (result.action) {
                            VolumeSkipAction.NEXT_TRACK -> if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                            VolumeSkipAction.PREVIOUS_TRACK -> skipPreviousSafe(player)
                            VolumeSkipAction.NONE -> Unit
                        }
                    }
                }
            }
        }
    }

    private val usbDisconnectCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val removedUsb = removedDevices.any { AudioDeviceInfoMapper.isUsbType(it.type) }
            if (removedUsb) {
                val player = mediaSession?.player
                if (player != null && player.isPlaying) {
                    player.pause()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DspEngineHolder.ensureInitialized(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        dapSettingsRepo = DapSettingsRepository(this)
        isScreenOff = !powerManager.isInteractive
        lastObservedVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                val bufferSizeProvider = DefaultAudioTrackBufferSizeProvider.Builder()
                    .setMinPcmBufferDurationUs(500_000)
                    .setMaxPcmBufferDurationUs(1_000_000)
                    .build()
                val delegate = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(true)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioTrackBufferSizeProvider(bufferSizeProvider)
                    .build()
                return AudiophileAudioSink(
                    context = context,
                    delegate = delegate,
                    processor = DspEngineHolder.floatProcessor,
                    isDirectPcmPreferred = { dapSettingsRepo.current().directPcm24BitOutput }
                )
            }
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 10_000,
                /* maxBufferMs = */ 30_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 2_500
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val streamCache = StreamCacheHolder.get(this)
        // Leave DefaultHttpDataSource.Factory.userAgent unset so per-request DataSpec
        // "User-Agent" headers from ResolvingDataSource are not overwritten.
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(
                mapOf(
                    "User-Agent" to ONLINE_USER_AGENT,
                    "Connection" to "keep-alive"
                )
            )
        val chunkedHttpFactory = ChunkedDataSource.Factory(httpFactory)
        val resolvingUpstreamFactory = OnlineResolvingHttpDataSource.Factory(chunkedHttpFactory)
        val cacheSinkFactory = CacheDataSink.Factory()
            .setCache(streamCache)
            .setFragmentSize(ChunkedDataSource.CHUNK_BYTES)
        val cacheFactory = CacheDataSource.Factory()
            .setCache(streamCache)
            .setCacheWriteDataSinkFactory(cacheSinkFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setUpstreamDataSourceFactory(resolvingUpstreamFactory)
        val hybridFactory = id.rovadap.core.audio.online.HybridDataSource.Factory(this, cacheFactory)
        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, extractorsFactory).setDataSourceFactory(hybridFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
            .apply {
                pauseAtEndOfMediaItems = false
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) {
                            UsbReceiverController.stopIfActive(this@PlaybackService)
                        }
                        refreshScreenOffVolumeMonitor()
                    }
                })
            }

        UsbReceiverController.onUsbReceiverStartingOrStreaming = {
            val activePlayer = mediaSession?.player
            if (activePlayer != null && activePlayer.isPlaying) {
                activePlayer.pause()
            }
        }

        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId(NOTIFICATION_CHANNEL_ID)
            .build()
        setMediaNotificationProvider(notificationProvider)

        val artworkHttpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent(ONLINE_USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
        val dataSourceFactory = androidx.media3.datasource.DefaultDataSource.Factory(this, artworkHttpFactory)
        mediaSession = MediaSession.Builder(this, player)
            .setBitmapLoader(androidx.media3.session.CacheBitmapLoader(androidx.media3.datasource.DataSourceBitmapLoader(androidx.media3.datasource.DataSourceBitmapLoader.DEFAULT_EXECUTOR_SERVICE.get(), dataSourceFactory)))
            .build()

        SleepTimerController.onTimerExpired = {
            val activePlayer = mediaSession?.player
            if (activePlayer != null && activePlayer.isPlaying) {
                val originalVol = activePlayer.volume
                val steps = 10
                for (i in steps - 1 downTo 0) {
                    activePlayer.volume = originalVol * (i.toFloat() / steps.toFloat())
                    delay(120L)
                }
                activePlayer.pause()
                activePlayer.volume = originalVol
            }
        }

        rootVolumeMonitor = RootVolumeKeyMonitor(
            context = this,
            onSkipNext = {
                val p = mediaSession?.player ?: return@RootVolumeKeyMonitor
                if (p.hasNextMediaItem()) p.seekToNextMediaItem()
            },
            onSkipPrevious = {
                val p = mediaSession?.player ?: return@RootVolumeKeyMonitor
                skipPreviousSafe(p)
            }
        )

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(VOLUME_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        audioManager.registerAudioDeviceCallback(usbDisconnectCallback, Handler(Looper.getMainLooper()))
    }

    private fun refreshScreenOffVolumeMonitor() {
        val isPlaying = mediaSession?.player?.isPlaying == true
        val useRootMonitor = isScreenOff && isPlaying && dapSettingsRepo.current().rootVolumeLongPress
        if (useRootMonitor) {
            rootVolumeMonitor?.start()
        } else {
            rootVolumeMonitor?.stop()
        }
    }

    private fun skipPreviousSafe(player: Player) {
        if (player.currentPosition > 3_000L || !player.hasPreviousMediaItem()) {
            player.seekTo(0L)
        } else {
            player.seekToPreviousMediaItem()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        SleepTimerController.onTimerExpired = null
        UsbReceiverController.onUsbReceiverStartingOrStreaming = null
        rootVolumeMonitor?.stop()
        rootVolumeMonitor = null
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Throwable) {
        }
        try {
            audioManager.unregisterAudioDeviceCallback(usbDisconnectCallback)
        } catch (_: Throwable) {
        }
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "rovadap_playback"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
    }
}
