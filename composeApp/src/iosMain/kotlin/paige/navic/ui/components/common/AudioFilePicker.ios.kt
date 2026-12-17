package paige.navic.ui.components.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import paige.navic.domain.manager.topViewController
import platform.Foundation.NSData
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeAudio
import platform.darwin.NSObject
import platform.posix.memcpy

/**
 * The Files app picker for audio files. asCopy: iOS copies each file into the app's temporary folder, so the app can
 * read it without asking for access to the original.
 */
@Composable
actual fun rememberAudioFilePicker(onPicked: (List<PickedFile>) -> Unit): (() -> Unit)? {
	val callback by rememberUpdatedState(onPicked)
	// The picker keeps only a weak reference to its delegate: remember holds it while the screen is open.
	val delegate = remember {
		object : NSObject(), UIDocumentPickerDelegateProtocol {
			override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
				val files = didPickDocumentsAtURLs.filterIsInstance<NSURL>().map { url ->
					PickedFile(url.lastPathComponent ?: "audio.mp3") { url.readBytes() }
				}
				if (files.isNotEmpty()) callback(files)
			}
		}
	}
	return {
		val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeAudio), asCopy = true)
		picker.allowsMultipleSelection = true
		picker.delegate = delegate
		topViewController()?.presentViewController(picker, true, null)
	}
}

@OptIn(ExperimentalForeignApi::class)
private fun NSURL.readBytes(): ByteArray {
	val data = NSData.dataWithContentsOfURL(this) ?: error("Couldn't read the file")
	val bytes = ByteArray(data.length.toInt())
	if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
	return bytes
}
