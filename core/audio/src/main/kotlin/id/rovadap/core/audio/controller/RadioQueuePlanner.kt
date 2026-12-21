package id.rovadap.core.audio.controller

import id.rovadap.core.model.AudioTrackItem

/**
 * Pure planner for Radio Auto-Queue appends. It only ever returns new items to
 * append at the tail of the queue; existing items keep their order and the
 * currently playing track is never touched.
 */
internal object RadioQueuePlanner {

    const val YTM_SCHEME = "rovadap-ytm://"

    fun onlineVideoId(uriString: String): String? {
        if (!uriString.startsWith(YTM_SCHEME)) return null
        return uriString.removePrefix(YTM_SCHEME).substringBefore('/').takeIf { it.isNotBlank() }
    }

    fun planAppend(
        existingQueue: List<AudioTrackItem>,
        fetched: List<AudioTrackItem>,
        maxOnlineQueue: Int
    ): List<AudioTrackItem> {
        val liveIds = existingQueue.mapNotNull { onlineVideoId(it.uriString) }.toMutableSet()
        val onlineCount = existingQueue.count { it.uriString.startsWith(YTM_SCHEME) }
        val capacity = (maxOnlineQueue - onlineCount).coerceAtLeast(0)
        if (capacity == 0) return emptyList()
        val accepted = mutableListOf<AudioTrackItem>()
        for (item in fetched) {
            if (accepted.size >= capacity) break
            val id = onlineVideoId(item.uriString) ?: continue
            if (liveIds.add(id)) accepted.add(item)
        }
        return accepted
    }
}
