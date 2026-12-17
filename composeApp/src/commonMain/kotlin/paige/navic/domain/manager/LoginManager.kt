package paige.navic.domain.manager

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import paige.navic.domain.repositories.DbRepository
import paige.navic.ui.core.LoginUiState
import paige.navic.util.core.defaultServerUrl
import kotlin.time.Clock

class LoginManager(
    private val repository: DbRepository,
    private val sessionManager: SessionManager,
    private val preferenceManager: PreferenceManager
) {
	val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

	val loginState: StateFlow<LoginUiState>
		field = MutableStateFlow<LoginUiState>(LoginUiState.Idle)

	// Svirka: prefilled with the home server on Android; empty on iOS (see defaultServerUrl). Editable for any Navidrome.
	val instanceState = TextFieldState(defaultServerUrl)
	val usernameState = TextFieldState()
	val passwordState = TextFieldState()

	var instanceError by mutableStateOf(false)
		private set
	var usernameError by mutableStateOf(false)
		private set
	var passwordError by mutableStateOf(false)
		private set

	fun validateInstance() {
		instanceError = instanceState.text.isBlank()
	}

	fun validateUsername() {
		usernameError = usernameState.text.isBlank()
	}

	fun validatePassword() {
		passwordError = passwordState.text.isBlank()
	}

	fun validateStuff(): Boolean {
		validateInstance()
		validateUsername()
		validatePassword()
		return !instanceError && !usernameError && !passwordError
	}

	init {
		loadUser()
	}

	fun loadUser() {
		scope.launch {
			if (sessionManager.isLoggedIn.value) {
				loginState.value = LoginUiState.Success
			} else {
				loginState.value = LoginUiState.Idle
			}
		}
	}

	private fun serverUrl(): String {
		val rawUrl = instanceState.text.toString().trim().removeSuffix("/")
		return if (rawUrl.startsWith("https://") || rawUrl.startsWith("http://")) rawUrl else "https://$rawUrl"
	}

	/** Svirka: "Use my BencIT account" is offered for Svirka's own server (Android only; iOS has no default server). */
	fun offersBencitLogin(): Boolean = defaultServerUrl.isNotEmpty() && serverUrl() == defaultServerUrl.removeSuffix("/")

	/**
	 * Svirka: "Use my BencIT account" opens this in the browser, which is usually signed in to BencIT already. Svirka
	 * then sends the browser to svirka://login?code=… (MainActivity), and [loginWithCode] finishes the sign-in.
	 */
	fun bencitLoginUrl() = "${serverUrl()}/api/auth/app-handoff?app=android"

	private val http = HttpClient {
		install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
		expectSuccess = false
	}

	@Serializable
	private data class HandoffAccount(val username: String, val password: String)

	@Serializable
	private data class HandoffError(val error: String)

	/** The browser's BencIT login, as a one-time code: Svirka trades it for this account's username and music password. */
	fun loginWithCode(code: String) {
		scope.launch {
			loginState.value = LoginUiState.Loading
			try {
				val url = serverUrl()
				val res = http.post("$url/api/auth/app-handoff/redeem") {
					contentType(ContentType.Application.Json)
					setBody(buildJsonObject { put("code", code) })
				}
				if (!res.status.isSuccess()) {
					val reason = runCatching { res.body<HandoffError>().error }.getOrNull()
					throw Exception(reason ?: "The BencIT sign-in did not work. Please try again.")
				}
				val account = res.body<HandoffAccount>()
				signIn(url, account.username, account.password)
			} catch (e: Exception) {
				loginState.value = LoginUiState.Error(e)
			}
		}
	}

	fun login(): Boolean {
		if (!validateStuff()) return false

		scope.launch {
			loginState.value = LoginUiState.Loading
			try {
				signIn(serverUrl(), usernameState.text.toString(), passwordState.text.toString())
			} catch (e: Exception) {
				loginState.value = LoginUiState.Error(e)
			}
		}

		return true
	}

	private suspend fun signIn(url: String, username: String, password: String) {
		sessionManager.login(url, username, password)

		// A login starts from a clean library: nothing of the last account's (or a half-finished wipe) may linger,
		// and the background sync must not think this account was synced already
		repository.removeEverything()
		preferenceManager.lastFullSyncTime = 0
		repository.syncEverything { progress, message ->
			loginState.value = LoginUiState.Syncing(progress, message)
		}.onSuccess {
			preferenceManager.lastFullSyncTime = Clock.System.now().toEpochMilliseconds()
			loginState.value = LoginUiState.Success
		}.onFailure { e ->
			loginState.value = LoginUiState.Error(e as Exception)
		}
	}

	fun logout() {
		loginState.value = LoginUiState.Idle
		sessionManager.logout()
		preferenceManager.lastFullSyncTime = 0
		scope.launch {
			repository.removeEverything()
		}
	}
}
