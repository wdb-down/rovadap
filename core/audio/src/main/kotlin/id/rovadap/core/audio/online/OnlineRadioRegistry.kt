package id.rovadap.core.audio.online

import id.rovadap.core.model.AudioTrackItem

/**
 * Abstraction implemented by :core:online so :core:audio's PlayerRepository can
 * request related tracks for Radio Auto-Queue without a circular module dependency.
 */
interface OnlineRadioProvider {
    fun fetchRadioTracks(seedVideoId: String, existingVideoIds: Set<String>): List<AudioTrackItem>
}

object OnlineRadioRegistry {
    @Volatile
    var provider: OnlineRadioProvider? = null
}
