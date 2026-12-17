package paige.navic.domain.manager

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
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

	fun login(): Boolean {
		if (!validateStuff()) return false

		scope.launch {
			loginState.value = LoginUiState.Loading

			try {
				val rawUrl = instanceState.text.toString().trim().removeSuffix("/")
				val url = if (rawUrl.startsWith("https://") || rawUrl.startsWith("http://")) {
					rawUrl
				} else {
					"https://$rawUrl"
				}

				sessionManager.login(
					url,
					usernameState.text.toString(),
					passwordState.text.toString()
				)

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

			} catch (e: Exception) {
				loginState.value = LoginUiState.Error(e)
			}
		}

		return true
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
