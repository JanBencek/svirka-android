package paige.navic.domain.manager

import com.russhwolf.settings.Settings
import com.russhwolf.settings.set
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import navic.composeapp.generated.resources.Res
import navic.composeapp.generated.resources.friends_reacted
import navic.composeapp.generated.resources.friends_sent
import navic.composeapp.generated.resources.inbox_reaction
import navic.composeapp.generated.resources.inbox_share
import navic.composeapp.generated.resources.inbox_view
import navic.composeapp.generated.resources.jam_added
import navic.composeapp.generated.resources.jam_enqueued
import navic.composeapp.generated.resources.jam_error
import navic.composeapp.generated.resources.jam_invite
import navic.composeapp.generated.resources.jam_invite_to
import navic.composeapp.generated.resources.jam_invited
import navic.composeapp.generated.resources.jam_join
import okio.ByteString.Companion.encodeUtf8
import org.jetbrains.compose.resources.getString
import paige.navic.domain.models.DomainSong
import paige.navic.domain.models.settings.ThemeMode
import paige.navic.domain.repositories.CollectionRepository
import paige.navic.shared.MediaPlayerViewModel
import kotlin.math.abs
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@Serializable
data class ConnectSong(
	val id: String,
	val title: String,
	val artist: String,
	val album: String,
	val coverArt: String? = null,
	val duration: Double,
	val addedBy: String? = null // in a Jam: the guest who queued it
)

/** What a device plays: [queue] in play order, [index] into it, [position] seconds at server time [at] (ms). */
@Serializable
data class ConnectState(
	val queue: List<ConnectSong>,
	val index: Int,
	val playing: Boolean,
	val position: Double,
	val at: Long = 0,
	val volume: Double?, // no default: Svirka wants the key even when null
	val shuffle: Boolean? = null, // reported so Svirka on the PC shows this phone's shuffle and repeat
	val repeat: String? = null // "off", "all" or "one"
) {
	val song get() = queue.getOrNull(index)
}

@Serializable
data class ConnectDevice(
	val id: String,
	val name: String,
	val kind: String,
	val state: ConnectState? = null
)

/** A Jam as user [you] sees it: [listener] is the device of theirs that plays along (the host has one too). [state] is
 *  what the Jam plays: Svirka keeps it and moves it on, and every listening device follows it. */
@Serializable
data class JamView(
	val id: String,
	val host: String,
	val you: String? = null,
	val members: List<String> = emptyList(),
	val listener: String? = null,
	val state: ConnectState? = null,
	val guestsControl: Boolean = true // false: guests may only add songs
) {
	/** True when this [device] plays along as a guest who may not play/pause/skip/seek. */
	fun locks(device: String) = listener == device && you != host && !guestsControl
}

@Serializable
data class FriendNow(val song: ConnectSong, val playing: Boolean, val at: Long)

/**
 * Someone this user follows: what they play now (or last played) and the Jam they are in.
 * [hidden]: they listen privately (no song, no Jam, shown offline).
 */
@Serializable
data class Friend(
	val user: String,
	val online: Boolean = false,
	val now: FriendNow? = null,
	val jam: String? = null,
	val followsYou: Boolean = false,
	@SerialName("private") val hidden: Boolean = false
)

/** Private listening: friends don't see what this user plays until [until] (server ms), or until turned off (null). */
@Serializable
data class Hidden(val until: Long? = null)

/** [hidden]: null while friends see what this user plays. */
@Serializable
data class FriendsMe(@SerialName("private") val hidden: Hidden? = null)

/** A song [from] sent this user, or (with [emoji]) their reaction to one. */
@Serializable
data class InboxItem(val id: String, val from: String, val song: ConnectSong, val emoji: String? = null, val at: Long = 0)

/** [followers]: follow this user, who doesn't follow them back. [inbox]: newest first. [others]: users to follow. */
@Serializable
data class Friends(
	val me: FriendsMe = FriendsMe(),
	val friends: List<Friend> = emptyList(),
	val followers: List<String> = emptyList(),
	val inbox: List<InboxItem> = emptyList(),
	val others: List<String> = emptyList()
)

