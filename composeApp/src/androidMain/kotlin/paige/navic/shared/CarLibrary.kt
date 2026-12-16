package paige.navic.shared

import android.os.Bundle
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import kotlinx.coroutines.flow.first
import navic.composeapp.generated.resources.Res
import navic.composeapp.generated.resources.title_albums
import navic.composeapp.generated.resources.title_artists
import navic.composeapp.generated.resources.title_library
import navic.composeapp.generated.resources.title_playlists
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import paige.navic.data.database.dao.AlbumDao
import paige.navic.data.database.dao.ArtistDao
import paige.navic.data.database.dao.PlaylistDao
import paige.navic.data.database.dao.SongDao
import paige.navic.data.database.entities.DownloadStatus
import paige.navic.data.database.mappers.toDomainModel
import paige.navic.domain.manager.ConnectivityManager
import paige.navic.domain.manager.DownloadManager
import paige.navic.domain.manager.PreferenceManager
import paige.navic.domain.manager.SessionManager
import paige.navic.domain.models.DomainAlbum
import paige.navic.domain.models.DomainArtist
import paige.navic.domain.models.DomainPlaylist
import paige.navic.domain.models.DomainSong
import paige.navic.domain.repositories.SearchRepository
import java.io.File

/**
 * What Android Auto browses: Home (recently played albums), Playlists, Albums and Artists, plus search and
 * "play X" by voice. Everything comes from the local library, so it works without signal too.
 *
 * Media ids: a tab is its name, a folder is "album|id" / "playlist|id" / "artist|id", a song in a folder is
 * "track|album|id|songId" (so picking it queues the whole folder from there) and a search hit is "song|id".
 */
