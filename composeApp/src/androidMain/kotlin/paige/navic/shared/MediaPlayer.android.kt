package paige.navic.shared

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.audiofx.Equalizer
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.compose.runtime.snapshotFlow
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.DefaultMediaItemConverter
import androidx.media3.cast.MediaItemConverter
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.SessionError
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import coil3.imageLoader
import com.google.android.gms.cast.MediaQueueItem
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import paige.navic.data.database.dao.AlbumDao
import paige.navic.data.database.mappers.toDomainModel
import paige.navic.domain.manager.AndroidScrobbleManager
import paige.navic.domain.manager.ConnectivityManager
import paige.navic.domain.manager.DownloadManager
import paige.navic.domain.manager.EqualiserManager
import paige.navic.domain.manager.PreferenceManager
import paige.navic.domain.manager.SessionManager
import paige.navic.domain.manager.SnackBarManager
import paige.navic.domain.manager.SyncManager
import paige.navic.domain.models.DomainAlbum
import paige.navic.domain.models.DomainExplicitStatus
import paige.navic.domain.models.DomainRadio
import paige.navic.domain.models.DomainSong
import paige.navic.domain.models.DomainSongCollection
import paige.navic.domain.models.settings.ReplayGainMode
import paige.navic.domain.repositories.PlayerStateRepository
import paige.navic.domain.repositories.SongRepository
import paige.navic.ui.core.PlayerUiState
import paige.navic.util.core.Logger
import paige.navic.util.core.ResourceProvider
import paige.navic.util.core.effectiveGain
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import coil3.PlatformContext as CoilPlatformContext
import dev.zt64.subsonic.api.model.SubsonicErrorCode
import dev.zt64.subsonic.api.model.SubsonicException
import kotlin.time.Duration.Companion.minutes

/**
 * Shuffle that keeps Play next working: songs inserted into the queue play right after the song
 * before them in the queue (the current one, for Play next), not at random spots like
 * DefaultShuffleOrder puts them. A fresh queue is shuffled as usual.
 * [shuffled] is the play order: queue indices.
 */
@OptIn(UnstableApi::class)
private class QueueShuffleOrder(private val shuffled: IntArray = IntArray(0)) : ShuffleOrder {
	private val positions = IntArray(shuffled.size).also { p -> shuffled.forEachIndexed { pos, i -> p[i] = pos } }

	override fun getLength() = shuffled.size
	override fun getNextIndex(index: Int) = shuffled.getOrElse(positions[index] + 1) { C.INDEX_UNSET }
	override fun getPreviousIndex(index: Int) = shuffled.getOrElse(positions[index] - 1) { C.INDEX_UNSET }
	override fun getLastIndex() = shuffled.lastOrNull() ?: C.INDEX_UNSET
	override fun getFirstIndex() = shuffled.firstOrNull() ?: C.INDEX_UNSET

	override fun cloneAndInsert(insertionIndex: Int, insertionCount: Int): ShuffleOrder {
		val added = (insertionIndex until insertionIndex + insertionCount).toList()
		if (shuffled.isEmpty()) return QueueShuffleOrder(added.shuffled().toIntArray())
		val shifted = shuffled.map { if (it >= insertionIndex) it + insertionCount else it }
		val at = if (insertionIndex == 0) 0 else positions[insertionIndex - 1] + 1
		return QueueShuffleOrder((shifted.take(at) + added + shifted.drop(at)).toIntArray())
	}

	override fun cloneAndRemove(indexFrom: Int, indexToExclusive: Int): ShuffleOrder {
		val count = indexToExclusive - indexFrom
		return QueueShuffleOrder(
			shuffled.filter { it < indexFrom || it >= indexToExclusive }
				.map { if (it >= indexToExclusive) it - count else it }
				.toIntArray()
		)
	}

	override fun cloneAndClear(): ShuffleOrder = QueueShuffleOrder()
}

