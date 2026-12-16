package paige.navic.ui.svirka

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.CancellationException
import org.koin.compose.koinInject
import paige.navic.domain.manager.ConnectManager

/** Svirka: whether this account is the server's admin (only it deletes songs and playlists). False while unsure. */
@Composable
fun rememberIsAdmin(): Boolean {
	val connect = koinInject<ConnectManager>()
	val admin by produceState(false) {
		value = try {
			connect.isAdmin()
		} catch (e: CancellationException) {
			throw e
		} catch (_: Exception) {
			false
		}
	}
	return admin
}
