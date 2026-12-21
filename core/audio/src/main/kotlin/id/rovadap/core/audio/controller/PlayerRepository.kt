package id.rovadap.core.audio.controller

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import id.rovadap.core.audio.device.AudioOutputMonitor
import id.rovadap.core.audio.device.UsbDacEvent
import id.rovadap.core.audio.online.OnlineRadioRegistry
import id.rovadap.core.audio.pipeline.DspEngineHolder
import id.rovadap.core.audio.service.PlaybackService
import id.rovadap.core.audio.usb.UsbReceiverController
import id.rovadap.core.model.AudioOutputRouteInfo
import id.rovadap.core.model.AudioTechnicalInfo
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.model.PipelineOutputMode
import id.rovadap.core.model.PlaybackUiState
import id.rovadap.core.model.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates MediaController connection to PlaybackService, ReplayGain updates,
 * Shuffle/Repeat persistence, USB DAC events, and unified playback telemetry state.
 */
@OptIn(UnstableApi::class)
class PlayerRepository(
    private val context: Context,
    private val trackEnricher: (suspend (AudioTrackItem) -> AudioTrackItem)? = null
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val outputMonitor = AudioOutputMonitor(context)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow(
        PlaybackUiState(
            isShuffleEnabled = prefs.getBoolean(KEY_SHUFFLE, false),
            repeatMode = loadSavedRepeatMode(),
            technicalInfo = AudioTechnicalInfo(
                outputPath = outputMonitor.routeInfo.value.outputPath,
                outputDeviceName = outputMonitor.routeInfo.value.deviceName
            )
        )
    )
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()
    val usbDacEvents: SharedFlow<UsbDacEvent> = outputMonitor.usbDacEvents

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var positionJob: Job? = null
    private var enrichJob: Job? = null
    private var radioJob: Job? = null
    @Volatile
    private var radioInFlightSeed: String? = null
    private var lastRadioSeed: String? = null
    private var lastRadioAttemptAtMs: Long = 0L
    private var currentQueue: List<AudioTrackItem> = emptyList()
    @Volatile
    private var queueGeneration: Long = 0L

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncStateFromPlayer()
            if (isPlaying) {
                startPositionTicker()
            } else {
                stopPositionTicker()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            syncStateFromPlayer()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            syncStateFromPlayer()
            maybeAppendRadio()
        }

        override fun onTracksChanged(tracks: Tracks) {
            syncStateFromPlayer(tracks)
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            prefs.edit().putBoolean(KEY_SHUFFLE, shuffleModeEnabled).apply()
            syncStateFromPlayer()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            val mapped = fromExoRepeatMode(repeatMode)
            prefs.edit().putString(KEY_REPEAT, mapped.name).apply()
            syncStateFromPlayer()
            maybeAppendRadio()
        }
    }

    init {
        DspEngineHolder.ensureInitialized(context)
        scope.launch {
            outputMonitor.routeInfo.collect { route ->
                _uiState.update { state ->
                    state.copy(
                        technicalInfo = state.technicalInfo.copy(
                            outputPath = route.outputPath,
                            outputDeviceName = route.deviceName,
                            outputCapabilitiesSummary = buildCapabilitiesSummary(route)
                        )
                    )
                }
            }
        }
        scope.launch {
            DspEngineHolder.dspConfig.collect { cfg ->
                _uiState.update { state ->
                    state.copy(
                        technicalInfo = state.technicalInfo.copy(isDspBypassed = cfg.bypass)
                    )
                }
            }
        }
        scope.launch {
            DspEngineHolder.pipelineStateVersion.collect {
                val player = controller ?: return@collect
                val index = player.currentMediaItemIndex
                val track = currentQueue.getOrNull(index) ?: extractTrackFromMediaItem(player.currentMediaItem)
                val techInfo = buildTechnicalInfo(track, player.currentTracks, player.mediaItemCount > 1)
                _uiState.update { state ->
                    state.copy(technicalInfo = techInfo)
                }
            }
        }
    }

    fun connect() {
        outputMonitor.start()
        if (controller != null || controllerFuture != null) return

        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        controllerFuture = future

        future.addListener({
            try {
                val mediaController = future.get()
                controller = mediaController
                mediaController.addListener(playerListener)
                // Restore persisted shuffle & repeat state
                mediaController.shuffleModeEnabled = prefs.getBoolean(KEY_SHUFFLE, false)
                mediaController.repeatMode = toExoRepeatMode(loadSavedRepeatMode())
                _uiState.update { it.copy(isConnected = true) }
                syncStateFromPlayer()
                if (mediaController.isPlaying) {
                    startPositionTicker()
                }
            } catch (_: Throwable) {
                controllerFuture = null
            }
        }, MoreExecutors.directExecutor())
    }

    fun disconnect() {
        stopPositionTicker()
        outputMonitor.stop()
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
    }

    fun setUiTickerActive(active: Boolean) {
        if (active && controller?.isPlaying == true) {
            startPositionTicker()
        } else if (!active) {
            stopPositionTicker()
        }
    }

    fun playQueue(tracks: List<AudioTrackItem>, startIndex: Int) {
        val player = controller ?: return
        if (tracks.isEmpty() || startIndex !in tracks.indices) return

        UsbReceiverController.stopIfActive(context)
        queueGeneration++
        currentQueue = tracks
        val mediaItems = tracks.map(::toMediaItem)
        player.setMediaItems(mediaItems, startIndex, 0L)
        player.prepare()
        player.play()
        syncStateFromPlayer()
        maybeAppendRadio()
    }

    /** Radio Auto-Queue setting (default ON), persisted in player prefs. */
    fun isRadioAutoQueueEnabled(): Boolean = prefs.getBoolean(KEY_RADIO_AUTO_QUEUE, true)

    fun setRadioAutoQueueEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RADIO_AUTO_QUEUE, enabled).apply()
    }

    /** Manual "Mulai Radio": play [track], then immediately append related tracks. */
    fun startRadio(track: AudioTrackItem) {
        playQueue(listOf(track), 0)
        maybeAppendRadio(force = true)
    }

    /**
     * Inserts [track] right after the currently playing item ("Putar selanjutnya").
     */
    fun playNext(track: AudioTrackItem) {
        val player = controller ?: return
        if (player.mediaItemCount == 0) {
            queueGeneration++
            currentQueue = listOf(track)
            player.setMediaItem(toMediaItem(track))
            player.prepare()
            player.play()
            syncStateFromPlayer()
            return
        }
        val insertIndex = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
        currentQueue = currentQueue.toMutableList().also {
            if (insertIndex <= it.size) it.add(insertIndex, track) else it.add(track)
        }
        player.addMediaItem(insertIndex, toMediaItem(track))
        syncStateFromPlayer()
    }

    /**
     * Appends a single track to the end of the active queue ("Tambahkan ke antrean").
     */
    fun addToQueue(track: AudioTrackItem) {
        addTracksToQueue(listOf(track))
    }

    /**
     * Appends tracks to the end of the active queue, starting playback if the queue is empty.
     */
    fun addTracksToQueue(tracks: List<AudioTrackItem>) {
        val player = controller ?: return
        if (tracks.isEmpty()) return
        if (player.mediaItemCount == 0) {
            queueGeneration++
            currentQueue = tracks
            player.setMediaItems(tracks.map(::toMediaItem), 0, 0L)
            player.prepare()
            player.play()
            syncStateFromPlayer()
            return
        }
        currentQueue = currentQueue + tracks
        player.addMediaItems(tracks.map(::toMediaItem))
        syncStateFromPlayer()
        maybeAppendRadio()
    }

    fun playQueueItemAt(index: Int) {
        val player = controller ?: return
        if (index in 0 until player.mediaItemCount) {
            UsbReceiverController.stopIfActive(context)
            player.seekToDefaultPosition(index)
            player.play()
        }
    }

    /** Removes one queue item by index. The currently playing item cannot be removed. */
    fun removeQueueItemAt(index: Int) {
        val player = controller ?: return
        if (index !in 0 until player.mediaItemCount) return
        val current = player.currentMediaItemIndex
        if (index == current) return
        if (index < currentQueue.size) {
            currentQueue = currentQueue.toMutableList().also { it.removeAt(index) }
        }
        player.removeMediaItem(index)
        syncStateFromPlayer()
    }

    /** Clears the whole queue except the currently playing item. */
    fun clearQueueExceptCurrent() {
        val player = controller ?: return
        val current = player.currentMediaItemIndex
        if (current !in 0 until player.mediaItemCount) return
        val active = currentQueue.getOrNull(current)
        if (current + 1 < player.mediaItemCount) {
            player.removeMediaItems(current + 1, player.mediaItemCount)
        }
        if (current > 0) {
            player.removeMediaItems(0, current)
        }
        currentQueue = listOfNotNull(active)
        syncStateFromPlayer()
    }

    fun togglePlayPause() {
        val player = controller ?: return
        if (player.isPlaying) {
            player.pause()
        } else {
            UsbReceiverController.stopIfActive(context)
            if (player.playbackState == Player.STATE_IDLE && currentQueue.isNotEmpty()) {
                player.prepare()
            }
            player.play()
        }
    }

    fun toggleShuffle() {
        val player = controller
        val next = !(_uiState.value.isShuffleEnabled)
        prefs.edit().putBoolean(KEY_SHUFFLE, next).apply()
        if (player != null) {
            player.shuffleModeEnabled = next
        }
        _uiState.update { it.copy(isShuffleEnabled = next) }
    }

    fun cycleRepeatMode() {
        val current = _uiState.value.repeatMode
        val next = when (current) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        prefs.edit().putString(KEY_REPEAT, next.name).apply()
        controller?.repeatMode = toExoRepeatMode(next)
        _uiState.update { it.copy(repeatMode = next) }
    }

    fun skipToNext() {
        val player = controller ?: return
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
        }
    }

    fun skipToPrevious() {
        val player = controller ?: return
        if (player.currentPosition > 3_000L || !player.hasPreviousMediaItem()) {
            player.seekTo(0L)
        } else {
            player.seekToPreviousMediaItem()
        }
    }

    fun seekTo(positionMs: Long) {
        controller?.seekTo(positionMs.coerceAtLeast(0L))
        syncStateFromPlayer()
    }

    private fun onlineVideoId(uri: String): String? = RadioQueuePlanner.onlineVideoId(uri)

    /**
     * Radio Auto-Queue: when the active online track has <= 1 track left after it
     * (and repeat-one is off), fetch related tracks on IO and append them seamlessly.
     * Single-flight + cooldown guards stop repeated fetches for the same seed.
     */
    private fun maybeAppendRadio(force: Boolean = false) {
        val player = controller ?: return
        if (!isRadioAutoQueueEnabled()) return
        if (player.repeatMode == Player.REPEAT_MODE_ONE) return
        val count = player.mediaItemCount
        if (count <= 0) return
        val index = player.currentMediaItemIndex
        if (index !in 0 until count) return
        val current = currentQueue.getOrNull(index) ?: return
        val seed = onlineVideoId(current.uriString) ?: return
        val remaining = count - 1 - index
        if (!force && remaining > 1) return
        val provider = OnlineRadioRegistry.provider ?: return
        val now = System.currentTimeMillis()
        if (radioInFlightSeed != null) return
        if (!force && seed == lastRadioSeed && now - lastRadioAttemptAtMs < RADIO_RETRY_COOLDOWN_MS) return
        val onlineCount = currentQueue.count { it.uriString.startsWith("rovadap-ytm://") }
        if (onlineCount >= MAX_ONLINE_QUEUE) return
        val existingIds = currentQueue.mapNotNull { onlineVideoId(it.uriString) }.toSet()
        val generation = queueGeneration
        radioInFlightSeed = seed
        lastRadioSeed = seed
        lastRadioAttemptAtMs = now
        radioJob = scope.launch {
            try {
                val fetched = withContext(Dispatchers.IO) {
                    runCatching { provider.fetchRadioTracks(seed, existingIds) }.getOrDefault(emptyList())
                }
                if (fetched.isEmpty()) return@launch
                val activePlayer = controller ?: return@launch
                // Drop late results if the user already replaced the queue or enabled repeat-one.
                if (generation != queueGeneration) return@launch
                if (activePlayer.repeatMode == Player.REPEAT_MODE_ONE) return@launch
                val accepted = RadioQueuePlanner.planAppend(currentQueue, fetched, MAX_ONLINE_QUEUE)
                if (accepted.isEmpty()) return@launch
                // Tail append only: never setMediaItems/prepare, so the active track keeps playing.
                currentQueue = currentQueue + accepted
                activePlayer.addMediaItems(accepted.map(::toMediaItem))
                syncStateFromPlayer()
            } finally {
                if (radioInFlightSeed == seed) radioInFlightSeed = null
            }
        }
    }

    private fun startPositionTicker() {
        if (positionJob?.isActive == true) return
        positionJob = scope.launch {
            while (isActive) {
                val player = controller
                if (player != null && player.isPlaying) {
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val dur = resolveDuration(player, _uiState.value.currentTrack)
                    if (pos != _uiState.value.positionMs || dur != _uiState.value.durationMs) {
                        _uiState.update { state ->
                            state.copy(positionMs = pos, durationMs = dur)
                        }
                    }
                }
                delay(500L)
            }
        }
    }

    private fun stopPositionTicker() {
        positionJob?.cancel()
        positionJob = null
    }

    private fun syncStateFromPlayer(tracksOverride: Tracks? = null) {
        val player = controller ?: return
        val index = player.currentMediaItemIndex
        val track = currentQueue.getOrNull(index) ?: extractTrackFromMediaItem(player.currentMediaItem)
        DspEngineHolder.onActiveTrackChanged(track)
        scheduleTrackEnrichment(track, index)

        val activeTracks = tracksOverride ?: player.currentTracks
        val techInfo = buildTechnicalInfo(track, activeTracks, player.mediaItemCount > 1)

        _uiState.update { state ->
            state.copy(
                currentTrack = track,
                queue = currentQueue,
                currentIndex = index,
                isPlaying = player.isPlaying,
                isShuffleEnabled = player.shuffleModeEnabled,
                repeatMode = fromExoRepeatMode(player.repeatMode),
                positionMs = player.currentPosition.coerceAtLeast(0L),
                durationMs = resolveDuration(player, track),
                isConnected = true,
                technicalInfo = techInfo
            )
        }
    }

    private fun scheduleTrackEnrichment(track: AudioTrackItem?, index: Int) {
        val enricher = trackEnricher ?: return
        if (track == null) return
        if (track.uriString.startsWith("rovadap-ytm://") || track.uriString.startsWith("http")) return
        if (track.replayGainTrackDb != null && track.sampleRateHz > 0 && track.bitrateKbps > 0) return

        enrichJob?.cancel()
        enrichJob = scope.launch {
            val enriched = enricher(track)
            if (enriched == track) return@launch
            if (index in currentQueue.indices && currentQueue[index].id == enriched.id) {
                currentQueue = currentQueue.toMutableList().also { it[index] = enriched }
            }
            if (_uiState.value.currentTrack?.id == enriched.id) {
                DspEngineHolder.onActiveTrackChanged(enriched)
                val player = controller
                val techInfo = buildTechnicalInfo(
                    enriched,
                    player?.currentTracks ?: Tracks.EMPTY,
                    (player?.mediaItemCount ?: 0) > 1
                )
                _uiState.update { it.copy(currentTrack = enriched, technicalInfo = techInfo) }
            }
        }
    }

    private fun resolveDuration(player: Player, track: AudioTrackItem?): Long {
        val playerDuration = player.duration
        return if (playerDuration != C.TIME_UNSET && playerDuration > 0L) {
            playerDuration
        } else {
            track?.durationMs ?: 0L
        }
    }

    private fun buildTechnicalInfo(
        track: AudioTrackItem?,
        tracks: Tracks,
        hasMultipleItems: Boolean
    ): AudioTechnicalInfo {
        var decoderSampleRate = 0
        var decoderBitrate = 0
        var decoderChannels = 0
        var decoderBitDepth = 0
        var decoderFormat: String? = null

        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_AUDIO && group.isSelected) {
                val format = group.getTrackFormat(0)
                if (format.sampleRate > 0) decoderSampleRate = format.sampleRate
                if (format.bitrate > 0) decoderBitrate = format.bitrate / 1000
                if (format.channelCount > 0) decoderChannels = format.channelCount
                decoderBitDepth = pcmEncodingToBits(format.pcmEncoding)
                decoderFormat = mimeToLabel(format.sampleMimeType)
                break
            }
        }

        val isOnline = track?.uriString?.startsWith("rovadap-ytm://") == true ||
            track?.uriString?.startsWith("http") == true
        val formatLabel = if (isOnline) {
            decoderFormat ?: track?.format?.takeIf { it != "--" } ?: "--"
        } else {
            track?.format?.takeIf { it != "--" } ?: decoderFormat ?: "--"
        }
        val sourceLabel = if (isOnline) "ONLINE" else "LOCAL"
        val sampleRate = if (isOnline && decoderSampleRate > 0) {
            decoderSampleRate
        } else {
            track?.sampleRateHz?.takeIf { it > 0 } ?: decoderSampleRate
        }
        val bitDepth = track?.bitDepth?.takeIf { it > 0 } ?: decoderBitDepth
        val bitrate = if (isOnline && decoderBitrate > 0) {
            decoderBitrate
        } else {
            track?.bitrateKbps?.takeIf { it > 0 } ?: decoderBitrate
        }
        val channels = track?.channels?.takeIf { it > 0 } ?: decoderChannels.takeIf { it > 0 } ?: 2

        val processor = DspEngineHolder.floatProcessor
        val dspCfg = DspEngineHolder.dspConfig.value
        val route = outputMonitor.refreshRouteInfo()
        val effectiveOutputMode = if (DspEngineHolder.isDirectPcm24BitActive &&
            processor.activeOutputMode == PipelineOutputMode.DIRECT_PCM_24BIT
        ) {
            PipelineOutputMode.DIRECT_PCM_24BIT
        } else if (processor.activeOutputMode == PipelineOutputMode.DIRECT_PCM_24BIT) {
            PipelineOutputMode.FLOAT_32BIT
        } else {
            processor.activeOutputMode
        }

        return AudioTechnicalInfo(
            format = formatLabel,
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
            bitrateKbps = bitrate,
            channels = channels,
            outputPath = route.outputPath,
            outputDeviceName = route.deviceName,
            outputCapabilitiesSummary = buildCapabilitiesSummary(route),
            is32BitFloatPipelineActive = track != null && processor.isFloatPipelineActive,
            pipelineOutputMode = effectiveOutputMode,
            isDspBypassed = dspCfg.bypass,
            isGaplessReady = hasMultipleItems,
            sourceLabel = sourceLabel
        )
    }

    private fun buildCapabilitiesSummary(route: AudioOutputRouteInfo): String? {
        if (!route.isUsbDac) return null
        val maxRate = route.supportedSampleRates.maxOrNull()?.let { "${it / 1000} kHz" }
        val enc = when {
            route.supportsFloatPcm -> "Float/24b"
            route.supports24BitPcm -> "24-bit"
            else -> "16-bit"
        }
        return if (maxRate != null) "$maxRate • $enc" else enc
    }

    private fun pcmEncodingToBits(encoding: Int): Int {
        return when (encoding) {
            C.ENCODING_PCM_8BIT -> 8
            C.ENCODING_PCM_16BIT -> 16
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
            else -> 0
        }
    }

    private fun mimeToLabel(mime: String?): String? {
        return when (mime) {
            "audio/flac" -> "FLAC"
            "audio/raw" -> "WAV"
            "audio/alac" -> "ALAC"
            "audio/opus" -> "OPUS"
            "audio/vorbis" -> "OGG"
            "audio/mpeg" -> "MP3"
            "audio/mp4a-latm" -> "AAC"
            "audio/aac" -> "AAC"
            else -> null
        }
    }

    private fun loadSavedRepeatMode(): RepeatMode {
        val raw = prefs.getString(KEY_REPEAT, RepeatMode.OFF.name) ?: RepeatMode.OFF.name
        return try {
            RepeatMode.valueOf(raw)
        } catch (_: Throwable) {
            RepeatMode.OFF
        }
    }

    private fun toExoRepeatMode(mode: RepeatMode): Int {
        return when (mode) {
            RepeatMode.OFF -> Player.REPEAT_MODE_OFF
            RepeatMode.ALL -> Player.REPEAT_MODE_ALL
            RepeatMode.ONE -> Player.REPEAT_MODE_ONE
        }
    }

    private fun fromExoRepeatMode(exoMode: Int): RepeatMode {
        return when (exoMode) {
            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
            else -> RepeatMode.OFF
        }
    }

    private fun toMediaItem(track: AudioTrackItem): MediaItem {
        val extras = Bundle().apply {
            putLong(EXTRA_TRACK_ID, track.id)
            putString(EXTRA_FILE_PATH, track.filePath)
            putString(EXTRA_FORMAT, track.format)
            putInt(EXTRA_SAMPLE_RATE, track.sampleRateHz)
            putInt(EXTRA_BIT_DEPTH, track.bitDepth)
            putInt(EXTRA_BITRATE, track.bitrateKbps)
            putInt(EXTRA_CHANNELS, track.channels)
            putLong(EXTRA_DURATION_MS, track.durationMs)
            track.replayGainTrackDb?.let { putFloat(EXTRA_RG_TRACK_DB, it) }
            track.replayGainAlbumDb?.let { putFloat(EXTRA_RG_ALBUM_DB, it) }
            track.replayGainTrackPeak?.let { putFloat(EXTRA_RG_TRACK_PEAK, it) }
            track.replayGainAlbumPeak?.let { putFloat(EXTRA_RG_ALBUM_PEAK, it) }
            if (track.artworkUri.isNotBlank()) putString(EXTRA_ARTWORK_URI, track.artworkUri)
        }

        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setTrackNumber(track.trackNumber)
            .setExtras(extras)
        if (track.artworkUri.isNotBlank()) {
            metadataBuilder.setArtworkUri(Uri.parse(track.artworkUri))
        }
        val metadata = metadataBuilder.build()

        val builder = MediaItem.Builder()
            .setMediaId(track.id.toString())
            .setUri(Uri.parse(track.uriString))
            .setMediaMetadata(metadata)

        if (track.uriString.startsWith("rovadap-ytm://")) {
            builder.setCustomCacheKey(track.uriString.removePrefix("rovadap-ytm://"))
        }

        if (track.isCueTrack) {
            val clipBuilder = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(track.cueStartMs.coerceAtLeast(0L))
            if (track.cueEndMs > track.cueStartMs) {
                clipBuilder.setEndPositionMs(track.cueEndMs)
            }
            builder.setClippingConfiguration(clipBuilder.build())
        }

        return builder.build()
    }

    private fun extractTrackFromMediaItem(item: MediaItem?): AudioTrackItem? {
        item ?: return null
        val md = item.mediaMetadata
        val extras = md.extras
        val filePath = extras?.getString(EXTRA_FILE_PATH).orEmpty()
        return AudioTrackItem(
            id = extras?.getLong(EXTRA_TRACK_ID) ?: 0L,
            title = md.title?.toString() ?: "Unknown Track",
            artist = md.artist?.toString() ?: "Unknown Artist",
            album = md.albumTitle?.toString() ?: "Unknown Album",
            trackNumber = md.trackNumber ?: 0,
            uriString = item.localConfiguration?.uri?.toString().orEmpty(),
            filePath = filePath,
            folderPath = filePath.substringBeforeLast('/', ""),
            fileName = filePath.substringAfterLast('/', ""),
            durationMs = extras?.getLong(EXTRA_DURATION_MS) ?: 0L,
            format = extras?.getString(EXTRA_FORMAT) ?: "--",
            sampleRateHz = extras?.getInt(EXTRA_SAMPLE_RATE) ?: 0,
            bitDepth = extras?.getInt(EXTRA_BIT_DEPTH) ?: 0,
            bitrateKbps = extras?.getInt(EXTRA_BITRATE) ?: 0,
            channels = extras?.getInt(EXTRA_CHANNELS) ?: 2,
            replayGainTrackDb = if (extras?.containsKey(EXTRA_RG_TRACK_DB) == true) extras.getFloat(EXTRA_RG_TRACK_DB) else null,
            replayGainAlbumDb = if (extras?.containsKey(EXTRA_RG_ALBUM_DB) == true) extras.getFloat(EXTRA_RG_ALBUM_DB) else null,
            replayGainTrackPeak = if (extras?.containsKey(EXTRA_RG_TRACK_PEAK) == true) extras.getFloat(EXTRA_RG_TRACK_PEAK) else null,
            replayGainAlbumPeak = if (extras?.containsKey(EXTRA_RG_ALBUM_PEAK) == true) extras.getFloat(EXTRA_RG_ALBUM_PEAK) else null,
            artworkUri = (md.artworkUri?.toString() ?: extras?.getString(EXTRA_ARTWORK_URI)).orEmpty()
        )
    }

    companion object {
        private const val PREFS_NAME = "rovadap_player_prefs"
        private const val KEY_SHUFFLE = "shuffle_enabled"
        private const val KEY_REPEAT = "repeat_mode"
        private const val KEY_RADIO_AUTO_QUEUE = "online_radio_auto_queue"
        private const val MAX_ONLINE_QUEUE = 100
        private const val RADIO_RETRY_COOLDOWN_MS = 2 * 60 * 1000L

        private const val EXTRA_TRACK_ID = "track_id"
        private const val EXTRA_FILE_PATH = "file_path"
        private const val EXTRA_FORMAT = "format"
        private const val EXTRA_SAMPLE_RATE = "sample_rate"
        private const val EXTRA_BIT_DEPTH = "bit_depth"
        private const val EXTRA_BITRATE = "bitrate"
        private const val EXTRA_CHANNELS = "channels"
        private const val EXTRA_DURATION_MS = "duration_ms"
        private const val EXTRA_RG_TRACK_DB = "rg_track_db"
        private const val EXTRA_RG_ALBUM_DB = "rg_album_db"
        private const val EXTRA_RG_TRACK_PEAK = "rg_track_peak"
        private const val EXTRA_RG_ALBUM_PEAK = "rg_album_peak"
        private const val EXTRA_ARTWORK_URI = "artwork_uri"
    }
}