/** The URL [id] streams from, at the quality set for the network the phone is on now. */
fun songStreamUri(
	id: String,
	sessionManager: SessionManager,
	preferenceManager: PreferenceManager,
	connectivityManager: ConnectivityManager
): Uri {
	val isCellular = connectivityManager.isCellular.value
	val bitrate = if (preferenceManager.isAdvancedTranscodingActive) {
		if (isCellular) preferenceManager.customMaxBitrateCellular else preferenceManager.customMaxBitrateWifi
	} else {
		if (isCellular) preferenceManager.streamingQualityCellular.bitrateAndroid else preferenceManager.streamingQualityWifi.bitrateAndroid
	}
	val container = if (preferenceManager.isAdvancedTranscodingActive) {
		if (isCellular) preferenceManager.customFormatCellular else preferenceManager.customFormatWifi
	} else {
		if (isCellular) preferenceManager.streamingQualityCellular.containerAndroid else preferenceManager.streamingQualityWifi.containerAndroid
	}
	return sessionManager.api.getStreamUrl(id, bitrate, container?.takeIf { it.isNotBlank() })
		.toUri()
		.buildUpon()
		.appendQueryParameter("estimateContentLength", "true")
		.build()
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService(), KoinComponent {
	private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

	private var mediaSession: MediaLibrarySession? = null
	private val serviceScope = MainScope()
	private var scrobbleManager: AndroidScrobbleManager? = null
	private val resourceProvider: ResourceProvider by inject()

	private val connectivityManager: ConnectivityManager by inject()

	private val syncManager: SyncManager by inject()
	private val sessionManager: SessionManager by inject()
	private val preferenceManager: PreferenceManager by inject()
	private val equaliserManager: EqualiserManager by inject()
	private val library = CarLibrary(
		get(), get(), get(), get(), get(), get(), sessionManager, preferenceManager, connectivityManager
	)

	private var equaliser: Equalizer? = null

	override fun onCreate() {
		super.onCreate()
		val loadControl = DefaultLoadControl.Builder()
			.setBufferDurationsMs(
				/* minBufferMs = */ 32_000,
				/* maxBufferMs = */ 64_000,
				/* bufferForPlaybackMs = */ 2_500,
				/* bufferForPlaybackAfterRebufferMs = */ 5_000
			)
			.setBackBuffer(10_000, true)
			.build()

		val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
			.build().apply {
				setSmallIcon(resourceProvider.icNavic)
			}

		val httpDataSourceFactory = DefaultHttpDataSource.Factory()
			.setDefaultRequestProperties(preferenceManager.customHeadersMap())
		val dataSourceFactory = DefaultDataSource.Factory(this, httpDataSourceFactory)
		val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)

		val exoPlayer = ExoPlayer.Builder(this)
			.setLoadControl(loadControl)
			.setMediaSourceFactory(mediaSourceFactory)
			.setHandleAudioBecomingNoisy(true)
			.setWakeMode(C.WAKE_MODE_NETWORK)
			.build()
			.apply {
				setAudioAttributes(
					AudioAttributes.Builder()
						.setUsage(C.USAGE_MEDIA)
						.setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
						.build(),
					true
				)
				setMediaNotificationProvider(notificationProvider)
				setShuffleOrder(QueueShuffleOrder())
				trackSelectionParameters =
					trackSelectionParameters.buildUpon().setAudioOffloadPreferences(
						TrackSelectionParameters.AudioOffloadPreferences
							.Builder()
							.setIsGaplessSupportRequired(preferenceManager.gaplessPlayback)
							.setAudioOffloadMode(
								if (preferenceManager.audioOffload) {
									TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
								} else {
									TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
								}
							)
							.build()
					).build()
			}

		// Plays here, or on a Chromecast / Google TV while a Cast session is on: the queue and position move over
		// both ways, and the MediaController (the app, the notification) drives whichever plays
		val player = CastPlayer.Builder(this)
			.setLocalPlayer(exoPlayer)
			.setRemotePlayer(RemoteCastPlayer.Builder(this).setMediaItemConverter(CastItemConverter()).build())
			.build()

		scrobbleManager =
			AndroidScrobbleManager(
				player,
				serviceScope,
				connectivityManager,
				syncManager,
				sessionManager,
				preferenceManager
			)

		val sessionIntent = applicationContext.packageManager
			.getLaunchIntentForPackage(applicationContext.packageName)
			?.apply {
				flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or
					Intent.FLAG_ACTIVITY_CLEAR_TOP
			}

		val sessionPendingIntent = PendingIntent.getActivity(
			this,
			0,
			sessionIntent,
			PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
		)

		mediaSession = MediaLibrarySession.Builder(this, player, LibraryCallback(player))
			.setSessionActivity(sessionPendingIntent)
			.setCustomLayout(makeButtons(player))
			.build()

		makeEqualiser(exoPlayer.audioSessionId)

		exoPlayer.addListener(object : Player.Listener {
			override fun onAudioSessionIdChanged(audioSessionId: Int) {
				makeEqualiser(exoPlayer.audioSessionId)
			}

			override fun onPlayerError(error: PlaybackException) {
				val item = exoPlayer.currentMediaItem ?: return
				val scheme = item.localConfiguration?.uri?.scheme
				if (scheme != "http" && scheme != "https" || item.mediaId.startsWith("radio_")) return
				serviceScope.launch { resyncIfSongIsGone(item.mediaId) }
			}
		})

		player.addListener(object : Player.Listener {
			override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
				mediaSession?.setCustomLayout(makeButtons(player))
			}

			override fun onRepeatModeChanged(repeatMode: Int) {
				mediaSession?.setCustomLayout(makeButtons(player))
			}
		})

		scope.launch(Dispatchers.Main) {
			equaliserManager.config.collect {
				updateEqualiser()
			}
		}
	}

	private var lastGoneSongSync = 0L

	/**
	 * A song that will not play and that the server does not know any more: the phone has an old song id (a
	 * Navidrome update can give songs new ids), so pull the whole library again. At most once in 10 minutes,
	 * so a queue full of old ids does not start a sync for each song.
	 */
	private suspend fun resyncIfSongIsGone(songId: String) {
		val gone = try {
			sessionManager.api.getSong(songId)
			false
		} catch (e: SubsonicException) {
			e.code == SubsonicErrorCode.DATA_NOT_FOUND
		} catch (e: Exception) {
			false
		}
		val now = System.currentTimeMillis()
		if (!gone || now - lastGoneSongSync < 10.minutes.inWholeMilliseconds) return
		lastGoneSongSync = now
		Logger.w("PlaybackService", "song $songId is not on the server, syncing the library again")
		if (syncManager.syncNow()) renewQueue()
	}

	/**
	 * After that sync the library on this phone is the server's, so the queue gets each song under its new id, and loses
	 * the songs the server no longer has. Then it plays on from where it stopped.
	 */
	private suspend fun renewQueue() {
		val player = mediaSession?.player ?: return
		var changed = false
		for (i in player.mediaItemCount - 1 downTo 0) {
			val item = player.getMediaItemAt(i)
			if (item.mediaId.startsWith("radio_")) continue
			val renewed = library.renewed(item)
			// the queue may have changed while the song was looked up
			if (i >= player.mediaItemCount || player.getMediaItemAt(i).mediaId != item.mediaId) continue
			when {
				renewed == null -> player.removeMediaItem(i)
				renewed !== item -> player.replaceMediaItem(i, renewed)
				else -> continue
			}
			changed = true
		}
		if (changed) {
			Logger.i("PlaybackService", "queue renewed after the sync")
			player.prepare()
		}
	}

	override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
		return mediaSession
	}

	// swiping the app away stops the music, but the session stays until nothing is bound: Android Auto may still be
	override fun onTaskRemoved(rootIntent: Intent?) {
		pauseAllPlayersAndStopSelf()
	}

	override fun onDestroy() {
		equaliser?.release()
		equaliser = null
		scrobbleManager?.release()
		serviceScope.cancel()
		stopForeground(STOP_FOREGROUND_REMOVE)
		mediaSession?.run {
			player.stop()
			player.release()
			release()
		}
		super.onDestroy()
		mediaSession = null
		stopSelf()
	}

	private inner class LibraryCallback(private val player: Player) : MediaLibrarySession.Callback {
		override fun onConnect(
			session: MediaSession,
			controller: MediaSession.ControllerInfo
		): MediaSession.ConnectionResult {
			val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
				.buildUpon()
				.add(SessionCommand(COMMAND_SHUFFLE, Bundle.EMPTY))
				.add(SessionCommand(COMMAND_REPEAT, Bundle.EMPTY))
				.build()

			return MediaSession.ConnectionResult.accept(
				sessionCommands,
				MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
			)
		}

		override fun onCustomCommand(
			session: MediaSession,
			controller: MediaSession.ControllerInfo,
			customCommand: SessionCommand,
			args: Bundle
		): ListenableFuture<SessionResult> {
			when (customCommand.customAction) {
				COMMAND_SHUFFLE -> {
					player.shuffleModeEnabled = !player.shuffleModeEnabled
				}

				COMMAND_REPEAT -> {
					player.repeatMode = when (player.repeatMode) {
						Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
						Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
						else -> Player.REPEAT_MODE_OFF
					}
				}
			}

			return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
		}

		override fun onGetLibraryRoot(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			params: LibraryParams?
		): ListenableFuture<LibraryResult<MediaItem>> = future {
			// tells Auto to show its search button
			val extras = Bundle().apply { putBoolean("android.media.browse.SEARCH_SUPPORTED", true) }
			LibraryResult.ofItem(library.root(), LibraryParams.Builder().setExtras(extras).build())
		}

		override fun onGetChildren(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			parentId: String,
			page: Int,
			pageSize: Int,
			params: LibraryParams?
		): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
			LibraryResult.ofItemList(library.children(parentId, page, pageSize), params)
		}

		override fun onGetItem(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			mediaId: String
		): ListenableFuture<LibraryResult<MediaItem>> = future {
			library.item(mediaId)?.let { LibraryResult.ofItem(it, null) }
				?: LibraryResult.ofError<MediaItem>(SessionError.ERROR_BAD_VALUE)
		}

		override fun onSearch(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			query: String,
			params: LibraryParams?
		): ListenableFuture<LibraryResult<Void>> = future {
			val count = library.search(query).size
			withContext(Dispatchers.Main) { session.notifySearchResultChanged(browser, query, count, params) }
			LibraryResult.ofVoid()
		}

		override fun onGetSearchResult(
			session: MediaLibrarySession,
			browser: MediaSession.ControllerInfo,
			query: String,
			page: Int,
			pageSize: Int,
			params: LibraryParams?
		): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
			val from = (page.toLong() * pageSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
			LibraryResult.ofItemList(library.search(query).drop(from).take(pageSize), params)
		}

		// the app sends ready-to-play items (they have a URI); Auto sends only ids, which the library turns into a queue
		override fun onSetMediaItems(
			mediaSession: MediaSession,
			controller: MediaSession.ControllerInfo,
			mediaItems: MutableList<MediaItem>,
			startIndex: Int,
			startPositionMs: Long
		): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
			if (mediaItems.all { it.localConfiguration != null }) {
				return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
			}
			return future {
				val (items, index) = library.resolve(mediaItems, startIndex)
				check(items.isNotEmpty()) { "nothing to play for ${mediaItems.map { it.mediaId }}" }
				MediaSession.MediaItemsWithStartPosition(items, index, C.TIME_UNSET)
			}
		}

		override fun onAddMediaItems(
			mediaSession: MediaSession,
			controller: MediaSession.ControllerInfo,
			mediaItems: MutableList<MediaItem>
		): ListenableFuture<MutableList<MediaItem>> {
			if (mediaItems.all { it.localConfiguration != null }) {
				return super.onAddMediaItems(mediaSession, controller, mediaItems)
			}
			return future { library.resolve(mediaItems, 0).first.toMutableList() }
		}
	}

	/** Runs [block] off the main thread and hands Media3 its result. */
	private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
		val result = SettableFuture.create<T>()
		scope.launch {
			try {
				result.set(block())
			} catch (e: Exception) {
				Logger.e("PlaybackService", "library request failed", e)
				result.setException(e)
			}
		}
		return result
	}

	/**
	 * What the TV gets for a song: a downloaded one plays from this phone's storage, which the TV can't reach, so it
	 * streams from the server instead (original quality: the TV is on Wi-Fi).
	 */
	private inner class CastItemConverter : MediaItemConverter {
		private val default = DefaultMediaItemConverter()

		override fun toMediaQueueItem(mediaItem: MediaItem): MediaQueueItem {
			val local = mediaItem.localConfiguration
			val builder = mediaItem.buildUpon()
				// the receiver only needs to know it's audio; it plays the file by what it is
				.setMimeType(local?.mimeType ?: MimeTypes.AUDIO_MPEG)
			if (local?.uri?.scheme == "file") builder.setUri(sessionManager.api.getStreamUrl(mediaItem.mediaId, 0, null))
			return default.toMediaQueueItem(builder.build())
		}

		override fun toMediaItem(mediaQueueItem: MediaQueueItem): MediaItem = default.toMediaItem(mediaQueueItem)
	}

	private fun makeEqualiser(sessionId: Int) {
		equaliser?.release()
		try {
			val equaliser = Equalizer(0, sessionId)

			this.equaliser = equaliser

			val bandLowerRange = equaliser.bandLevelRange.firstOrNull()?.toFloat() ?: -1500f
			val bandUpperRange = equaliser.bandLevelRange.lastOrNull()?.toFloat() ?: 1500f
			val bandCount = equaliser.numberOfBands.toInt()

			scope.launch {
				equaliserManager.setConfig(
					equaliserManager.config.value.copy(
						bandLowerRange = bandLowerRange,
						bandUpperRange = bandUpperRange,
						bandCount = bandCount
					)
				)
			}

			updateEqualiser()
		} catch (ex: Exception) {
			Logger.e("PlaybackService", "error while configuring eq", ex)
		}
	}

	private fun updateEqualiser() {
		val equaliser = equaliser ?: return
		val config = equaliserManager.config.value
		try {
			// a flat EQ stays off: an enabled effect on the session silences
			// Bluetooth output on some phones
			equaliser.enabled = config.bandLevels.values.any { it != 0f }
			// reset all band levels first in case an item in
			// config.bandLevels was removed (e.g. user presses
			// reset in the equaliser settings)
			repeat(equaliser.numberOfBands.toInt()) { band ->
				equaliser.setBandLevel(band.toShort(), 0)
			}
			config.bandLevels.forEach { (band, level) ->
				equaliser.setBandLevel(band.toShort(), level.toInt().toShort())
			}
		} catch (ex: Exception) {
			Logger.e("PlaybackService", "error while setting eq band levels", ex)
		}
	}

	companion object {
		const val COMMAND_SHUFFLE = "COMMAND_SHUFFLE"
		const val COMMAND_REPEAT = "COMMAND_REPEAT"

		fun makeShuffleButton(enabled: Boolean): CommandButton {
			val icon = if (enabled) {
				CommandButton.ICON_SHUFFLE_ON
			} else {
				CommandButton.ICON_SHUFFLE_OFF
			}
			return CommandButton.Builder(icon)
				.setDisplayName("Shuffle")
				.setSessionCommand(SessionCommand(COMMAND_SHUFFLE, Bundle.EMPTY))
				.build()
		}

		fun makeRepeatButton(mode: Int): CommandButton {
			val icon = when (mode) {
				Player.REPEAT_MODE_OFF -> CommandButton.ICON_REPEAT_OFF
				Player.REPEAT_MODE_ALL -> CommandButton.ICON_REPEAT_ALL
				else -> CommandButton.ICON_REPEAT_ONE
			}
			return CommandButton.Builder(icon)
				.setDisplayName("Repeat")
				.setSessionCommand(SessionCommand(COMMAND_REPEAT, Bundle.EMPTY))
				.build()
		}

		fun makeButtons(player: Player) = listOf(
			makeShuffleButton(player.shuffleModeEnabled),
			makeRepeatButton(player.repeatMode)
		)

		fun newSessionToken(context: Context): SessionToken {
			return SessionToken(context, ComponentName(context, PlaybackService::class.java))
		}
	}
}

