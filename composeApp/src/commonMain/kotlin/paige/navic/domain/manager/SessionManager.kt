package paige.navic.domain.manager

import com.russhwolf.settings.Settings
import com.russhwolf.settings.set
import dev.zt64.subsonic.api.model.SubsonicErrorCode
import dev.zt64.subsonic.api.model.SubsonicException
import dev.zt64.subsonic.client.SubsonicAuth
import dev.zt64.subsonic.client.SubsonicClient
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponseContainer
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SessionManager(
	private val settings: Settings,
	private val preferenceManager: PreferenceManager
) {
	val isLoggedIn: StateFlow<Boolean>
		field = MutableStateFlow(false)

	var api: SubsonicClient = createClient(
		instanceUrl = settings.getString("instanceUrl", ""),
		username = settings.getString("username", ""),
		password = settings.getString("password", ""),
	)
		private set

	/** Bumped when [api] is rebuilt with new credentials: queued stream URLs carry the old token. */
	val apiChanges: StateFlow<Int>
		field = MutableStateFlow(0)

	init {
		isLoggedIn.value = settings.getStringOrNull("username") != null
	}

	private fun createClient(
		instanceUrl: String,
		username: String,
		password: String,
	) = SubsonicClient.Companion(
		baseUrl = instanceUrl,
		auth = SubsonicAuth.Token(
			username = username,
			password = password,
		),
		client = "Svirka",
		clientConfig = {
			install(UserAgent) {
				agent = "Svirka"
			}
			install(AlbumCoverFix)

			val customHeaders = preferenceManager.customHeadersMap()
			if (customHeaders.isNotEmpty()) {
				defaultRequest {
					customHeaders.forEach { (key, value) -> header(key, value) }
				}
			}
		}
	)

	suspend fun login(
		instanceUrl: String,
		username: String,
		password: String
	) {
		val client = createClient(instanceUrl, username, password)

		try {
			client.ping()
		} catch (e: SubsonicException) {
			// The server answered, so this isn't a connection problem
			if (e.code == SubsonicErrorCode.WRONG_USERNAME_OR_PASSWORD) {
				throw Exception("Wrong username or password.", e)
			}
			throw Exception("The server refused the login: ${e.message}", e)
		} catch (e: Exception) {
			throw Exception(
				"Failed to connect to the instance. Please check the address and try again.",
				e
			)
		}

		settings["instanceUrl"] = instanceUrl
		settings["username"] = username
		settings["password"] = password

		api = client
		isLoggedIn.value = true
	}

	fun logout() {
		settings["username"] = null
		settings["password"] = null
		isLoggedIn.value = false
	}

	fun refreshClient() {
		api = createClient(
			instanceUrl = settings.getString("instanceUrl", ""),
			username = settings.getString("username", ""),
			password = settings.getString("password", ""),
		)
		apiChanges.value++
	}

	fun getCoverArtUrl(coverArtId: String, size: Int? = null) = api.getCoverArtUrl(
		coverArtId,
		auth = true,
		size = "${size ?: preferenceManager.coverArtQuality.value}"
	)
}

/**
 * Navidrome 0.65+ sends no coverArt for an album without an image, but the API library (1.0.0-beta07) needs one for each
 * album: without it, it refuses the whole album list, and the library sync fails. This gives such an album its own id as
 * coverArt (Navidrome's getCoverArt also takes an album id) before the library reads the answer.
 */
private val AlbumCoverFix = createClientPlugin("AlbumCoverFix") {
	client.responsePipeline.intercept(HttpResponsePipeline.Parse) { (type, body) ->
		if (body !is ByteReadChannel || context.response.contentType()?.match(ContentType.Application.Json) != true) {
			return@intercept
		}
		val json = Json.parseToJsonElement(body.toByteArray().decodeToString())
		proceedWith(HttpResponseContainer(type, ByteReadChannel(withAlbumCovers(json).toString().encodeToByteArray())))
	}
}

/** Albums are the objects with a songCount and no owner (a playlist has an owner, and the library lets it have no coverArt). */
private fun withAlbumCovers(element: JsonElement): JsonElement = when (element) {
	is JsonArray -> JsonArray(element.map(::withAlbumCovers))
	is JsonObject -> {
		val fields = element.mapValues { withAlbumCovers(it.value) }
		val id = fields["id"]
		val isAlbum = "songCount" in fields && "owner" !in fields
		JsonObject(if (isAlbum && "coverArt" !in fields && id is JsonPrimitive) fields + ("coverArt" to id) else fields)
	}
	else -> element
}
