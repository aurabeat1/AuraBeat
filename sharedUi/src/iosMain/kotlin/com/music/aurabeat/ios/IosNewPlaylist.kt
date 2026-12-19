package com.music.aurabeat.ios

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import com.music.aurabeat.ui.crop.CoverCropDialog
import com.music.aurabeat.ui.crop.fitSpotifyCover
import com.music.aurabeat.ui.keyboard.dismissKeyboardOnTouchOutside
import com.music.aurabeat.ui.keyboard.keyboardField
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.music.aurabeat.data.YtMusicRepository
import com.music.aurabeat.data.model.PlaylistPrivacy
import com.music.aurabeat.data.model.Song
import com.music.aurabeat.data.spotify.SpotifyAccount
import com.music.aurabeat.data.spotify.SPOTIFY_PAGE_PREFIX
import com.music.aurabeat.sharedui.resources.Res
import com.music.aurabeat.sharedui.resources.add_photo
import com.music.aurabeat.sharedui.resources.clear
import com.music.aurabeat.sharedui.resources.clear_name
import com.music.aurabeat.sharedui.resources.cover_photo
import com.music.aurabeat.sharedui.resources.create_playlist
import com.music.aurabeat.sharedui.resources.ic_youtube_music
import com.music.aurabeat.sharedui.resources.new_playlist
import com.music.aurabeat.sharedui.resources.playlist_name
import com.music.aurabeat.sharedui.resources.save_to
import com.music.aurabeat.sharedui.resources.saved_to_spotify_account
import com.music.aurabeat.sharedui.resources.saved_to_youtube_music_account
import com.music.aurabeat.sharedui.resources.spotify
import com.music.aurabeat.sharedui.resources.spotify_cover_failed
import com.music.aurabeat.sharedui.resources.spotify_logo
import com.music.aurabeat.sharedui.resources.spotify_playlist_created
import com.music.aurabeat.sharedui.resources.spotify_playlist_failed
import com.music.aurabeat.sharedui.resources.who_can_see_it
import com.music.aurabeat.sharedui.resources.youtube_music
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSData
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.UIKit.UIApplication
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.memcpy

/**
 * Android's new-playlist form, for the Library tile: a name, where it's saved (YouTube Music or, once signed in to
 * it, Spotify), who can see it, and for Spotify a cover photo. Saving is done here: [onCreated] lands on the new playlist, and [notify] says how a Spotify one went.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IosNewPlaylistSheet(
    signedIn: Boolean,
    spotifyConnected: Boolean,
    /** What it starts with: the songs Add to playlist was raised for; empty from the Library tile. */
    songs: List<Song> = emptyList(),
    onDismiss: () -> Unit,
    /** The new playlist's page id and title, to land on it. */
    onCreated: (browseId: String, title: String) -> Unit,
    notify: (String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var privacy by remember { mutableStateOf(PlaylistPrivacy.PRIVATE) }
    // Spotify is the only choice with no YouTube Music account.
    var toSpotify by remember { mutableStateOf(!signedIn && spotifyConnected) }
    // The cropped square, as previewed; [coverSource] and [coverSquare] are what's uploaded: UIKit cuts and encodes
    // the upright original, as it did before the cropper (Skia's encoder came out without a picture on iOS).
    var cover by remember { mutableStateOf<ImageBitmap?>(null) }
    var coverSource by remember { mutableStateOf<UIImage?>(null) }
    var coverSquare by remember { mutableStateOf<IntRect?>(null) }
    // A picked photo waiting in the cropper.
    var cropping by remember { mutableStateOf<UprightPhoto?>(null) }
    val focusManager = LocalFocusManager.current

    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // Focus is requested explicitly when the user taps the field, not auto-focused on composition.
    // This prevents the keyboard from appearing/disappearing repeatedly and causing text bar vibration.
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    val submit: () -> Unit = submit@{
        if (name.isBlank() || busy) return@submit
        busy = true
        val title = name.trim()
        scope.launch {
            if (toSpotify) {
                val made = runCatching { SpotifyAccount.create(title, privacy == PlaylistPrivacy.PUBLIC, songs.distinctBy { it.videoId }) }.getOrNull()
                val source = coverSource
                val square = coverSquare
                val coverOk = made != null && (source == null || square == null || run {
                    val jpeg = spotifyCoverJpeg(source, square)
                    val sent = jpeg?.let { runCatching { SpotifyAccount.setCover(made.id, it) } }
                    sent?.exceptionOrNull()?.let { println("aurabeat: Spotify cover refused: ${it.message}") }
                    if (jpeg == null) println("aurabeat: Spotify cover could not be encoded")
                    sent?.isSuccess == true
                })
                made?.let { onCreated(SPOTIFY_PAGE_PREFIX + it.id, it.name) }
                notify(
                    when {
                        made == null -> getString(Res.string.spotify_playlist_failed)
                        !coverOk -> getString(Res.string.spotify_cover_failed)
                        else -> getString(Res.string.spotify_playlist_created, made.name)
                    },
                )
            } else {
                // YouTube takes 50 at creation; the rest go in after, as on Android.
                val ids = songs.map { it.videoId }.distinct()
                YtMusicRepository.createPlaylist(title, privacy, ids.take(50)).onSuccess { id ->
                    ids.drop(50).chunked(50).forEach { YtMusicRepository.addToPlaylist(id, it) }
                    onCreated("VL$id", title)
                }
            }
            onDismiss()
        }
    }