class AndroidMediaPlayerViewModel(
	stateRepository: PlayerStateRepository,
	songRepository: SongRepository,
	downloadManager: DownloadManager,
	connectivityManager: ConnectivityManager,
	preferenceManager: PreferenceManager,
	private val application: Application,
	private val albumDao: AlbumDao,
	private val platformContext: CoilPlatformContext,
	private val sessionManager: SessionManager,
	private val snackBarManager: SnackBarManager
) : MediaPlayerViewModel(
	stateRepository = stateRepository,
	songRepository = songRepository,
	connectivityManager = connectivityManager,
	downloadManager = downloadManager,
	preferenceManager = preferenceManager
) {
	private var controller: MediaController? = null
	private var controllerFuture: ListenableFuture<MediaController>? = null

	private var loadingCollectionId: String? = null

	private var pendingSyncState: PlayerUiState? = null

	init {
		connectToService()
	}

	private fun connectToService() {
		viewModelScope.launch {
			val sessionToken = PlaybackService.newSessionToken(application)
			controllerFuture = MediaController.Builder(application, sessionToken).buildAsync()
			controllerFuture?.addListener({
				controller = controllerFuture?.get()
				setupController()
			}, MoreExecutors.directExecutor())
		}
	}

	private fun getStreamUrl(id: String): Uri =
		songStreamUri(id, sessionManager, preferenceManager, connectivityManager)

	private fun setupController() {
		viewModelScope.launch {
			controller?.apply {
				addListener(object : Player.Listener {
					override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
						trace("now playing: ${mediaItem?.mediaMetadata?.title} (reason $reason)")
						val song = _uiState.value.queue.getOrNull(controller?.currentMediaItemIndex ?: -1)
						if (song != null && song == autoFilled) report("random-song-started")
						updatePlaybackState()
						skipUnavailableSong()
						checkAndAutoFillQueue()
					}

					override fun onIsPlayingChanged(isPlaying: Boolean) {
						if (isPlaying) startProgressLoop()
						val intent =
							Intent("${application.packageName}.NOW_PLAYING_UPDATED").apply {
								setPackage(application.packageName)
								putExtra("isPlaying", isPlaying)
								putExtra(
									"title",
									_uiState.value.currentSong?.title ?: "Unknown song"
								)
								putExtra(
									"artist",
									_uiState.value.currentSong?.artistName ?: "Unknown artist"
								)
								putExtra(
									"artUrl",
									_uiState.value.currentSong?.coverArtId?.let {
										sessionManager.getCoverArtUrl(it)
									})
							}

						application.sendBroadcast(intent)
						updatePlaybackState()
					}

					override fun onPlaybackStateChanged(playbackState: Int) {
						_uiState.update { it.copy(isLoading = playbackState == Player.STATE_BUFFERING) }
						updatePlaybackState()
						// the last song finished on its own (a cleared queue has no items; a replaced one was sought away from ENDED)
						val player = controller ?: return
						if (playbackState == Player.STATE_ENDED) trace("ended (${player.mediaItemCount} in the queue)")
						if (player.playbackState == Player.STATE_ENDED && player.mediaItemCount > 0) playRandomSong()
					}

					override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
						_uiState.update { it.copy(isShuffleEnabled = shuffleModeEnabled) }
					}

					override fun onRepeatModeChanged(repeatMode: Int) {
						_uiState.update { it.copy(repeatMode = repeatMode) }
					}

					override fun onTracksChanged(tracks: Tracks) {
						updatePlaybackProperties(tracks)
					}

					override fun onTimelineChanged(timeline: Timeline, reason: Int) {
						updatePlaybackState()
						adoptPlayerQueue()
					}
				})
				updatePlaybackState()
				adoptPlayerQueue()
				updatePlaybackProperties(currentTracks)

				downloadManager.allDownloads.first()
				pendingSyncState?.let { state ->
					syncPlayerWithState(state)
					pendingSyncState = null
				}
				checkAndAutoFillQueue()

				combine(
					downloadManager.downloadedSongs,
					connectivityManager.isCellular,
					snapshotFlow { preferenceManager.streamingQualityWifi },
					snapshotFlow { preferenceManager.streamingQualityCellular },
					snapshotFlow { preferenceManager.isAdvancedTranscodingActive },
					snapshotFlow { preferenceManager.customMaxBitrateWifi },
					snapshotFlow { preferenceManager.customMaxBitrateCellular },
					snapshotFlow { preferenceManager.customFormatWifi },
					snapshotFlow { preferenceManager.customFormatCellular },
					sessionManager.apiChanges
				) { it }.collectLatest { args ->
					@Suppress("UNCHECKED_CAST")
					val downloadedMap = args[0] as Map<String, String>
					val player = controller ?: return@collectLatest
					val currentIndex = player.currentMediaItemIndex

					for (i in 0 until player.mediaItemCount) {
						if (i == currentIndex) continue

						val item = player.getMediaItemAt(i)
						val id = item.mediaId
						val localPath = downloadedMap[id]

						val isCurrentlyLocal = item.localConfiguration?.uri?.scheme == "file"

						val newItem = if (localPath != null) {
							if (!isCurrentlyLocal) {
								item.buildUpon()
									.setUri(File(localPath).toUri())
									.build()
							} else null
						} else {
							val newUri = getStreamUrl(id)
							if (isCurrentlyLocal || item.localConfiguration?.uri != newUri) {
								item.buildUpon()
									.setUri(newUri)
									.build()
							} else null
						}

						if (newItem != null) {
							player.replaceMediaItem(i, newItem)
						}
					}
				}
			}
		}
	}

	/**
	 * strategically skip around in the queue until the
	 * current song is available while avoiding infinite
	 * loops
	 *
	 * this **INTENTIONALLY** does not check for if the song
	 * is not downloaded and if the device is offline
	 *
	 * this used to check for that but because there have
	 * been cases where the device is falsely identified
	 * as being offline that's no longer the case, so we
	 * just try to play the song anyway
	 */
	private fun skipUnavailableSong() {
		val currentSong = _uiState.value.currentSong ?: return
		if (!isExplicit(currentSong)) return
		Logger.i("MediaPlayer", "trying to skip unavailable song")
		val queue = _uiState.value.queue
		val currentIdx = queue.indexOf(currentSong)

		// look for the next available song, wrapping around, but stop before
		// we loop back past our own starting point
		val nextAvailableIdx = (1..queue.size)
			.map { offset -> (currentIdx + offset) % queue.size }
			.firstOrNull { index -> !isExplicit(queue[index]) }

		if (nextAvailableIdx == null) {
			Logger.i(
				"MediaPlayer",
				"pausing because this song is unavailable and there isn't anything to skip to"
			)
			controller?.pause()
			return
		}

		if (nextAvailableIdx <= currentIdx) {
			Logger.i(
				"MediaPlayer",
				"skipping and pausing because the last song in the queue was unavailable"
			)
			controller?.seekTo(nextAvailableIdx, 0L)
			controller?.pause()
		} else {
			// just skip to the next song
			controller?.seekTo(nextAvailableIdx, 0L)
		}
	}

	/**
	 * Takes over a queue someone else gave the player (Android Auto, or the car while the app was closed), so the app
	 * shows and saves what actually plays. Songs this phone doesn't know (a radio, a Jam host's song) leave it as is.
	 */
	private fun adoptPlayerQueue() {
		val player = controller ?: return
		val ids = List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
		if (ids.isEmpty()) return
		viewModelScope.launch {
			// runs after the app's own queue edit has updated the state too, so only a foreign queue goes on
			if (ids == _uiState.value.queue.map { it.id }) return@launch
			val songs = songRepository.getSongsByIds(ids)
			val current = controller ?: return@launch
			// the queue may have moved on while the songs loaded
			if (songs.size != ids.size || List(current.mediaItemCount) { current.getMediaItemAt(it).mediaId } != ids) return@launch
			trace("adopted a queue of ${ids.size} from another controller")
			_uiState.update { it.copy(queue = songs) }
			updatePlaybackState()
		}
	}

	private fun refreshCurrentCollection(albumId: String) {
		if (loadingCollectionId == albumId) return
		loadingCollectionId = albumId

		viewModelScope.launch {
			runCatching {
				val album = albumDao.getAlbumById(albumId)

				_uiState.update { it.copy(currentCollection = album?.toDomainModel()) }
			}.onFailure {
				loadingCollectionId = null
			}
		}
	}

	private fun updatePlaybackState() {
		val controller = controller ?: return
		val index = controller.currentMediaItemIndex
		if (index == C.INDEX_UNSET) return

		val currentSong = _uiState.value.queue.getOrNull(index)

		val derivedCollection = currentSong?.let { song ->
			val stateCollection = _uiState.value.currentCollection

			if (stateCollection?.id == song.albumId.toString()) {
				stateCollection
			} else {
				refreshCurrentCollection(song.albumId.toString())
				null
			}
		}

		_uiState.update { state ->
			state.copy(
				currentIndex = index,
				currentSong = currentSong,
				currentCollection = derivedCollection ?: state.currentCollection,
				isPaused = !controller.playWhenReady,
				isShuffleEnabled = controller.shuffleModeEnabled,
				repeatMode = controller.repeatMode
			)
		}
		applyReplayGain()
		updateProgress()
	}

	private fun applyReplayGain() {
		if (preferenceManager.replayGainMode != ReplayGainMode.Off) {
			(_uiState.value.currentSong)?.replayGain?.let { replayGain ->
				controller?.volume = replayGain.effectiveGain(preferenceManager.replayGainMode)
			}
		} else {
			controller?.volume = 1f
		}
	}

	override fun syncPlayerWithState(state: PlayerUiState) {
		viewModelScope.launch {
			val player = controller

			if (player == null) {
				pendingSyncState = state
				return@launch
			}

			if (state.queue.isEmpty() || player.mediaItemCount > 0) {
				updatePlaybackState()
				adoptPlayerQueue()
				return@launch
			}

			val mediaItems = withContext(Dispatchers.Default) {
				state.queue.map { it.toMediaItem() }
			}

			player.setMediaItems(mediaItems)

			player.shuffleModeEnabled = state.isShuffleEnabled
			player.repeatMode = state.repeatMode
			player.playbackParameters = PlaybackParameters(state.playbackSpeed)

			val index = if (state.currentIndex in mediaItems.indices) state.currentIndex else 0

			val songDurationMs = state.queue.getOrNull(index)?.duration?.inWholeMilliseconds ?: 0L

			val position = if (songDurationMs > 0) {
				(state.progress * songDurationMs).toLong()
			} else {
				0L
			}

			player.seekTo(index, position)
			player.prepare()
			if (!state.isPaused) {
				player.play()
			}
		}
	}

	private fun startProgressLoop() {
		viewModelScope.launch {
			while (controller?.isPlaying == true) {
				val player = controller ?: break
				val duration = player.duration
				if (duration > 0) {
					val progress =
						(player.currentPosition.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
					_uiState.update { it.copy(progress = progress) }
				}
				delay(200.milliseconds)
			}
		}
	}

	private fun updateProgress() {
		controller?.let { player ->
			val duration = player.duration
			if (duration > 0) {
				val pos = player.currentPosition
				val progress = (pos.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
				_uiState.update { it.copy(progress = progress) }
			}
		}
	}

	@OptIn(UnstableApi::class)
	private fun updatePlaybackProperties(tracks: Tracks) {
		val audioGroup =
			tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
		if (audioGroup != null) {
			for (i in 0 until audioGroup.length) {
				if (audioGroup.isTrackSelected(i)) {
					val format = audioGroup.getTrackFormat(i)
					Logger.i("MediaPlayer", "Active Track Format: $format")
					_uiState.update { state ->
						state.copy(
							playbackBitrate = format.bitrate.takeIf { it > 0 },
							playbackSampleRate = format.sampleRate.takeIf { it > 0 },
							playbackMimeType = format.sampleMimeType
						)
					}
					break
				}
			}
		}
	}

	override fun addToQueueSingle(song: DomainSong, notify: Boolean) = addToQueue(listOf(song), notify)

	override fun addToQueue(collection: DomainSongCollection, notify: Boolean) {
		addToQueue(
			if (collection is DomainAlbum) collection.songs.sortedWith(
				compareBy(
					{ it.discNumber },
					{ it.trackNumber }
				)
			) else collection.songs,
			notify
		)
	}

	override fun addToQueue(songs: List<DomainSong>, notify: Boolean) {
		if (addToJam(songs)) return
		viewModelScope.launch {
			val items = songs.map { it.toMediaItem() }
			val at = queueEnd()
			trace("add to queue: ${titles(songs)} at $at (now ${controller?.currentMediaItemIndex} of ${controller?.mediaItemCount}, ui ${_uiState.value.queue.size})")
			controller?.addMediaItems(at, items)
			_uiState.update { state ->
				val newQueue = state.queue.take(at) + songs + state.queue.drop(at)
				state.copy(
					queue = newQueue,
					currentIndex = if (state.currentIndex == -1) 0 else state.currentIndex,
					currentSong = if (state.currentIndex == -1) songs.firstOrNull() else state.currentSong
				)
			}
			if (notify) snackBarManager.notifyAddedToQueue()
		}
	}

	/**
	 * Where Add to queue puts songs: after the last one to play, in shuffle order too (QueueShuffleOrder plays them
	 * after the song before them, so appending could land them among songs already played), but before an
	 * auto-filled random song that hasn't started, so the user's songs play first.
	 */
	private fun queueEnd(): Int {
		val player = controller ?: return _uiState.value.queue.size
		val timeline = player.currentTimeline
		if (timeline.isEmpty) return 0
		val shuffle = player.shuffleModeEnabled
		var last = timeline.getLastWindowIndex(shuffle)
		if (last != player.currentMediaItemIndex && autoFilled != null && _uiState.value.queue.getOrNull(last) == autoFilled)
			last = timeline.getPreviousWindowIndex(last, Player.REPEAT_MODE_OFF, shuffle)
		return last + 1
	}

	override fun hasNextSong() = controller?.hasNextMediaItem() ?: super.hasNextSong()

	/** Adds what the MediaController plays (its order can differ from the queue list's) to the snapshot. */
	override fun snapshot(): Map<String, String> {
		val player = controller ?: return super.snapshot() + ("controller" to "none")
		val timeline = player.currentTimeline
		val order = buildList {
			var i = timeline.getFirstWindowIndex(player.shuffleModeEnabled)
			while (i != C.INDEX_UNSET && size < 200) {
				val title = player.getMediaItemAt(i).mediaMetadata.title
				add(if (i == player.currentMediaItemIndex) "> $title" else "$title")
				i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
			}
		}
		return super.snapshot() + mapOf(
			"player" to "${player.currentMediaItemIndex} of ${player.mediaItemCount}, playing ${player.isPlaying}, state ${player.playbackState}",
			"playOrder" to order.joinToString(" | ").take(3000),
		)
	}

	override fun removeFromQueue(index: Int) {
		trace("remove ${_uiState.value.queue.getOrNull(index)?.title} at $index")
		jam?.let { jam ->
			_uiState.value.queue.getOrNull(index)?.let { jam.jamSong("remove", it.id) } // the Jam's queue loses it
			return
		}
		viewModelScope.launch {
			if (index !in _uiState.value.queue.indices) return@launch // two quick removes from the PC
			controller?.removeMediaItem(index)
			_uiState.update { state ->
				if (index !in state.queue.indices) return@update state
				val newQueue = state.queue.toMutableList().apply { removeAt(index) }
				val newIndex = when {
					index < state.currentIndex -> state.currentIndex - 1
					index == state.currentIndex -> if (newQueue.isEmpty()) -1 else state.currentIndex.coerceAtMost(
						newQueue.size - 1
					)

					else -> state.currentIndex
				}
				state.copy(
					queue = newQueue,
					currentIndex = newIndex,
					currentSong = if (newIndex == -1) null else newQueue[newIndex]
				)
			}
		}
	}

	override fun moveQueueItem(fromIndex: Int, toIndex: Int) {
		trace("move $fromIndex to $toIndex")
		if (jam != null) return // the Jam's order stays
		viewModelScope.launch {
			val rows = _uiState.value.queue.indices
			if (fromIndex !in rows || toIndex !in rows) return@launch
			controller?.moveMediaItem(fromIndex, toIndex)
			_uiState.update { state ->
				if (fromIndex !in state.queue.indices || toIndex !in state.queue.indices) return@update state
				val newQueue = state.queue.toMutableList().apply {
					val item = removeAt(fromIndex)
					add(toIndex, item)
				}
				val newIndex = when (state.currentIndex) {
					fromIndex -> toIndex
					in (fromIndex + 1)..toIndex -> state.currentIndex - 1
					in toIndex until fromIndex -> state.currentIndex + 1
					else -> state.currentIndex
				}
				state.copy(
					queue = newQueue,
					currentIndex = newIndex,
					currentSong = if (newIndex == -1) null else newQueue[newIndex]
				)
			}
		}
	}

	override fun clearQueue() {
		trace("clear queue")
		if (jam != null) return
		viewModelScope.launch {
			_uiState.update {
				it.copy(
					queue = emptyList(),
					currentSong = null,
					currentIndex = -1,
					progress = 0f
				)
			}
			controller?.clearMediaItems()
		}
	}

	override fun playAt(index: Int) {
		trace("play at $index")
		jam?.let { jam ->
			// in a Jam: the Jam skips there (swiping the artwork to the neighbouring song, or a tap in the queue)
			when (index - _uiState.value.currentIndex) {
				1 -> toJam("next")
				-1 -> toJam("prev")
				else -> _uiState.value.queue.getOrNull(index)?.let { jam.jamSong("skipTo", it.id) }
			}
			return
		}
		viewModelScope.launch {
			controller?.let { player ->
				if (index in 0 until player.mediaItemCount) {
					player.seekTo(index, 0L)
					player.play()
				}
			}
		}
	}

	override fun playFrom(songs: List<DomainSong>, index: Int, positionMs: Long) {
		clearQueue()
		addToQueue(songs, notify = false)
		viewModelScope.launch {
			controller?.let { player ->
				if (index in 0 until player.mediaItemCount) {
					player.seekTo(index, positionMs)
					player.play()
				}
			}
		}
	}

	override fun replaceQueue(songs: List<DomainSong>, index: Int) {
		trace("replace queue: ${songs.size} songs at $index")
		val player = controller ?: return
		val current = player.currentMediaItemIndex
		if (current == C.INDEX_UNSET || index !in songs.indices) return
		player.removeMediaItems(current + 1, player.mediaItemCount)
		player.removeMediaItems(0, current)
		player.addMediaItems(songs.drop(index + 1).map { it.toMediaItem() })
		player.addMediaItems(0, songs.take(index).map { it.toMediaItem() })
		_uiState.update { it.copy(queue = songs, currentIndex = index, currentSong = songs[index]) }
	}

	override val volume: Float? get() = controller?.volume

	override fun setVolume(value: Float) {
		controller?.volume = value.coerceIn(0f, 1f)
	}

	override fun playNextSingle(song: DomainSong) {
		trace("play next: ${song.title}")
		if (addToJam(listOf(song), next = true)) return
		viewModelScope.launch {
			controller?.addMediaItem(
				_uiState.value.currentIndex + 1,
				withContext(Dispatchers.Default) { song.toMediaItem() }
			)
			_uiState.update { state ->
				val newQueue =
					if (state.queue.isEmpty())
						state.queue + song
					else
						state.queue.slice(0..state.currentIndex) + song + state.queue.slice(state.currentIndex + 1..<state.queue.size)
				state.copy(
					queue = newQueue,
					currentIndex = if (state.currentIndex == -1) 0 else state.currentIndex,
					currentSong = if (state.currentIndex == -1) song else state.currentSong
				)
			}
			snackBarManager.notifyPlayNext()
		}
	}

	override fun playNext(collection: DomainSongCollection) = playNext(
		if (collection is DomainAlbum) collection.songs.sortedWith(
			compareBy(
				{ it.discNumber },
				{ it.trackNumber }
			)) else collection.songs
	)

	override fun playNext(songs: List<DomainSong>, notify: Boolean) {
		trace("play next: ${titles(songs)}")
		if (addToJam(songs, next = true)) return
		viewModelScope.launch {
			val items = withContext(Dispatchers.Default) { songs.map { it.toMediaItem() } }
			controller?.addMediaItems(_uiState.value.currentIndex + 1, items)
			_uiState.update { state ->
				val newQueue =
					if (state.queue.isEmpty())
						state.queue + songs
					else
						state.queue.slice(0..state.currentIndex) + songs + state.queue.slice(
							state.currentIndex + 1..<state.queue.size
						)
				state.copy(
					queue = newQueue,
					currentIndex = if (state.currentIndex == -1) 0 else state.currentIndex,
					currentSong = if (state.currentIndex == -1) songs.firstOrNull() else state.currentSong
				)
			}
			if (notify) snackBarManager.notifyPlayNext()
		}
	}

	override fun playRadio(radio: DomainRadio) {
		if (jam != null) return
		viewModelScope.launch {
			val radioId = "radio_${radio.name.hashCode()}"

			val dummyRadioSong = DomainSong(
				id = radioId,
				title = radio.name,
				artistName = "Live Radio",
				albumId = "radio_album",
				albumTitle = "Live Stream",
				duration = Duration.ZERO,
				trackNumber = 1,
				coverArtId = null,
				artistId = "",
				parentId = "",
				comment = null,
				discNumber = null,
				isrc = emptyList(),
				year = null,
				genre = null,
				genres = emptyList(),
				moods = emptyList(),
				bpm = null,
				contributors = emptyList(),
				playCount = 0,
				userRating = 0,
				averageRating = null,
				bitRate = null,
				bitDepth = null,
				sampleRate = null,
				audioChannelCount = null,
				replayGain = null,
				fileSize = 0,
				fileExtension = "",
				mimeType = "",
				filePath = radio.streamUrl,
				starredAt = null,
				musicBrainzId = null,
				explicitStatus = DomainExplicitStatus.Unknown,
				artists = emptyList(),
				albumArtists = emptyList(),
				isExternal = false
			)

			val metadata = MediaMetadata.Builder()
				.setTitle(radio.name)
				.setArtist("Live Radio")
				.setIsPlayable(true)
				.build()

			val mediaItem = MediaItem.Builder()
				.setUri(radio.streamUrl)
				.setMediaId("radio_${radio.name.hashCode()}")
				.setMediaMetadata(metadata)
				.setLiveConfiguration(MediaItem.LiveConfiguration.Builder().build())
				.build()

			controller?.let { player ->
				player.stop()
				player.clearMediaItems()
				player.setMediaItem(mediaItem)
				player.prepare()
				player.play()
			}

			_uiState.update { state ->
				state.copy(
					queue = listOf(dummyRadioSong),
					currentIndex = 0,
					currentSong = dummyRadioSong,
					isLoading = true
				)
			}
		}
	}

	override fun shufflePlay(collection: DomainSongCollection) {
		if (addToJam(collection.songs.shuffled())) return
		viewModelScope.launch {
			val (shuffledSongs, mediaItems) = withContext(Dispatchers.Default) {
				val songs = collection.songs.shuffled()
				songs to songs.map { it.toMediaItem() }
			}

			controller?.let { player ->
				player.shuffleModeEnabled = false
				player.setMediaItems(mediaItems, 0, 0L)
				player.prepare()
				player.play()
			}

			_uiState.update { state ->
				state.copy(
					queue = shuffledSongs,
					currentIndex = 0,
					currentSong = shuffledSongs.firstOrNull()
				)
			}
		}
	}

	override fun pause() {
		if (toJam("pause")) return
		viewModelScope.launch(Dispatchers.Main.immediate) {
			controller?.pause()
		}
	}

	override fun resume() {
		if (toJam("play")) return
		viewModelScope.launch(Dispatchers.Main.immediate) {
			controller?.play()
		}
	}

	override fun next() {
		trace("next")
		if (toJam("next")) return
		viewModelScope.launch(Dispatchers.Main.immediate) {
			val controller = controller ?: return@launch
			if (controller.hasNextMediaItem()) controller.seekToNextMediaItem() else playRandomSong()
		}
	}

	override fun previous() {
		trace("previous")
		if (toJam("prev")) return
		viewModelScope.launch(Dispatchers.Main.immediate) {
			val controller = controller ?: return@launch
			if (controller.hasPreviousMediaItem() && controller.currentPosition <= 1000) {
				controller.seekToPreviousMediaItem()
			} else {
				controller.seekTo(0)
			}
		}
	}

	override fun toggleShuffle() {
		viewModelScope.launch {
			controller?.let { player ->
				player.shuffleModeEnabled = !player.shuffleModeEnabled
			}
		}
	}

	override fun setRepeat(mode: Int) {
		if (mode !in 0..2) return
		viewModelScope.launch { controller?.repeatMode = mode }
	}

	override fun toggleRepeat() {
		viewModelScope.launch {
			controller?.let { player ->
				player.repeatMode = when (player.repeatMode) {
					Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
					Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
					else -> Player.REPEAT_MODE_OFF
				}
			}
		}
	}

	override fun seek(normalized: Float) {
		val duration = _uiState.value.currentSong?.duration?.inWholeMilliseconds ?: 0L
		if (toJam("seek", normalized * duration / 1000.0)) return
		viewModelScope.launch(Dispatchers.Main.immediate) {
			controller?.let {
				val target = (it.duration * normalized).toLong()
				it.seekTo(target)
				_uiState.update { state ->
					state.copy(progress = normalized)
				}
			}
		}
	}

	override fun onCleared() {
		viewModelScope.launch {
			super.onCleared()
			controllerFuture?.let { MediaController.releaseFuture(it) }
		}
	}

	override fun setPlaybackSpeed(value: Float) {
		viewModelScope.launch {
			controller?.setPlaybackSpeed(value)
		}
		_uiState.update { it.copy(playbackSpeed = value) }
	}

	private fun DomainSong.toMediaItem(): MediaItem {
		val metadataBuilder = MediaMetadata.Builder()
			.setTitle(title)
			.setSubtitle(artistName)
			.setArtist(artistName)
			.setAlbumTitle(albumTitle)
			.setDurationMs(duration.inWholeMilliseconds)
			.setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

		val artworkData = coverArtId?.let { coverId ->
			val diskCache = platformContext.imageLoader.diskCache
			val snapshot = diskCache?.openSnapshot(coverId) ?: return@let null

			val bytes = try {
				snapshot.use { it.data.toFile().readBytes() }
			} catch (ex: Exception) {
				Logger.w("MediaPlayer", "could not read artwork data", ex)
				null
			}

			snapshot.close()

			return@let bytes
		}

		if (artworkData != null) {
			metadataBuilder.setArtworkData(artworkData, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
		}
		// always, next to the cached bytes: a Chromecast shows the cover from this URL
		metadataBuilder.setArtworkUri(coverArtId?.let { sessionManager.getCoverArtUrl(it).toUri() })

		val metadata = metadataBuilder.build()

		val uri = when {
			id.startsWith("radio_") && !filePath.isNullOrEmpty() -> {
				filePath.toUri()
			}

			else -> {
				val localPath = downloadManager.getDownloadedFilePath(id)
				if (localPath != null) {
					File(localPath).toUri()
				} else {
					getStreamUrl(id)
				}
			}
		}

		val builder = MediaItem.Builder()
			.setUri(uri)
			.setMediaId(id)
			.setMediaMetadata(metadata)

		if (id.startsWith("radio_")) {
			builder.setLiveConfiguration(MediaItem.LiveConfiguration.Builder().build())
		}

		return builder.build()
	}
}
