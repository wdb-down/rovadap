package id.rovadap.player.ui.player

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.rovadap.core.model.PlaybackUiState
import id.rovadap.core.scanner.AlbumArtCache
import id.rovadap.core.scanner.normalizeArtworkUrl
import id.rovadap.player.RovaDapApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class NowPlayingViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as RovaDapApp
    val playbackState: StateFlow<PlaybackUiState> = app.playerRepository.uiState

    private val _albumArt = MutableStateFlow<Bitmap?>(null)
    val albumArt: StateFlow<Bitmap?> = _albumArt.asStateFlow()

    private var lastLoadedArtKey: String? = null

    fun loadAlbumArtIfNeeded(filePath: String?, album: String? = null, artworkUri: String? = null) {
        val remoteUrl = artworkUri?.takeIf { it.isNotBlank() }?.let { normalizeArtworkUrl(it) }
        if (remoteUrl != null) {
            val key = "remote|$remoteUrl"
            if (key == lastLoadedArtKey) return
            lastLoadedArtKey = key
            app.albumArtCache.peekRemoteArt(remoteUrl, 512)?.let {
                _albumArt.value = it
                return
            }
            _albumArt.value = null
            viewModelScope.launch {
                val bitmap = app.albumArtCache.loadRemoteArt(artworkUri ?: "", 512)
                if (lastLoadedArtKey == key) {
                    _albumArt.value = bitmap
                }
            }
            return
        }
        if (filePath.isNullOrBlank()) {
            lastLoadedArtKey = null
            _albumArt.value = null
            return
        }
        val key = "$filePath|${album.orEmpty()}"
        if (key == lastLoadedArtKey) return
        lastLoadedArtKey = key
        app.albumArtCache.peek(filePath, 512, album)?.let {
            _albumArt.value = it
            return
        }
        _albumArt.value = null
        viewModelScope.launch {
            val bitmap = app.albumArtCache.loadAlbumArt(filePath, 512, album)
            if (lastLoadedArtKey == key) {
                _albumArt.value = bitmap
            }
        }
    }

    fun togglePlayPause() = app.playerRepository.togglePlayPause()
    fun skipNext() = app.playerRepository.skipToNext()
    fun skipPrevious() = app.playerRepository.skipToPrevious()
    fun toggleShuffle() = app.playerRepository.toggleShuffle()
    fun cycleRepeatMode() = app.playerRepository.cycleRepeatMode()
    fun seekTo(positionMs: Long) = app.playerRepository.seekTo(positionMs)
}