package paige.navic.androidApp

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import org.koin.android.ext.android.inject
import paige.navic.App
import paige.navic.domain.manager.ConnectManager
import paige.navic.domain.manager.ImportManager
import paige.navic.domain.manager.LoginManager
import paige.navic.domain.manager.PermissionManager

class MainActivity : ComponentActivity() {
	private val permissionManager: PermissionManager by inject()
	private val importManager: ImportManager by inject()
	private val connectManager: ConnectManager by inject()
	private val loginManager: LoginManager by inject()
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		permissionManager.registerLauncher(this)
		if (savedInstanceState == null) {
			handleShare(intent)
			handleJamLink(intent)
			handleLogin(intent)
		}
		enableEdgeToEdge()
		setContent { App() }
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		handleShare(intent)
		handleJamLink(intent)
		handleLogin(intent)
	}

	/** svirka://login?code=…: the browser's BencIT sign-in, handed back to this app (LoginManager.loginWithCode). */
	private fun handleLogin(intent: Intent?) {
		val data = intent?.data ?: return
		if (intent.action != Intent.ACTION_VIEW || data.scheme != "svirka" || data.host != "login") return
		data.getQueryParameter("code")?.let { loginManager.loginWithCode(it) }
	}

	/**
	 * A shared Jam link, https://music.bencit.com/jam/<id>: join it, playing along on this phone.
	 * …/friends (a tapped notification of a song a friend sent): open Friends.
	 */
	private fun handleJamLink(intent: Intent?) {
		if (intent?.action != Intent.ACTION_VIEW) return
		val path = intent.data?.pathSegments ?: return
		if (path.size == 2 && path[0] == "jam") connectManager.joinJam(path[1])
		if (path == listOf("friends")) connectManager.openFriends.value = true
	}

	/** "Share → Navic" from YouTube/Spotify/…: hand the text to the link-import screen. */
	private fun handleShare(intent: Intent?) {
		if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
		intent.getStringExtra(Intent.EXTRA_TEXT)?.let { importManager.pendingShare.value = it }
	}
}
