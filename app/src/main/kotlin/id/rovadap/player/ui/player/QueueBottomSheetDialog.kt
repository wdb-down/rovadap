package id.rovadap.player.ui.player

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.player.R
import id.rovadap.player.RovaDapApp
import id.rovadap.player.databinding.BottomSheetQueueBinding
import id.rovadap.player.databinding.ItemQueueRowBinding
import id.rovadap.player.ui.browser.resolveOnlineArtworkUrl
import id.rovadap.player.ui.online.OnlineThumbnailLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lightweight dark queue sheet for the Player tab.
 * Tap = jump to track, ✕ = remove item (active track is protected).
 */
class QueueBottomSheetDialog(
    context: Context,
    private val app: RovaDapApp,
    private val scope: CoroutineScope
) : BottomSheetDialog(context) {

    private val binding = BottomSheetQueueBinding.inflate(LayoutInflater.from(context))
    private val artScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val adapter = QueueAdapter()
    private var collectJob: Job? = null

    init {
        setContentView(binding.root)
        binding.rvQueue.layoutManager = LinearLayoutManager(context)
        binding.rvQueue.adapter = adapter
        binding.rvQueue.setItemAnimator(null)
        binding.btnClearQueue.setOnClickListener {
            app.playerRepository.clearQueueExceptCurrent()
            render()
        }
    }

    override fun show() {
        super.show()
        render()
        collectJob?.cancel()
        collectJob = scope.launch {
            app.playerRepository.uiState.collect {
                if (isShowing) render()
            }
        }
    }

    override fun dismiss() {
        collectJob?.cancel()
        collectJob = null
        artScope.cancel()
        super.dismiss()
    }

    private fun render() {
        val state = app.playerRepository.uiState.value
        val queue = state.queue
        val currentIndex = state.currentIndex
        binding.tvQueueTitle.text = "Antrean (${queue.size})"
        binding.tvQueueRadio.visibility =
            if (app.playerRepository.isRadioAutoQueueEnabled()) View.VISIBLE else View.GONE
        binding.btnClearQueue.isEnabled = queue.size > 1
        binding.btnClearQueue.alpha = if (queue.size > 1) 1f else 0.4f
        binding.tvQueueEmpty.visibility = if (queue.isEmpty()) View.VISIBLE else View.GONE
        binding.rvQueue.visibility = if (queue.isEmpty()) View.GONE else View.VISIBLE
        adapter.submit(queue, currentIndex)
    }

    private inner class QueueAdapter : RecyclerView.Adapter<QueueAdapter.VH>() {
        private var tracks: List<AudioTrackItem> = emptyList()
        private var activeIndex: Int = -1

        fun submit(list: List<AudioTrackItem>, current: Int) {
            if (tracks == list && activeIndex == current) return
            tracks = list
            activeIndex = current
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = tracks.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemQueueRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val track = tracks[position]
            val active = position == activeIndex
            holder.index.text = if (active) "▶" else "${position + 1}"
            holder.index.setTextColor(
                ContextCompat.getColor(
                    holder.itemView.context,
                    if (active) R.color.accent_gold else R.color.text_secondary
                )
            )
            holder.title.text = track.title
            holder.title.setTextColor(
                ContextCompat.getColor(
                    holder.itemView.context,
                    if (active) R.color.accent_gold else R.color.text_primary
                )
            )
            holder.sub.text = buildString {
                if (track.artist.isNotBlank()) append(track.artist)
                if (track.album.isNotBlank() && track.album != track.artist) {
                    if (isNotEmpty()) append(" — ")
                    append(track.album)
                }
            }
            holder.root.setOnClickListener {
                app.playerRepository.playQueueItemAt(position)
                dismiss()
            }
            if (active) {
                holder.remove.visibility = View.INVISIBLE
                holder.remove.isEnabled = false
            } else {
                holder.remove.visibility = View.VISIBLE
                holder.remove.isEnabled = true
                holder.remove.setOnClickListener {
                    app.playerRepository.removeQueueItemAt(position)
                    render()
                }
            }
            bindArtwork(holder, track)
        }

        override fun onViewRecycled(holder: VH) {
            holder.release()
            super.onViewRecycled(holder)
        }

        private fun bindArtwork(holder: VH, track: AudioTrackItem) {
            holder.cancelPendingArt()
            val remoteUrl = resolveOnlineArtworkUrl(track.artworkUri)
            val key = remoteUrl ?: track.filePath
            holder.boundKey = key

            if (remoteUrl != null) {
                holder.art.setImageDrawable(null)
                holder.artPlaceholder.visibility = View.VISIBLE
                holder.thumbRequest = app.onlineThumbnailLoader.load(
                    remoteUrl,
                    OnlineThumbnailLoader.SMALL_SIZE
                ) { bmp ->
                    if (holder.boundKey == key) {
                        if (bmp != null) {
                            holder.art.setImageBitmap(bmp)
                            holder.artPlaceholder.visibility = View.GONE
                        } else {
                            holder.art.setImageDrawable(null)
                            holder.artPlaceholder.visibility = View.VISIBLE
                        }
                    }
                }
                return
            }

            val path = track.filePath
            if (path.isBlank()) {
                holder.art.setImageDrawable(null)
                holder.artPlaceholder.visibility = View.VISIBLE
                return
            }
            val cached = app.albumArtCache.peek(path, 144, track.album)
            if (cached != null) {
                holder.art.setImageBitmap(cached)
                holder.artPlaceholder.visibility = View.GONE
                return
            }
            holder.art.setImageDrawable(null)
            holder.artPlaceholder.visibility = View.VISIBLE
            holder.artJob = artScope.launch {
                val bmp = app.albumArtCache.loadAlbumArt(path, 144, track.album)
                if (holder.boundKey == key) {
                    if (bmp != null) {
                        holder.art.setImageBitmap(bmp)
                        holder.artPlaceholder.visibility = View.GONE
                    } else {
                        holder.art.setImageDrawable(null)
                        holder.artPlaceholder.visibility = View.VISIBLE
                    }
                }
            }
        }

        inner class VH(binding: ItemQueueRowBinding) : RecyclerView.ViewHolder(binding.root) {
            val root: View = binding.root
            val index: TextView = binding.tvQueueIndex
            val art: ImageView = binding.ivQueueArt
            val artPlaceholder: View = binding.ivQueueArtPlaceholder
            val title: TextView = binding.tvQueueTrackTitle
            val sub: TextView = binding.tvQueueTrackSub
            val remove: ImageButton = binding.btnQueueRemove
            var artJob: Job? = null
            var thumbRequest: OnlineThumbnailLoader.Request? = null
            var boundKey: String? = null

            fun cancelPendingArt() {
                artJob?.cancel()
                artJob = null
                thumbRequest?.cancel()
                thumbRequest = null
            }

            fun release() {
                cancelPendingArt()
                boundKey = null
                art.setImageDrawable(null)
                artPlaceholder.visibility = View.VISIBLE
            }
        }
    }
}