/** How two people's listening overlaps: [score] 0..100, shared [artists] (most shared first); [enough]: both have plays. */
@Serializable
data class TasteMatch(val score: Int = 0, val artists: List<String> = emptyList(), val enough: Boolean = false)

/** The reactions Svirka takes (it refuses others). */
val REACTIONS = listOf("❤️", "🔥", "😂", "😭", "🙌", "👀")

/** User [from] invites this user to Jam [id], hosted by [host]. */
@Serializable
private data class JamInvite(val id: String, val from: String, val host: String)

/** User [from] added [songs] to the Jam (to play next when [next]). */
@Serializable
private data class JamAdded(val from: String, val songs: List<ConnectSong> = emptyList(), val next: Boolean = false)

@Serializable
private data class JamResponse(val jam: JamView? = null, val error: String? = null)

@Serializable
private data class ApiError(val error: String? = null)

@Serializable
private data class Me(val admin: Boolean = false)

@Serializable
private data class HubTheme(val palette: String = "ocean", val mode: String = "")

@Serializable
private data class ConnectCommand(
	val cmd: String,
	val value: Double? = null, // remove: the row; move: from row [to]; repeat: Media3's mode
	val to: Int? = null,
	val state: ConnectState? = null,
	val songs: List<ConnectSong>? = null, // enqueue: a Jam guest (`from`) added these, to play next when `next`
	val from: String? = null,
	val next: Boolean = false
)

@Serializable
private data class StateBody(val device: String, val state: ConnectState)

@Serializable
private data class CommandBody(val target: String, val cmd: String, val value: Double? = null)

/**
 * Svirka Connect, like Spotify Connect: this phone and the user's Svirka web players see each other and hand
 * playback around. Svirka (the web app at the same server URL) keeps the device list: we hold an SSE stream to
 * `<server>/api/connect` open, report what plays here, and follow the commands pushed down that stream.
 * Authenticated with the Subsonic token auth the app already uses. Runs while the app process lives.
 */
