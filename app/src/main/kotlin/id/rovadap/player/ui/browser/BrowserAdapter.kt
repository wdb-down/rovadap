package id.rovadap.player.ui.browser

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import id.rovadap.core.model.AlbumGroup
import id.rovadap.core.model.ArtistGroup
import id.rovadap.core.model.AudioPlaylist
import id.rovadap.core.model.AudioTrackItem
import id.rovadap.core.model.MusicFolder
import id.rovadap.core.online.OnlineAlbumDetail
import id.rovadap.core.online.OnlineArtistDetail
import id.rovadap.core.online.OnlineHomeShelf
import id.rovadap.core.online.OnlineShelfItem
import id.rovadap.core.online.OnlineTrack
import id.rovadap.core.online.ShelfItemType
import id.rovadap.core.scanner.AlbumArtCache
import id.rovadap.core.scanner.TrackTitleCleaner
import id.rovadap.player.R
import id.rovadap.player.databinding.ItemAlbumCardBinding
import id.rovadap.player.databinding.ItemCategoryRowBinding
import id.rovadap.player.databinding.ItemFolderBinding
import id.rovadap.player.databinding.ItemLibraryGroupBinding
import id.rovadap.player.databinding.ItemOnlineHeaderBinding
import id.rovadap.player.databinding.ItemOnlineLoginPromptBinding
import id.rovadap.player.databinding.ItemOnlineMixRowBinding
import id.rovadap.player.databinding.ItemOnlineSectionBinding
import id.rovadap.player.databinding.ItemOnlineShelfBinding
import id.rovadap.player.databinding.ItemOnlineSquareCardBinding
import id.rovadap.player.databinding.ItemOnlineWideCardBinding
import id.rovadap.player.databinding.ItemPlaylistBinding
import id.rovadap.player.databinding.ItemTrackBinding
import id.rovadap.player.ui.TimeFormatter
import id.rovadap.player.ui.online.OnlineThumbnailLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal fun resolveOnlineArtworkUrl(artworkUri: String?): String? {
    val clean = artworkUri?.trim().orEmpty()
    return if (clean.startsWith("http://", ignoreCase = true) ||
        clean.startsWith("https://", ignoreCase = true)
    ) {
        clean
    } else {
        null
    }
}

sealed interface BrowserRow {
    data class FolderRow(val folder: MusicFolder) : BrowserRow
    data class PlaylistRow(val playlist: AudioPlaylist) : BrowserRow
    data class AlbumRow(val album: AlbumGroup) : BrowserRow
    data class AlbumCardRow(val album: AlbumGroup) : BrowserRow
    data class ArtistRow(val artist: ArtistGroup) : BrowserRow
    data class CategoryRow(val kind: String, val title: String, val subtitle: String) : BrowserRow
    data class TrackRow(val track: AudioTrackItem, val trackIndexInFolder: Int) : BrowserRow
    data class OnlineRow(val track: OnlineTrack) : BrowserRow
    data class OnlineShelfItemRow(val item: OnlineShelfItem) : BrowserRow
    data class OnlineShelfRow(val shelf: OnlineHomeShelf) : BrowserRow
    data class OnlineAlbumHeaderRow(val album: OnlineAlbumDetail) : BrowserRow
    data class OnlineArtistHeaderRow(val artist: OnlineArtistDetail) : BrowserRow
    data class OnlineSectionRow(val title: String) : BrowserRow
    data object OnlineLoginPromptRow : BrowserRow
}