class CarLibrary(
	private val albumDao: AlbumDao,
	private val artistDao: ArtistDao,
	private val playlistDao: PlaylistDao,
	private val songDao: SongDao,
	private val searchRepository: SearchRepository,
	private val downloadManager: DownloadManager,
	private val sessionManager: SessionManager,
	private val preferenceManager: PreferenceManager,
	private val connectivityManager: ConnectivityManager
) {
	private val tabs = listOf(
		HOME to Res.string.title_library,
		PLAYLISTS to Res.string.title_playlists,
		ALBUMS to Res.string.title_albums,
		ARTISTS to Res.string.title_artists
	)

	private var lastSearch: Pair<String, List<MediaItem>>? = null

	suspend fun root(): MediaItem = folder(ROOT, "Svirka")

	suspend fun children(parentId: String, page: Int, pageSize: Int): List<MediaItem> {
		val (kind, id) = parentId.split(SEP, limit = 2).let { it[0] to it.getOrNull(1) }
		val items = when (kind) {
			ROOT -> tabs.map { (id, title) -> tab(id, title) }
			// ponytail: loads every album (with its songs) to sort in memory; a DAO query when big libraries lag
			HOME -> albumDao.getAllAlbumsList().map { it.toDomainModel() }.let { albums ->
				albums.filter { it.lastPlayedAt != null }.sortedByDescending { it.lastPlayedAt }
					.ifEmpty { albums.sortedByDescending { it.createdAt } }
			}.take(50).map { it.toItem() }
			PLAYLISTS -> playlistDao.getAllPlaylistsByName().map { it.toDomainModel().toItem() }
			ALBUMS -> albumDao.getAllAlbumsList().map { it.toDomainModel().toItem() }
			ARTISTS -> artistDao.getArtistsAlphabeticalByName().map { it.toDomainModel().toItem() }
			ARTIST -> albumDao.getAlbumsByArtist(id!!).first().map { it.toDomainModel().toItem() }
			ALBUM, PLAYLIST -> songsOf(parentId).map { it.toItem(trackId(parentId, it.id)) }
			else -> emptyList()
		}
		// ponytail: Auto sometimes asks without paging; a huge list overflows the binder, so cap it
		val from = (page.toLong() * pageSize).coerceAtMost(items.size.toLong()).toInt()
		return items.drop(from).take(pageSize.coerceAtMost(MAX_ITEMS))
	}

	suspend fun item(mediaId: String): MediaItem? {
		val parts = mediaId.split(SEP)
		return when (parts[0]) {
			ROOT -> root()
			HOME, PLAYLISTS, ALBUMS, ARTISTS -> tabs.firstOrNull { it.first == parts[0] }?.let { tab(it.first, it.second) }
			ALBUM -> albumDao.getAlbumById(parts[1])?.toDomainModel()?.toItem()
			PLAYLIST -> playlistDao.getPlaylistById(parts[1])?.toDomainModel()?.toItem()
			ARTIST -> artistDao.getArtistById(parts[1])?.toDomainModel()?.toItem()
			TRACK, SONG -> songDao.getSongById(parts.last())?.toDomainModel()?.toItem(mediaId)
			else -> null
		}
	}

	suspend fun search(query: String): List<MediaItem> {
		lastSearch?.takeIf { it.first == query }?.let { return it.second }
		val results = searchRepository.search(query).mapNotNull {
			when (it) {
				is DomainSong -> it.toItem(SONG + SEP + it.id)
				is DomainAlbum -> it.toItem()
				is DomainArtist -> it.toItem()
				is DomainPlaylist -> it.toItem()
				else -> null
			}
		}.take(MAX_ITEMS)
		lastSearch = query to results
		return results
	}

	/**
	 * Turns what Auto picked into a playable queue and the index to start at: a song plays with the rest of its
	 * album or playlist, a folder plays from the top, and a voice request plays what a search finds (or a random mix
	 * for a bare "play music").
	 */
	suspend fun resolve(requested: List<MediaItem>, startIndex: Int): Pair<List<MediaItem>, Int> {
		lastSearch = null
		val downloaded = downloadedSongs()
		val query = requested.singleOrNull()?.requestMetadata?.searchQuery
		if (query != null) {
			val songs = if (query.isBlank()) {
				songDao.getRandomSongs(50).map { it.toDomainModel() }
			} else {
				searchRepository.search(query).let { hits ->
					hits.filterIsInstance<DomainSong>().ifEmpty {
						hits.firstOrNull { it is DomainAlbum || it is DomainPlaylist }
							?.let { songsOf(if (it is DomainAlbum) ALBUM + SEP + it.id else PLAYLIST + SEP + (it as DomainPlaylist).id) }
							.orEmpty()
					}
				}
			}
			return songs.map { it.toPlayable(downloaded) } to 0
		}

		val queue = mutableListOf<DomainSong>()
		var start = 0
		requested.forEachIndexed { i, item ->
			val parts = item.mediaId.split(SEP)
			if (i == startIndex.coerceAtLeast(0)) start = queue.size
			when (parts[0]) {
				TRACK -> {
					val songs = songsOf(parts[1] + SEP + parts[2])
					if (requested.size == 1) start = songs.indexOfFirst { it.id == parts[3] }.coerceAtLeast(0)
					queue += if (requested.size == 1) songs else songs.filter { it.id == parts[3] }
				}

				ALBUM, PLAYLIST -> queue += songsOf(item.mediaId)
				SONG -> songDao.getSongById(parts[1])?.let { queue += it.toDomainModel() }
				// a queue item the app made: its media id is the song id
				else -> songDao.getSongById(item.mediaId)?.let { queue += it.toDomainModel() }
			}
		}
		return queue.map { it.toPlayable(downloaded) } to start.coerceIn(0, (queue.size - 1).coerceAtLeast(0))
	}

	/**
	 * [item] after a full library sync: itself while this phone still has its song, else the same song under its new id
	 * (a Navidrome update can give songs new ids), found by title and artist (the same album first); null if there is none.
	 */
	suspend fun renewed(item: MediaItem): MediaItem? {
		if (songDao.getSongById(item.mediaId) != null) return item
		val meta = item.mediaMetadata
		val title = meta.title?.toString() ?: return null
		val sameSong = songDao.searchSongsList(title).filter { it.title == title && it.artistName == meta.artist?.toString() }
		val song = sameSong.firstOrNull { it.albumTitle == meta.albumTitle?.toString() } ?: sameSong.firstOrNull() ?: return null
		return song.toDomainModel().toPlayable(downloadedSongs())
	}

	// read from the database, not DownloadManager's map: right after Auto starts the app that may still be empty
	private suspend fun downloadedSongs(): Map<String, String> = downloadManager.allDownloads.first()
		.filter { it.status == DownloadStatus.DOWNLOADED }
		.mapNotNull { download -> download.filePath?.let { download.songId to it } }
		.toMap()

	private suspend fun songsOf(folderId: String): List<DomainSong> {
		val (kind, id) = folderId.split(SEP, limit = 2)
		return when (kind) {
			ALBUM -> albumDao.getAlbumById(id)?.toDomainModel()?.songs?.sortedWith(compareBy({ it.discNumber }, { it.trackNumber }))
			PLAYLIST -> playlistDao.getPlaylistById(id)?.toDomainModel()?.songs
			else -> null
		}.orEmpty()
	}

	/** The item the player plays: from this phone when downloaded, else streamed at the quality set for the network. */
	private fun DomainSong.toPlayable(downloaded: Map<String, String>): MediaItem = MediaItem.Builder()
		.setMediaId(id)
		.setUri(
			downloaded[id]?.let { File(it).toUri() }
				?: songStreamUri(id, sessionManager, preferenceManager, connectivityManager)
		)
		.setMediaMetadata(metadata(playable = true, browsable = false))
		.build()

	/** A song in a list: Auto plays it by its media id, through [resolve]. */
	private fun DomainSong.toItem(mediaId: String): MediaItem = MediaItem.Builder()
		.setMediaId(mediaId)
		.setMediaMetadata(metadata(playable = true, browsable = false))
		.build()

	private fun DomainSong.metadata(playable: Boolean, browsable: Boolean) = MediaMetadata.Builder()
		.setTitle(title)
		.setSubtitle(artistName)
		.setArtist(artistName)
		.setAlbumTitle(albumTitle)
		.setDurationMs(duration.inWholeMilliseconds)
		.setArtworkUri(cover(coverArtId))
		.setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
		.setIsPlayable(playable)
		.setIsBrowsable(browsable)
		.build()

	private fun DomainAlbum.toItem() = folder(
		ALBUM + SEP + id, name, artistName, cover(coverArtId), MediaMetadata.MEDIA_TYPE_ALBUM, playable = true
	)

	private fun DomainPlaylist.toItem() = folder(
		PLAYLIST + SEP + id, name, owner, cover(coverArtId), MediaMetadata.MEDIA_TYPE_PLAYLIST, playable = true
	)

	private fun DomainArtist.toItem() = folder(
		ARTIST + SEP + id, name, null, cover(coverArtId), MediaMetadata.MEDIA_TYPE_ARTIST
	)

	private suspend fun tab(id: String, title: StringResource) = folder(
		id, getString(title), extras = Bundle().apply {
			// albums and artists as a grid of covers, like the app; playlists and songs as lists
			putInt(
				MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
				if (id == PLAYLISTS) MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
				else MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
			)
		}
	)

	private fun folder(
		mediaId: String,
		title: String,
		subtitle: String? = null,
		artwork: android.net.Uri? = null,
		type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
		playable: Boolean = false,
		extras: Bundle? = null
	) = MediaItem.Builder()
		.setMediaId(mediaId)
		.setMediaMetadata(
			MediaMetadata.Builder()
				.setTitle(title)
				.setSubtitle(subtitle)
				.setArtist(subtitle)
				.setArtworkUri(artwork)
				.setMediaType(type)
				.setIsBrowsable(true)
				.setIsPlayable(playable)
				.setExtras(extras)
				.build()
		)
		.build()

	private fun cover(coverArtId: String?) = coverArtId?.let { sessionManager.getCoverArtUrl(it, 300).toUri() }

	private fun trackId(folderId: String, songId: String) = TRACK + SEP + folderId + SEP + songId

	companion object {
		const val ROOT = "root"
		const val HOME = "home"
		const val PLAYLISTS = "playlists"
		const val ALBUMS = "albums"
		const val ARTISTS = "artists"
		private const val ALBUM = "album"
		private const val PLAYLIST = "playlist"
		private const val ARTIST = "artist"
		private const val TRACK = "track"
		private const val SONG = "song"
		private const val SEP = "|"
		private const val MAX_ITEMS = 500
	}
}