@OptIn(ExperimentalUuidApi::class)
class ConnectManager(
	private val settings: Settings,
	private val player: MediaPlayerViewModel,
	private val collections: CollectionRepository,
	private val preferences: PreferenceManager,
	private val snackBar: SnackBarManager,
	private val deviceName: String,
	/** Shows a Jam invite ([text], the Jam's [link]) as a system notification; false: not now, the snack bar has it. */
	private val notifyInvite: (text: String, link: String) -> Boolean = { _, _ -> false },
	/** The same for a song or reaction a friend sent ([text], [id]); its tap opens Friends. */
	private val notifyInbox: (text: String, id: String) -> Boolean = { _, _ -> false },
	/** versionName ("build-N"), sent with diagnostics. */
	private val appVersion: String = ""
) {
	val deviceId: String = settings.getStringOrNull("connectDeviceId")
		?: Uuid.random().toString().also { settings["connectDeviceId"] = it }

	/** All of the user's devices (this one included) while connected; empty otherwise. */
	val devices: StateFlow<List<ConnectDevice>>
		field = MutableStateFlow(emptyList())

	/** The Jam this user is in (hosting or as a guest), kept current by the `jam` event; null when in none. */
	val jam: StateFlow<JamView?>
		field = MutableStateFlow<JamView?>(null)

	/** Counts the server's `friends` events: a friend's song, play/pause, Jam or online state changed (Friends refreshes). */
	val friendsChanged: StateFlow<Int>
		field = MutableStateFlow(0)

	/** The last song or reaction a friend sent while connected (Friends refreshes on it). */
	val lastInbox: StateFlow<InboxItem?>
		field = MutableStateFlow<InboxItem?>(null)

	/**
	 * True when the server of this login is a Svirka server (its `/api/connect` answered at least once), not a plain
	 * Navidrome. The Svirka-only parts (Friends, Import, feedback, password change) show only then. Kept per server
	 * address, so that it is right from the start when offline.
	 */
	val svirkaServer: StateFlow<Boolean>
		field = MutableStateFlow(isSvirka(settings.getString("instanceUrl", "")))

	private fun isSvirka(url: String) = url.isNotEmpty() && settings.getString("svirkaServerUrl", "") == url.trimEnd('/')

	/** Set to open Friends (a tapped inbox notification or snack bar); the app resets it. */
	val openFriends = MutableStateFlow(false)

	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
	private val json = Json { ignoreUnknownKeys = true }
	private val client = HttpClient {
		install(SSE)
		install(HttpTimeout) { socketTimeoutMillis = 60_000 } // the server pings every 25 s
		install(ContentNegotiation) { json(json) }
		expectSuccess = false
	}

	private var base = ""
	private var auth = ""
	private var connected = false
	private var clockOffset = 0L // the server's clock minus this phone's (ms): Jam positions are in server time

	fun start() {
		player.sendDiagnostic = ::sendDiagnostic
		scope.launch { connectLoop() }
		scope.launch { reportLoop() }
		scope.launch { jam.collectLatest { followJam(it) } }
	}

	/* ---- Friends ---- */

	/** [query]: search for people to follow; without one (2+ letters) the server lists nobody in [Friends.others]. */
	suspend fun friends(query: String = ""): Friends {
		awaitAuth()
		return client.get("$base/api/connect/friends?$auth&q=${query.encodeURLParameter()}").body()
	}

	suspend fun follow(user: String, on: Boolean, query: String = "") = postFriends(query) {
		put("user", user)
		put("follow", on)
	}

	/** [mode]: "hour" hides what this user plays for 60 min, "on" until turned off, "off" shares it again. */
	suspend fun setPrivate(mode: String, query: String = "") = postFriends(query) { put("private", mode) }

	suspend fun dismiss(inboxId: String, query: String = "") = postFriends(query) { put("dismiss", inboxId) }

	/** Sends [to] a song, or with [emoji] a reaction to it; the snack bar says how it went. */
	fun send(to: String, song: ConnectSong, emoji: String? = null) {
		scope.launch {
			try {
				postFriends("") {
					put("send", buildJsonObject {
						put("to", to)
						put("song", json.encodeToJsonElement(song.copy(addedBy = null)))
						emoji?.let { put("emoji", it) }
					})
				}
				snackBar.notify(if (emoji == null) Res.string.friends_sent else Res.string.friends_reacted, to)
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				snackBar.notify(Res.string.jam_error, e.message ?: "Couldn't reach Svirka")
			}
		}
	}

	/** Throws the server's reason when it says no. */
	suspend fun compare(user: String): TasteMatch {
		awaitAuth()
		val res = client.get("$base/api/connect/friends?$auth&compare=${user.encodeURLParameter()}")
		if (!res.status.isSuccess()) error(runCatching { res.body<ApiError>().error }.getOrNull() ?: "Couldn't compare")
		return res.body()
	}

	/** A song a friend plays or sent, as it is in this phone's library; null when it hasn't synced here (yet). */
	suspend fun librarySong(song: ConnectSong): DomainSong? = collections.getSongById(song.id)

	/** POST /api/connect/friends; answers the friend list like [friends], or throws the server's reason. */
	private suspend fun postFriends(query: String, body: JsonObjectBuilder.() -> Unit): Friends {
		awaitAuth()
		val res = client.post("$base/api/connect/friends?$auth&q=${query.encodeURLParameter()}") {
			contentType(ContentType.Application.Json)
			setBody(buildJsonObject(body))
		}
		if (!res.status.isSuccess()) error(runCatching { res.body<ApiError>().error }.getOrNull() ?: "Svirka said no")
		return res.body()
	}

	/** The player's diagnostics (MediaPlayerViewModel.report) to the server; a lost one is fine. */
	private fun sendDiagnostic(event: String, detail: Map<String, String>, trail: List<String>) {
		scope.launch {
			try {
				awaitAuth()
				client.post("$base/api/diagnostics?$auth") {
					contentType(ContentType.Application.Json)
					setBody(buildJsonObject {
						put("app", "android")
						put("version", appVersion.take(40))
						put("device", deviceName.take(120))
						put("event", event)
						put("detail", buildJsonObject {
							detail.forEach { (k, v) -> put(k, v) }
							put("trail", JsonArray(trail.map(::JsonPrimitive)))
						})
					})
				}
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
			}
		}
	}

	/** Svirka feedback (Settings): [message] goes to the server's admin. True when the server took it. */
	suspend fun sendFeedback(message: String, version: String): Boolean {
		awaitAuth()
		return client.post("$base/api/feedback?$auth") {
			contentType(ContentType.Application.Json)
			setBody(buildJsonObject {
				put("message", message.take(4000))
				put("app", "android")
				put("version", version)
			})
		}.status.isSuccess()
	}

	/**
	 * Svirka password change (Settings). Null when changed: the stored login switches to [password] right away
	 * (callers rebuild the Subsonic client); otherwise the server's reason, or "" when it gave none.
	 */
	suspend fun changePassword(current: String, password: String): String? {
		awaitAuth()
		val res = client.post("$base/api/auth/password?$auth") {
			contentType(ContentType.Application.Json)
			setBody(buildJsonObject {
				put("current", current)
				put("password", password)
			})
		}
		if (!res.status.isSuccess()) return runCatching { res.body<ApiError>().error }.getOrNull().orEmpty()
		settings["password"] = password
		auth = tokenAuth(settings.getString("username", ""), password) // the open stream stays; reconnects use it too
		return null
	}

	/** Navidrome admin (the server owner): may delete songs from the library. False when unsure. */
	suspend fun isAdmin(): Boolean {
		awaitAuth()
		val res = client.get("$base/api/auth/me?$auth")
		return res.status.isSuccess() && runCatching { res.body<Me>().admin }.getOrDefault(false)
	}

	/** Deletes the song's file from the library (admin only). Null when deleted, otherwise the server's reason or "". */
	suspend fun deleteSong(songId: String): String? {
		awaitAuth()
		val res = client.delete("$base/api/library/songs/${songId.encodeURLPathPart()}?$auth")
		if (res.status.isSuccess()) return null
		return runCatching { res.body<ApiError>().error }.getOrNull().orEmpty()
	}

	/* ---- Jam: listen along with friends, like Spotify Jam ---- */

	/** This phone plays along, unless another device of this user's plays now (that one does). */
	fun startJam() = jamAction("start") { put("device", deviceId) }

	/** Join Jam [id]; this phone plays along. */
	fun joinJam(id: String) = jamAction("join") {
		put("id", id)
		put("device", deviceId)
	}

	/** Anyone in a Jam can invite [user]: every device of theirs that's open offers to join. */
	fun inviteToJam(user: String) = jamAction("invite", onDone = { snackBar.notify(Res.string.jam_invited, user) }) {
		put("user", user)
	}

	/** A guest leaves; the host ends the Jam for everyone. */
	fun leaveJam() = jamAction("leave")

	/** Host only: false leaves guests only adding songs, not playing/pausing/skipping/seeking. */
	fun jamGuestsControl(on: Boolean) = jamAction("settings") { put("guestsControl", on) }

	/** Host only: [user] leaves the Jam. */
	fun removeFromJam(user: String) = jamAction("remove") { put("user", user) }

	/** While this phone plays along: play/pause/next/prev/seek (seconds) act on the Jam. */
	fun jamControl(cmd: String, value: Double? = null) = jamAction("control") {
		put("cmd", cmd)
		value?.let { put("value", it) }
	}

	/**
	 * While this phone plays along: skip to ([cmd] "skipTo") or take out ("remove") the Jam's row of song [songId].
	 * Rows go by the Jam's queue, not this phone's (that leaves out songs not synced here).
	 * ponytail: the first row with that song, so a song queued twice skips to its first copy
	 */
	fun jamSong(cmd: String, songId: String) {
		val row = jam.value?.state?.queue?.indexOfFirst { it.id == songId } ?: -1
		if (row >= 0) jamControl(cmd, row.toDouble())
	}

	/** While this phone plays along: what the user plays or queues is added to the Jam's queue. */
	fun jamAdd(songs: List<DomainSong>, next: Boolean = false) {
		if (songs.isEmpty()) return
		jamAction("add", onDone = { snackBar.notify(Res.string.jam_added) }) {
			put("songs", json.encodeToJsonElement(songs.take(200).map { it.toConnect() }))
			if (next) put("next", true)
		}
	}

	private fun jamAction(action: String, onDone: () -> Unit = {}, fields: JsonObjectBuilder.() -> Unit = {}) {
		scope.launch {
			awaitAuth()
			val res = try {
				client.post("$base/api/connect/jam?$auth") {
					contentType(ContentType.Application.Json)
					setBody(buildJsonObject {
						put("action", action)
						fields()
					})
				}.body<JamResponse>()
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				JamResponse(error = "Couldn't reach Svirka")
			}
			val error = res.error
			if (error != null) {
				snackBar.notify(Res.string.jam_error, error)
			} else {
				jam.value = res.jam
				onDone()
			}
		}
	}

	private suspend fun awaitAuth() {
		while (auth.isEmpty()) delay(1.seconds)
	}

	/**
	 * When this phone is the Jam's listener (the host's too), play what the Jam plays: same song and queue, within 3 s
	 * of its position, playing or paused alike. The user's own controls act on the Jam meanwhile (player.jam).
	 */
	private suspend fun followJam(view: JamView?) {
		val listening = view != null && view.listener == deviceId
		player.jam = if (listening) this else null
		val state = view?.state ?: return
		if (!listening) return
		val target = state.song ?: return
		val elapsed = (Clock.System.now().toEpochMilliseconds() + clockOffset - state.at) / 1000.0
		val live = state.position + if (state.playing) elapsed.coerceAtLeast(0.0) else 0.0
		val now = player.uiState.value
		val localIds = now.queue.map { it.id }
		val ids = state.queue.map { it.id }
		if (now.currentSong?.id != target.id || (localIds == ids && now.currentIndex != state.index)) {
			load(state.copy(position = live))
			if (!state.playing) local { player.pause() }
			return
		}
		if (localIds != ids) {
			val songs = state.queue.mapNotNull { collections.getSongById(it.id) }
			val index = songs.indexOfFirst { it.id == target.id }
			if (index >= 0 && songs.map { it.id } != localIds) local { player.replaceQueue(songs, index) }
		}
		val position = (now.currentSong?.duration?.inWholeMilliseconds ?: 0L) / 1000.0 * now.progress
		if (abs(position - live) > 3) local { player.seekToSeconds(live) }
		if (state.playing == now.isPaused) local { if (state.playing) player.resume() else player.pause() }
	}

	/** Player calls made to follow the Jam, not by the user: they act here instead of going back to the host. */
	private inline fun local(block: () -> Unit) {
		val saved = player.jam
		player.jam = null
		try {
			block()
		} finally {
			player.jam = saved
		}
	}

	fun transferTo(target: String) = command(target, "transfer")

	fun command(target: String, cmd: String, value: Double? = null) {
		if (!connected) return
		scope.launch {
			runCatching {
				client.post("$base/api/connect/command?$auth") {
					contentType(ContentType.Application.Json)
					setBody(CommandBody(target, cmd, value))
				}
			}
		}
	}

	private suspend fun connectLoop() {
		var backoff = 1
		while (true) {
			val url = settings.getString("instanceUrl", "").trimEnd('/')
			val username = settings.getString("username", "")
			val password = settings.getString("password", "")
			if (url.isEmpty() || username.isEmpty()) {
				delay(10.seconds)
				continue
			}
			base = url
			auth = tokenAuth(username, password)
			svirkaServer.value = isSvirka(url) // another login may have changed the server
			try {
				client.sse(
					"$base/api/connect?$auth&kind=phone&device=$deviceId&name=${deviceName.encodeURLParameter()}"
				) {
					connected = true
					settings.putString("svirkaServerUrl", url)
					svirkaServer.value = true
					backoff = 1
					lastReport = null // report right away so the others see what plays here
					incoming.collect { event ->
						val data = event.data ?: return@collect
						when (event.event) {
							"clock" -> { clockOffset = data.toLong() - Clock.System.now().toEpochMilliseconds() }
							"devices" -> devices.value = json.decodeFromString(data)
							"command" -> handle(json.decodeFromString(data))
							"theme" -> applyHubTheme(json.decodeFromString(data))
							"jam" -> jam.value = json.decodeFromString<JamView?>(data)
							"invite" -> invited(json.decodeFromString(data))
							"jam-added" -> jamAdded(json.decodeFromString(data))
							"inbox" -> received(json.decodeFromString(data))
							"friends" -> { friendsChanged.value++ }
						}
					}
				}
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				// offline, server without Svirka Connect, or logged out: retry with backoff
			}
			connected = false
			devices.value = emptyList()
			jam.value = null // the server sends it again on reconnect
			delay(backoff.seconds)
			backoff = (backoff * 2).coerceAtMost(60)
		}
	}

	/** Subsonic token auth query: u, t = md5(password + salt), s. */
	private fun tokenAuth(username: String, password: String): String {
		val salt = Random.nextBytes(6).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
		return "u=${username.encodeURLParameter()}&t=${(password + salt).encodeUtf8().md5().hex()}&s=$salt"
	}

	private fun handle(c: ConnectCommand) {
		when (c.cmd) {
			"play" -> player.resume()
			"pause" -> player.pause()
			"next" -> player.next()
			"prev" -> player.previous()
			"seek" -> c.value?.let { player.seekToSeconds(it) }
			"volume" -> c.value?.let { player.setVolume(it.toFloat()) }
			"skipTo" -> c.value?.let { player.playAt(it.toInt()) }
			"load" -> c.state?.let { scope.launch { load(it) } }
			"enqueue" -> scope.launch { enqueue(c.songs.orEmpty(), c.next) }
			"report" -> { lastReport = null } // the server's Jam sync check: the report loop sends the state within 1 s
			// queue edits from the user's PC; rows index the queue this phone last reported. A Jam guest's queue mirrors the host's.
			"remove", "move", "clear", "shuffle", "repeat" -> if (player.jam == null) queueEdit(c)
		}
	}

	private fun queueEdit(c: ConnectCommand) {
		when (c.cmd) {
			"remove" -> c.value?.toInt()?.takeIf { it in player.uiState.value.queue.indices }?.let { player.removeFromQueue(it) }
			"move" -> {
				val rows = player.uiState.value.queue.indices
				val from = c.value?.toInt()
				if (from != null && from in rows && c.to != null && c.to in rows) player.moveQueueItem(from, c.to)
			}
			"clear" -> player.clearQueue()
			"shuffle" -> player.toggleShuffle()
			"repeat" -> c.value?.let { player.setRepeat(it.toInt()) }
		}
	}

	/**
	 * The BencIT hub's colour theme and light/dark (picked in the hub or any BencIT app). The colours always follow;
	 * light/dark only when the hub's choice changes, so a mode set here in Settings holds until then.
	 */
	private fun applyHubTheme(theme: HubTheme) {
		preferences.hubPalette = theme.palette
		val applied = "${theme.palette}|${theme.mode}"
		if (preferences.hubThemeApplied == applied) return
		preferences.hubThemeApplied = applied
		preferences.themeMode = when (theme.mode) {
			"light" -> ThemeMode.Light
			"dark" -> ThemeMode.Dark
			else -> ThemeMode.System
		}
	}

	/** Playback handed over from another device: same queue, same song, same second. */
	private suspend fun load(state: ConnectState) {
		val target = state.song?.id
		val songs = state.queue.mapNotNull { collections.getSongById(it.id) }
		if (songs.isEmpty()) return
		val index = songs.indexOfFirst { it.id == target }
		local {
			player.playFrom(
				songs,
				index.coerceAtLeast(0),
				if (index >= 0) (state.position * 1000).toLong() else 0L
			)
		}
	}

	private fun invited(i: JamInvite) {
		val (text, args) = if (i.from == i.host) Res.string.jam_invite to arrayOf(i.from)
		else Res.string.jam_invite_to to arrayOf(i.from, i.host)
		scope.launch {
			if (!notifyInvite(getString(text, *args), "$base/jam/${i.id}"))
				snackBar.notifyWithAction(text, Res.string.jam_join, { joinJam(i.id) }, *args)
		}
	}

	private fun received(item: InboxItem) {
		lastInbox.value = item
		val song = "${item.song.title} — ${item.song.artist}"
		val (text, args) = if (item.emoji == null) Res.string.inbox_share to arrayOf(item.from, song)
		else Res.string.inbox_reaction to arrayOf(item.from, item.emoji, song)
		scope.launch {
			if (!notifyInbox(getString(text, *args), item.id))
				snackBar.notifyWithAction(text, Res.string.inbox_view, { openFriends.value = true }, *args)
		}
	}

	/** The user queued [added] here from another of their devices. */
	private suspend fun enqueue(added: List<ConnectSong>, next: Boolean) {
		val songs = added.mapNotNull { collections.getSongById(it.id) }
		if (songs.isEmpty()) return
		if (next) player.playNext(songs, notify = false)
		else player.addToQueue(songs, notify = false)
	}

	/** Someone else in the Jam added songs to it. */
	private fun jamAdded(a: JamAdded) {
		val title = (a.songs.firstOrNull()?.title ?: return) + if (a.songs.size > 1) " +${a.songs.size - 1}" else ""
		snackBar.notify(Res.string.jam_enqueued, a.from, title)
	}

	private fun currentState(): ConnectState {
		val s = player.uiState.value
		val song = s.currentSong
		return ConnectState(
			queue = s.queue.map { it.toConnect() },
			index = s.currentIndex,
			playing = song != null && !s.isPaused,
			position = (song?.duration?.inWholeMilliseconds ?: 0) / 1000.0 * s.progress,
			volume = player.volume?.toDouble(),
			shuffle = s.isShuffleEnabled,
			repeat = when (s.repeatMode) {
				1 -> "one"
				2 -> "all"
				else -> "off"
			}
		)
	}

	private var lastReport: Pair<List<Any?>, ConnectState>? = null

	/** Report on every change, and when the position jumps (a seek) rather than just running on. */
	private suspend fun reportLoop() {
		var lastAt = TimeSource.Monotonic.markNow()
		while (true) {
			delay(1.seconds)
			if (!connected) continue
			val state = currentState()
			val key = listOf(state.queue.map { it.id }, state.index, state.playing, state.volume, state.shuffle, state.repeat)
			val last = lastReport
			val expected = last?.second?.let {
				it.position + if (it.playing) lastAt.elapsedNow().inWholeMilliseconds / 1000.0 else 0.0
			}
			if (last != null && last.first == key && expected != null && abs(state.position - expected) < 3) continue
			val ok = runCatching {
				client.post("$base/api/connect?$auth") {
					contentType(ContentType.Application.Json)
					setBody(StateBody(deviceId, state))
				}.status.isSuccess()
			}.getOrDefault(false)
			if (ok) {
				lastReport = key to state
				lastAt = TimeSource.Monotonic.markNow()
			}
		}
	}
}

fun DomainSong.toConnect() = ConnectSong(
	id = id,
	title = title,
	artist = artistName,
	album = albumTitle.orEmpty(),
	coverArt = coverArtId,
	duration = duration.inWholeMilliseconds / 1000.0
)