class BrowserAdapter(
    private val onFolderClick: (MusicFolder) -> Unit,
    private val onFolderLongClick: ((MusicFolder) -> Unit)? = null,
    private val onPlaylistClick: ((AudioPlaylist) -> Unit)? = null,
    private val onPlaylistMoreClick: ((AudioPlaylist, View) -> Unit)? = null,
    private val onAlbumClick: ((AlbumGroup) -> Unit)? = null,
    private val onAlbumMoreClick: ((AlbumGroup, View) -> Unit)? = null,
    private val onArtistClick: ((ArtistGroup) -> Unit)? = null,
    private val onArtistMoreClick: ((ArtistGroup, View) -> Unit)? = null,
    private val onCategoryClick: ((String) -> Unit)? = null,
    private val onTrackClick: (BrowserRow.TrackRow) -> Unit,
    private val onTrackMoreClick: ((BrowserRow.TrackRow, View) -> Unit)? = null,
    private val onOnlineTrackClick: ((OnlineTrack) -> Unit)? = null,
    private val onOnlineTrackMoreClick: ((OnlineTrack, View) -> Unit)? = null,
    private val albumArtCache: AlbumArtCache? = null,
    private val onOnlineShelfItemClick: ((OnlineShelfItem) -> Unit)? = null,
    private val onOnlineShelfItemMore: ((OnlineShelfItem, View) -> Unit)? = null,
    private val onOnlinePlayAll: ((List<OnlineTrack>) -> Unit)? = null,
    private val onOnlineShuffle: ((List<OnlineTrack>) -> Unit)? = null,
    private val sharedOnlinePool: RecyclerView.RecycledViewPool? = null,
    private val onOnlineLoginClick: (() -> Unit)? = null,
    private val thumbnailLoader: OnlineThumbnailLoader? = null
) : ListAdapter<BrowserRow, RecyclerView.ViewHolder>(DiffCallback) {

    private val artScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val onlinePool: RecyclerView.RecycledViewPool =
        sharedOnlinePool ?: RecyclerView.RecycledViewPool()

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is BrowserRow.FolderRow -> TYPE_FOLDER
        is BrowserRow.PlaylistRow -> TYPE_PLAYLIST
        is BrowserRow.AlbumRow -> TYPE_ALBUM
        is BrowserRow.AlbumCardRow -> TYPE_ALBUM_CARD
        is BrowserRow.ArtistRow -> TYPE_ARTIST
        is BrowserRow.CategoryRow -> TYPE_CATEGORY
        is BrowserRow.TrackRow -> TYPE_TRACK
        is BrowserRow.OnlineRow -> TYPE_ONLINE
        is BrowserRow.OnlineShelfItemRow -> TYPE_ONLINE_ITEM
        is BrowserRow.OnlineShelfRow -> TYPE_ONLINE_SHELF
        is BrowserRow.OnlineAlbumHeaderRow, is BrowserRow.OnlineArtistHeaderRow -> TYPE_ONLINE_HEADER
        is BrowserRow.OnlineSectionRow -> TYPE_ONLINE_SECTION
        is BrowserRow.OnlineLoginPromptRow -> TYPE_ONLINE_LOGIN_PROMPT
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_FOLDER -> FolderViewHolder(ItemFolderBinding.inflate(inflater, parent, false))
            TYPE_PLAYLIST -> PlaylistViewHolder(ItemPlaylistBinding.inflate(inflater, parent, false))
            TYPE_ALBUM -> AlbumViewHolder(ItemLibraryGroupBinding.inflate(inflater, parent, false))
            TYPE_ALBUM_CARD -> AlbumCardViewHolder(ItemAlbumCardBinding.inflate(inflater, parent, false))
            TYPE_ARTIST -> ArtistViewHolder(ItemLibraryGroupBinding.inflate(inflater, parent, false))
            TYPE_CATEGORY -> CategoryViewHolder(ItemCategoryRowBinding.inflate(inflater, parent, false))
            TYPE_ONLINE -> OnlineTrackViewHolder(ItemTrackBinding.inflate(inflater, parent, false))
            TYPE_ONLINE_ITEM -> OnlineShelfItemViewHolder(ItemTrackBinding.inflate(inflater, parent, false))
            TYPE_ONLINE_SHELF -> OnlineShelfViewHolder(ItemOnlineShelfBinding.inflate(inflater, parent, false))
            TYPE_ONLINE_HEADER -> OnlineHeaderViewHolder(ItemOnlineHeaderBinding.inflate(inflater, parent, false))
            TYPE_ONLINE_SECTION -> OnlineSectionViewHolder(ItemOnlineSectionBinding.inflate(inflater, parent, false))
            TYPE_ONLINE_LOGIN_PROMPT -> OnlineLoginPromptViewHolder(ItemOnlineLoginPromptBinding.inflate(inflater, parent, false))
            else -> TrackViewHolder(ItemTrackBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is BrowserRow.FolderRow -> (holder as FolderViewHolder).bind(row.folder)
            is BrowserRow.PlaylistRow -> (holder as PlaylistViewHolder).bind(row.playlist)
            is BrowserRow.AlbumRow -> (holder as AlbumViewHolder).bind(row.album)
            is BrowserRow.AlbumCardRow -> (holder as AlbumCardViewHolder).bind(row.album)
            is BrowserRow.ArtistRow -> (holder as ArtistViewHolder).bind(row.artist)
            is BrowserRow.CategoryRow -> (holder as CategoryViewHolder).bind(row)
            is BrowserRow.TrackRow -> (holder as TrackViewHolder).bind(row)
            is BrowserRow.OnlineRow -> (holder as OnlineTrackViewHolder).bind(row.track)
            is BrowserRow.OnlineShelfItemRow -> (holder as OnlineShelfItemViewHolder).bind(row.item)
            is BrowserRow.OnlineShelfRow -> (holder as OnlineShelfViewHolder).bind(row.shelf)
            is BrowserRow.OnlineAlbumHeaderRow -> (holder as OnlineHeaderViewHolder).bindAlbum(row.album)
            is BrowserRow.OnlineArtistHeaderRow -> (holder as OnlineHeaderViewHolder).bindArtist(row.artist)
            is BrowserRow.OnlineSectionRow -> (holder as OnlineSectionViewHolder).bind(row.title)
            is BrowserRow.OnlineLoginPromptRow -> (holder as OnlineLoginPromptViewHolder).bind()
        }
        prefetchArtAround(position)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is TrackViewHolder -> holder.release()
            is OnlineTrackViewHolder -> holder.release()
            is OnlineShelfItemViewHolder -> holder.release()
            is OnlineHeaderViewHolder -> holder.release()
        }
        super.onViewRecycled(holder)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private data class ArtSpec(val path: String, val album: String?, val maxSizePx: Int)

    private fun artSpec(row: BrowserRow): ArtSpec? = when (row) {
        is BrowserRow.TrackRow -> row.track.filePath.takeIf { it.isNotBlank() }
            ?.let { ArtSpec(it, row.track.album, 144) }
        is BrowserRow.AlbumCardRow -> row.album.tracks.firstOrNull { it.filePath.isNotBlank() }
            ?.let { ArtSpec(it.filePath, row.album.albumName, 384) }
        else -> null
    }

    private fun prefetchArtAround(position: Int) {
        val cache = albumArtCache ?: return
        for (offset in 1..4) {
            val p = position + offset
            if (p >= itemCount) break
            val spec = artSpec(getItem(p)) ?: continue
            if (cache.peek(spec.path, spec.maxSizePx, spec.album) != null) continue
            artScope.launch {
                cache.loadAlbumArt(spec.path, spec.maxSizePx, spec.album)
            }
        }
    }

    private fun loadArtInto(
        target: ImageView,
        placeholder: View,
        filePath: String?,
        album: String?,
        maxSizePx: Int,
        isStillBound: () -> Boolean
    ): Job? {
        val cache = albumArtCache
        if (cache == null || filePath.isNullOrBlank()) {
            target.setImageDrawable(null)
            placeholder.visibility = View.VISIBLE
            return null
        }
        val cached = cache.peek(filePath, maxSizePx, album)
        if (cached != null) {
            target.setImageBitmap(cached)
            placeholder.visibility = View.GONE
            return null
        }
        target.setImageDrawable(null)
        placeholder.visibility = View.VISIBLE
        return artScope.launch {
            val bitmap = cache.loadAlbumArt(filePath, maxSizePx, album)
            if (isStillBound()) {
                if (bitmap != null) {
                    target.setImageBitmap(bitmap)
                    placeholder.visibility = View.GONE
                } else {
                    target.setImageDrawable(null)
                    placeholder.visibility = View.VISIBLE
                }
            }
        }
    }

    inner class FolderViewHolder(
        private val binding: ItemFolderBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(folder: MusicFolder) {
            binding.tvFolderName.text = folder.name
            binding.tvFolderInfo.text = buildString {
                if (folder.subFolderCount > 0) append("${folder.subFolderCount} folders")
                if (folder.subFolderCount > 0 && folder.trackCount > 0) append(" • ")
                if (folder.trackCount > 0) append("${folder.trackCount} tracks")
                if (folder.subFolderCount == 0 && folder.trackCount == 0) append("Empty")
            }
            binding.root.setOnClickListener { onFolderClick(folder) }
            binding.root.setOnLongClickListener {
                onFolderLongClick?.invoke(folder)
                onFolderLongClick != null
            }
        }
    }

    inner class PlaylistViewHolder(
        private val binding: ItemPlaylistBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(playlist: AudioPlaylist) {
            binding.tvPlaylistName.text = playlist.name
            binding.tvPlaylistCount.text = "${playlist.tracks.size} tracks"
            binding.root.setOnClickListener { onPlaylistClick?.invoke(playlist) }
            binding.btnPlaylistMore.setOnClickListener { view ->
                onPlaylistMoreClick?.invoke(playlist, view)
            }
            binding.root.setOnLongClickListener {
                onPlaylistMoreClick?.invoke(playlist, binding.btnPlaylistMore)
                onPlaylistMoreClick != null
            }
        }
    }

    inner class AlbumViewHolder(
        private val binding: ItemLibraryGroupBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(album: AlbumGroup) {
            binding.ivGroupIcon.setImageResource(
                if (album.isSingle) R.drawable.ic_music_note else R.drawable.ic_headphones
            )
            binding.tvGroupTitle.text = album.albumName
            binding.tvGroupSub.text = album.artistName
            binding.tvGroupBadge.text = if (album.isSingle) {
                if (album.tracks.size == 1) "SINGLE" else "SINGLE • ${album.tracks.size}"
            } else {
                "${album.tracks.size} TRACKS"
            }
            binding.root.setOnClickListener { onAlbumClick?.invoke(album) }
            binding.btnGroupMore.setOnClickListener { view ->
                onAlbumMoreClick?.invoke(album, view)
            }
            binding.root.setOnLongClickListener {
                onAlbumMoreClick?.invoke(album, binding.btnGroupMore)
                onAlbumMoreClick != null
            }
        }
    }

    inner class AlbumCardViewHolder(
        private val binding: ItemAlbumCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private var artJob: Job? = null
        private var boundArtPath: String? = null

        fun bind(album: AlbumGroup) {
            binding.tvAlbumTitle.text = album.albumName
            binding.tvAlbumArtist.text = album.artistName

            val coverPath = album.tracks.firstOrNull { it.filePath.isNotBlank() }?.filePath
            artJob?.cancel()
            boundArtPath = coverPath
            artJob = loadArtInto(
                target = binding.ivAlbumCover,
                placeholder = binding.ivAlbumPlaceholder,
                filePath = coverPath,
                album = album.albumName,
                maxSizePx = 384
            ) { boundArtPath == coverPath }

            binding.root.setOnClickListener { onAlbumClick?.invoke(album) }
            binding.btnAlbumMore.setOnClickListener { view ->
                onAlbumMoreClick?.invoke(album, view)
            }
            binding.root.setOnLongClickListener {
                onAlbumMoreClick?.invoke(album, binding.btnAlbumMore)
                onAlbumMoreClick != null
            }
        }
    }

    inner class ArtistViewHolder(
        private val binding: ItemLibraryGroupBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(artist: ArtistGroup) {
            binding.ivGroupIcon.setImageResource(R.drawable.ic_headphones)
            binding.tvGroupTitle.text = artist.artistName
            binding.tvGroupSub.text = buildString {
                if (artist.albumCount > 0) append("${artist.albumCount} album(s)")
                if (artist.albumCount > 0 && artist.singleCount > 0) append(" • ")
                if (artist.singleCount > 0) append("${artist.singleCount} single(s)")
                if (artist.albumCount == 0 && artist.singleCount == 0) append("Tracks")
            }
            binding.tvGroupBadge.text = "${artist.tracks.size} TRACKS"
            binding.root.setOnClickListener { onArtistClick?.invoke(artist) }
            binding.btnGroupMore.setOnClickListener { view ->
                onArtistMoreClick?.invoke(artist, view)
            }
            binding.root.setOnLongClickListener {
                onArtistMoreClick?.invoke(artist, binding.btnGroupMore)
                onArtistMoreClick != null
            }
        }
    }

    inner class CategoryViewHolder(
        private val binding: ItemCategoryRowBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(category: BrowserRow.CategoryRow) {
            binding.tvCategoryTitle.text = category.title
            binding.tvCategorySub.text = category.subtitle
            binding.tvCategorySub.visibility = if (category.subtitle.isBlank()) View.GONE else View.VISIBLE
            binding.root.setOnClickListener { onCategoryClick?.invoke(category.kind) }
        }
    }

    inner class TrackViewHolder(
        private val binding: ItemTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private var artJob: Job? = null
        private val remoteArt = RemoteArtBinder(binding.ivTrackArt, binding.ivTrackArtPlaceholder)
        private var boundArtKey: String? = null

        fun bind(row: BrowserRow.TrackRow) {
            val track = row.track
            binding.tvTrackTitle.text = TrackTitleCleaner.clean(track.title, track.fileName, track.artist)
            binding.tvTrackSub.text = "${track.artist} | ${track.album}"

            val sampleKhz = if (track.sampleRateHz > 0) {
                if (track.sampleRateHz % 1000 == 0) {
                    "${track.sampleRateHz / 1000}k"
                } else {
                    String.format(java.util.Locale.US, "%.1fk", track.sampleRateHz / 1000.0)
                }
            } else ""
            val bitStr = if (track.bitDepth > 0) "/${track.bitDepth}b" else ""
            binding.tvTrackSpecBadge.text = "${track.format} $sampleKhz$bitStr".trim()
            binding.tvTrackDuration.text = TimeFormatter.formatMs(track.durationMs)

            artJob?.cancel()
            artJob = null
            val remoteUrl = resolveOnlineArtworkUrl(track.artworkUri)
            if (remoteUrl != null) {
                boundArtKey = remoteUrl
                remoteArt.bind(remoteUrl, OnlineThumbnailLoader.SMALL_SIZE)
            } else {
                remoteArt.release()
                val path = track.filePath
                boundArtKey = path
                artJob = loadArtInto(
                    target = binding.ivTrackArt,
                    placeholder = binding.ivTrackArtPlaceholder,
                    filePath = path,
                    album = track.album,
                    maxSizePx = 144
                ) { boundArtKey == path }
            }

            binding.root.setOnClickListener { onTrackClick(row) }
            if (onTrackMoreClick != null) {
                binding.btnTrackMore.visibility = View.VISIBLE
                binding.btnTrackMore.setOnClickListener { view -> onTrackMoreClick.invoke(row, view) }
                binding.root.setOnLongClickListener {
                    onTrackMoreClick.invoke(row, binding.btnTrackMore)
                    true
                }
            } else {
                binding.btnTrackMore.visibility = View.GONE
            }
        }

        fun release() {
            artJob?.cancel()
            artJob = null
            boundArtKey = null
            remoteArt.release()
        }
    }

    inner class OnlineTrackViewHolder(
        private val binding: ItemTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private var artJob: Job? = null
        private var boundUrl: String? = null

        fun bind(track: OnlineTrack) {
            binding.tvTrackTitle.text = track.title
            binding.tvTrackSub.text = track.artist
            binding.tvTrackSpecBadge.text = "ONLINE"
            binding.tvTrackDuration.text = if (track.durationMs > 0L) {
                TimeFormatter.formatMs(track.durationMs)
            } else {
                ""
            }

            artJob?.cancel()
            val url = track.thumbnailUrl
            boundUrl = url
            val cache = albumArtCache
            val cached = if (cache != null) cache.peekRemoteArt(url, 144) else null
            if (cached != null) {
                binding.ivTrackArt.setImageBitmap(cached)
                binding.ivTrackArtPlaceholder.visibility = View.GONE
            } else {
                binding.ivTrackArt.setImageDrawable(null)
                binding.ivTrackArtPlaceholder.visibility = View.VISIBLE
                if (cache != null && url.isNotBlank()) {
                    artJob = artScope.launch {
                        val bmp = cache.loadRemoteArt(url, 144)
                        if (boundUrl == url) {
                            if (bmp != null) {
                                binding.ivTrackArt.setImageBitmap(bmp)
                                binding.ivTrackArtPlaceholder.visibility = View.GONE
                            } else {
                                binding.ivTrackArt.setImageDrawable(null)
                                binding.ivTrackArtPlaceholder.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }

            binding.root.setOnClickListener { onOnlineTrackClick?.invoke(track) }
            if (onOnlineTrackMoreClick != null) {
                binding.btnTrackMore.visibility = View.VISIBLE
                binding.btnTrackMore.setOnClickListener { view ->
                    onOnlineTrackMoreClick.invoke(track, view)
                }
                binding.root.setOnLongClickListener {
                    onOnlineTrackMoreClick.invoke(track, binding.btnTrackMore)
                    true
                }
            } else {
                binding.btnTrackMore.visibility = View.GONE
            }
        }

        fun release() {
            artJob?.cancel()
            artJob = null
            boundUrl = ""
            binding.ivTrackArt.setImageDrawable(null)
        }
    }

    inner class OnlineShelfItemViewHolder(
        private val binding: ItemTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private var artJob: Job? = null
        private var boundUrl: String = ""

        fun bind(item: OnlineShelfItem) {
            binding.tvTrackTitle.text = item.title
            binding.tvTrackSub.text = item.subtitle
            binding.tvTrackSpecBadge.text = when (item.type) {
                ShelfItemType.ALBUM -> "ALBUM"
                ShelfItemType.ARTIST -> "ARTIST"
                ShelfItemType.PLAYLIST -> "PLAYLIST"
                ShelfItemType.SONG -> "ONLINE"
            }
            binding.tvTrackDuration.text = ""
            binding.btnTrackMore.visibility = View.GONE

            artJob?.cancel()
            boundUrl = item.thumbnailUrl
            val cache = albumArtCache
            val cached = if (cache != null && item.thumbnailUrl.isNotBlank()) {
                cache.peekRemoteArt(item.thumbnailUrl, 144)
            } else null
            if (cached != null) {
                binding.ivTrackArt.setImageBitmap(cached)
                binding.ivTrackArtPlaceholder.visibility = View.GONE
            } else {
                binding.ivTrackArt.setImageDrawable(null)
                binding.ivTrackArtPlaceholder.visibility = View.VISIBLE
                val url = item.thumbnailUrl
                if (cache != null && url.isNotBlank()) {
                    artJob = artScope.launch {
                        val bmp = cache.loadRemoteArt(url, 144)
                        if (boundUrl == url) {
                            if (bmp != null) {
                                binding.ivTrackArt.setImageBitmap(bmp)
                                binding.ivTrackArtPlaceholder.visibility = View.GONE
                            } else {
                                binding.ivTrackArt.setImageDrawable(null)
                                binding.ivTrackArtPlaceholder.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }

            binding.root.setOnClickListener { onOnlineShelfItemClick?.invoke(item) }
            if (item.type == ShelfItemType.SONG && onOnlineShelfItemMore != null) {
                binding.btnTrackMore.visibility = View.VISIBLE
                binding.btnTrackMore.setOnClickListener { v -> onOnlineShelfItemMore.invoke(item, v) }
                binding.root.setOnLongClickListener {
                    onOnlineShelfItemMore.invoke(item, binding.btnTrackMore)
                    true
                }
            } else {
                binding.root.setOnLongClickListener(null)
            }
        }

        fun release() {
            artJob?.cancel()
            artJob = null
            boundUrl = ""
            binding.ivTrackArt.setImageDrawable(null)
        }
    }

    inner class OnlineSectionViewHolder(
        private val binding: ItemOnlineSectionBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(title: String) {
            binding.tvSectionTitle.text = title
        }
    }

    inner class OnlineLoginPromptViewHolder(
        private val binding: ItemOnlineLoginPromptBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind() {
            binding.btnLoginPrompt.setOnClickListener { onOnlineLoginClick?.invoke() }
        }
    }

    inner class OnlineShelfViewHolder(
        private val binding: ItemOnlineShelfBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private val mixAdapter = OnlineShelfAdapter(STYLE_MIX)
        private val wideAdapter = OnlineShelfAdapter(STYLE_WIDE)
        private val squareAdapter = OnlineShelfAdapter(STYLE_SQUARE)

        init {
            binding.rvShelf.setItemAnimator(null)
            binding.rvShelf.setRecycledViewPool(onlinePool)
        }

        fun bind(shelf: OnlineHomeShelf) {
            binding.tvShelfTitle.text = shelf.title
            val style = shelfStyle(shelf)
            val ctx = binding.root.context
            val lp = binding.rvShelf.layoutParams
            lp.height = if (style == STYLE_MIX) {
                dp(ctx, MIX_GRID_HEIGHT_DP)
            } else {
                ViewGroup.LayoutParams.WRAP_CONTENT
            }
            binding.rvShelf.layoutParams = lp
            binding.rvShelf.layoutManager = if (style == STYLE_MIX) {
                GridLayoutManager(ctx, MIX_ROWS, RecyclerView.HORIZONTAL, false)
            } else {
                LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
            }
            val target = when (style) {
                STYLE_MIX -> mixAdapter
                STYLE_WIDE -> wideAdapter
                else -> squareAdapter
            }
            if (binding.rvShelf.adapter !== target) binding.rvShelf.adapter = target
            target.submit(shelf.items)
        }

        private fun shelfStyle(shelf: OnlineHomeShelf): Int {
            val t = shelf.title.lowercase()
            val total = shelf.items.size.coerceAtLeast(1)
            val songs = shelf.items.count { it.type == ShelfItemType.SONG }
            val allSongs = songs == total
            val mixTitle = t.contains("mix") || t.contains("quick pick") || t.contains("campuran") ||
                t.contains("untukmu") || t.contains("for you")
            val wideTitle = t.contains("video") || t.contains("spotlight") || t.contains("featured") ||
                t.contains("highlight") || t.contains("unggulan") || t.contains("sorotan")
            return when {
                (mixTitle && songs * 2 >= total) || allSongs -> STYLE_MIX
                wideTitle -> STYLE_WIDE
                else -> STYLE_SQUARE
            }
        }
    }

    inner class OnlineHeaderViewHolder(
        private val binding: ItemOnlineHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private var artJob: Job? = null
        private var boundKey: String = ""

        fun bindAlbum(album: OnlineAlbumDetail) {
            val sub = listOf(album.artist, album.year).filter { it.isNotBlank() }.joinToString(" • ")
            bindCommon(
                key = "album|${album.browseId}",
                title = album.title,
                subtitle = sub,
                thumbUrl = album.thumbnailUrl,
                playLabel = "Putar Semua",
                tracks = album.tracks
            )
            val hasTracks = album.tracks.isNotEmpty()
            binding.btnHeaderPlayAll.visibility = if (hasTracks) View.VISIBLE else View.GONE
            binding.btnHeaderPlayAll.isEnabled = hasTracks
            binding.btnHeaderShuffle.visibility = if (hasTracks) View.VISIBLE else View.GONE
            binding.btnHeaderShuffle.isEnabled = hasTracks
        }

        fun bindArtist(artist: OnlineArtistDetail) {
            bindCommon(
                key = "artist|${artist.browseId}",
                title = artist.name,
                subtitle = artist.description,
                thumbUrl = artist.thumbnailUrl,
                playLabel = "Putar Top Songs",
                tracks = artist.topSongs
            )
            val hasSongs = artist.topSongs.isNotEmpty()
            binding.btnHeaderPlayAll.visibility = if (hasSongs) View.VISIBLE else View.GONE
            binding.btnHeaderPlayAll.isEnabled = hasSongs
            binding.btnHeaderShuffle.visibility = if (hasSongs) View.VISIBLE else View.GONE
            binding.btnHeaderShuffle.isEnabled = hasSongs
        }

        private fun bindCommon(
            key: String,
            title: String,
            subtitle: String,
            thumbUrl: String,
            playLabel: String,
            tracks: List<OnlineTrack>
        ) {
            binding.tvHeaderTitle.text = title
            binding.tvHeaderSub.text = subtitle
            binding.tvHeaderSub.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
            binding.btnHeaderPlayAll.text = playLabel
            binding.btnHeaderPlayAll.setOnClickListener { onOnlinePlayAll?.invoke(tracks) }
            binding.btnHeaderShuffle.setOnClickListener { onOnlineShuffle?.invoke(tracks) }

            artJob?.cancel()
            boundKey = key
            val cache = albumArtCache
            val cached = if (cache != null && thumbUrl.isNotBlank()) cache.peekRemoteArt(thumbUrl, 144) else null
            if (cached != null) {
                binding.ivHeaderArt.setImageBitmap(cached)
                binding.ivHeaderPlaceholder.visibility = View.GONE
            } else {
                binding.ivHeaderArt.setImageDrawable(null)
                binding.ivHeaderPlaceholder.visibility = View.VISIBLE
                if (cache != null && thumbUrl.isNotBlank()) {
                    artJob = artScope.launch {
                        val bmp = cache.loadRemoteArt(thumbUrl, 144)
                        if (boundKey == key) {
                            if (bmp != null) {
                                binding.ivHeaderArt.setImageBitmap(bmp)
                                binding.ivHeaderPlaceholder.visibility = View.GONE
                            } else {
                                binding.ivHeaderArt.setImageDrawable(null)
                                binding.ivHeaderPlaceholder.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }
        }

        fun release() {
            artJob?.cancel()
            artJob = null
            boundKey = ""
            binding.ivHeaderArt.setImageDrawable(null)
        }
    }

    private inner class RemoteArtBinder(
        private val target: ImageView,
        private val placeholder: View
    ) {
        private var job: Job? = null
        private var request: OnlineThumbnailLoader.Request? = null
        private var key: String? = null

        fun bind(url: String, maxSizePx: Int) {
            job?.cancel()
            request?.cancel()
            request = null
            key = url
            if (url.isBlank()) {
                target.setImageDrawable(null)
                placeholder.visibility = View.VISIBLE
                return
            }
            val loader = thumbnailLoader
            if (loader != null) {
                target.setImageDrawable(null)
                placeholder.visibility = View.VISIBLE
                var hitSync = false
                request = loader.load(url, maxSizePx) { bmp ->
                    if (key == url) {
                        if (bmp != null) {
                            target.setImageBitmap(bmp)
                            placeholder.visibility = View.GONE
                        } else {
                            target.setImageDrawable(null)
                            placeholder.visibility = View.VISIBLE
                        }
                    }
                }
                if (request == null) hitSync = true
                if (hitSync) return
                return
            }
            val cache = albumArtCache ?: run {
                target.setImageDrawable(null)
                placeholder.visibility = View.VISIBLE
                return
            }
            val cached = cache.peekRemoteArt(url, maxSizePx)
            if (cached != null) {
                target.setImageBitmap(cached)
                placeholder.visibility = View.GONE
                return
            }
            target.setImageDrawable(null)
            placeholder.visibility = View.VISIBLE
            job = artScope.launch {
                val bmp = cache.loadRemoteArt(url, maxSizePx)
                if (key == url) {
                    if (bmp != null) {
                        target.setImageBitmap(bmp)
                        placeholder.visibility = View.GONE
                    } else {
                        target.setImageDrawable(null)
                        placeholder.visibility = View.VISIBLE
                    }
                }
            }
        }

        fun release() {
            job?.cancel()
            job = null
            request?.cancel()
            request = null
            key = ""
            target.setImageDrawable(null)
        }
    }

    private inner class OnlineShelfAdapter(private val style: Int) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val items = mutableListOf<OnlineShelfItem>()

        fun submit(list: List<OnlineShelfItem>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (style) {
            STYLE_MIX -> TYPE_ONLINE_MIX_ITEM
            STYLE_WIDE -> TYPE_ONLINE_WIDE_ITEM
            else -> TYPE_ONLINE_SQUARE_ITEM
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_ONLINE_MIX_ITEM -> MixItemVH(ItemOnlineMixRowBinding.inflate(inflater, parent, false))
                TYPE_ONLINE_WIDE_ITEM -> WideCardVH(ItemOnlineWideCardBinding.inflate(inflater, parent, false))
                else -> SquareCardVH(ItemOnlineSquareCardBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = items[position]
            when (holder) {
                is MixItemVH -> holder.bind(item, position + 1)
                is WideCardVH -> holder.bind(item)
                is SquareCardVH -> holder.bind(item)
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            when (holder) {
                is MixItemVH -> holder.release()
                is WideCardVH -> holder.release()
                is SquareCardVH -> holder.release()
            }
            super.onViewRecycled(holder)
        }

        private fun bindActions(root: View, more: View?, item: OnlineShelfItem) {
            root.setOnClickListener { onOnlineShelfItemClick?.invoke(item) }
            val isSong = item.type == ShelfItemType.SONG
            val moreCb = onOnlineShelfItemMore
            if (more != null) {
                more.visibility = if (isSong && moreCb != null) View.VISIBLE else View.GONE
                more.setOnClickListener { v -> if (isSong) moreCb?.invoke(item, v) }
            }
            root.setOnLongClickListener {
                if (isSong && moreCb != null) {
                    moreCb.invoke(item, more ?: root)
                    true
                } else {
                    false
                }
            }
        }

        inner class MixItemVH(private val b: ItemOnlineMixRowBinding) : RecyclerView.ViewHolder(b.root) {
            private val art = RemoteArtBinder(b.ivMixArt, b.ivMixPlaceholder)

            fun bind(item: OnlineShelfItem, number: Int) {
                b.tvMixIndex.text = "• $number"
                b.tvMixTitle.text = item.title
                b.tvMixSub.text = item.subtitle
                art.bind(item.thumbnailUrl, OnlineThumbnailLoader.SMALL_SIZE)
                bindActions(b.root, b.btnMixMore, item)
            }

            fun release() = art.release()
        }

        inner class WideCardVH(private val b: ItemOnlineWideCardBinding) : RecyclerView.ViewHolder(b.root) {
            private val art = RemoteArtBinder(b.ivWideArt, b.ivWidePlaceholder)

            fun bind(item: OnlineShelfItem) {
                b.tvWideTitle.text = item.title
                b.tvWideSub.text = item.subtitle
                b.tvWideSub.visibility = if (item.subtitle.isBlank()) View.GONE else View.VISIBLE
                art.bind(item.thumbnailUrl, OnlineThumbnailLoader.CARD_SIZE)
                bindActions(b.root, b.btnWideMore, item)
            }

            fun release() = art.release()
        }

        inner class SquareCardVH(private val b: ItemOnlineSquareCardBinding) : RecyclerView.ViewHolder(b.root) {
            private val art = RemoteArtBinder(b.ivSquareArt, b.ivSquarePlaceholder)

            fun bind(item: OnlineShelfItem) {
                b.tvSquareTitle.text = item.title
                b.tvSquareSub.text = item.subtitle
                b.tvSquareSub.visibility = if (item.subtitle.isBlank()) View.GONE else View.VISIBLE
                art.bind(item.thumbnailUrl, OnlineThumbnailLoader.CARD_SIZE)
                bindActions(b.root, b.btnSquareMore, item)
            }

            fun release() = art.release()
        }
    }

    companion object {
        private const val TYPE_FOLDER = 0
        private const val TYPE_TRACK = 1
        private const val TYPE_PLAYLIST = 2
        private const val TYPE_ALBUM = 3
        private const val TYPE_ARTIST = 4
        private const val TYPE_ALBUM_CARD = 5
        private const val TYPE_CATEGORY = 6
        private const val TYPE_ONLINE = 7
        private const val TYPE_ONLINE_SHELF = 8
        private const val TYPE_ONLINE_HEADER = 9
        private const val TYPE_ONLINE_SECTION = 10
        private const val TYPE_ONLINE_ITEM = 11
        private const val TYPE_ONLINE_MIX_ITEM = 12
        private const val TYPE_ONLINE_WIDE_ITEM = 13
        private const val TYPE_ONLINE_SQUARE_ITEM = 14
        private const val TYPE_ONLINE_LOGIN_PROMPT = 15

        private const val STYLE_MIX = 0
        private const val STYLE_WIDE = 1
        private const val STYLE_SQUARE = 2
        private const val MIX_ROWS = 3
        private const val MIX_GRID_HEIGHT_DP = 192

        private val DiffCallback = object : DiffUtil.ItemCallback<BrowserRow>() {
            override fun areItemsTheSame(oldItem: BrowserRow, newItem: BrowserRow): Boolean {
                return when {
                    oldItem is BrowserRow.FolderRow && newItem is BrowserRow.FolderRow ->
                        oldItem.folder.path == newItem.folder.path
                    oldItem is BrowserRow.PlaylistRow && newItem is BrowserRow.PlaylistRow ->
                        oldItem.playlist.id == newItem.playlist.id
                    oldItem is BrowserRow.AlbumRow && newItem is BrowserRow.AlbumRow ->
                        oldItem.album.key == newItem.album.key && oldItem.album.isSingle == newItem.album.isSingle
                    oldItem is BrowserRow.AlbumCardRow && newItem is BrowserRow.AlbumCardRow ->
                        oldItem.album.key == newItem.album.key && oldItem.album.isSingle == newItem.album.isSingle
                    oldItem is BrowserRow.ArtistRow && newItem is BrowserRow.ArtistRow ->
                        oldItem.artist.key == newItem.artist.key
                    oldItem is BrowserRow.CategoryRow && newItem is BrowserRow.CategoryRow ->
                        oldItem.kind == newItem.kind
                    oldItem is BrowserRow.TrackRow && newItem is BrowserRow.TrackRow ->
                        oldItem.track.id == newItem.track.id
                    oldItem is BrowserRow.OnlineRow && newItem is BrowserRow.OnlineRow ->
                        oldItem.track.videoId == newItem.track.videoId
                    oldItem is BrowserRow.OnlineShelfItemRow && newItem is BrowserRow.OnlineShelfItemRow ->
                        oldItem.item.type == newItem.item.type &&
                            oldItem.item.browseId == newItem.item.browseId &&
                            oldItem.item.videoId == newItem.item.videoId
                    oldItem is BrowserRow.OnlineShelfRow && newItem is BrowserRow.OnlineShelfRow ->
                        oldItem.shelf.title == newItem.shelf.title
                    oldItem is BrowserRow.OnlineAlbumHeaderRow && newItem is BrowserRow.OnlineAlbumHeaderRow ->
                        oldItem.album.browseId == newItem.album.browseId
                    oldItem is BrowserRow.OnlineArtistHeaderRow && newItem is BrowserRow.OnlineArtistHeaderRow ->
                        oldItem.artist.browseId == newItem.artist.browseId
                    oldItem is BrowserRow.OnlineSectionRow && newItem is BrowserRow.OnlineSectionRow ->
                        oldItem.title == newItem.title
                    oldItem is BrowserRow.OnlineLoginPromptRow && newItem is BrowserRow.OnlineLoginPromptRow -> true
                    else -> false
                }
            }

            override fun areContentsTheSame(oldItem: BrowserRow, newItem: BrowserRow): Boolean {
                return oldItem == newItem
            }
        }
    }
}
