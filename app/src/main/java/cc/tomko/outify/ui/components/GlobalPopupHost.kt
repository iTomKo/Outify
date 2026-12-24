package cc.tomko.outify.ui.components

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import cc.tomko.outify.R
import cc.tomko.outify.core.model.OutifyUri
import cc.tomko.outify.core.model.Track
import cc.tomko.outify.core.model.toOutifyUri
import cc.tomko.outify.reccobeats.PendingRecommendation
import cc.tomko.outify.ui.GlobalPopupController
import cc.tomko.outify.ui.PopupSpec
import cc.tomko.outify.ui.components.bottomsheet.account.AuthResultBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.artist.ArtistInfoBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.jam.JamManageBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.jam.JoinJamBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.permissions.BatteryOptimizationBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.permissions.NotificationPermissionBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.playback.LyricsBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.playback.PlaybackDevicesBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.playlist.AddToPlaylistBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.playlist.CreatePlaylistBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.playlist.PlaylistInfoBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.recommendation.RecommendationConfigBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.track.TrackInfoBottomSheet
import cc.tomko.outify.ui.components.bottomsheet.widget.AddToWidgetBottomSheet
import cc.tomko.outify.ui.components.navigation.Route
import cc.tomko.outify.ui.viewmodel.bottomsheet.AddToPlaylistViewModel
import cc.tomko.outify.ui.viewmodel.bottomsheet.AddToWidgetViewModel
import cc.tomko.outify.ui.viewmodel.bottomsheet.CreatePlaylistViewModel
import cc.tomko.outify.ui.viewmodel.bottomsheet.JamInfoViewModel
import cc.tomko.outify.ui.viewmodel.bottomsheet.LyricsViewModel
import cc.tomko.outify.ui.viewmodel.bottomsheet.PlaybackDevicesViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalPopupHost(
    backStack: NavBackStack<NavKey>,
    addToQueue: (OutifyUri) -> Unit,
    playNext: (OutifyUri) -> Unit,
    startRadio: (Track) -> Unit,
    openRadio: (Track) -> Unit,
    addToPlaylist: (Track) -> Unit,
    toggleLike: (OutifyUri) -> Unit,

    addToPlaylistViewModel: AddToPlaylistViewModel,
    createPlaylistViewModel: CreatePlaylistViewModel,
    playbackDevicesViewModel: PlaybackDevicesViewModel,
    addToWidgetViewModel: AddToWidgetViewModel,
) {
    val popups by GlobalPopupController.popups.collectAsState()
    val scope = rememberCoroutineScope()

    popups.forEach { popup ->
        when (popup) {
            is PopupSpec.TrackInfo -> {
                TrackInfoBottomSheet(
                    track = popup.track,
                    likedTrackIndex = popup.likedTrackIndex,
                    isLiked = popup.isLiked,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                    onArtworkClick = {
                        val albumUri = popup.track.album?.uri
                        if (albumUri != null) {
                            backStack.add(Route.AlbumScreen(albumUri))
                        } else {
                            backStack.add(Route.TrackScreen(popup.track.uri))
                        }
                        popup.action?.invoke()
                    },
                    onArtistClick = { artist ->
                        backStack.add(Route.ArtistScreen(artist.uri))
                        popup.action?.invoke()
                    },
                    onOpenAlbum = {
                        val albumUri = popup.track.album?.uri
                        if (albumUri != null) {
                            backStack.add(Route.AlbumScreen(albumUri))
                        } else {
                            backStack.add(Route.TrackScreen(popup.track.uri))
                        }
                        popup.action?.invoke()
                    },
                    onOpenArtist = {
                        backStack.add(Route.ArtistScreen(popup.track.artists.first().uri))
                        popup.action?.invoke()
                    },
                    onAddToQueue = { addToQueue(popup.track.toOutifyUri()) },
                    onPlayNext = { playNext(popup.track.toOutifyUri()) },
                    onAddToPlaylist = { addToPlaylist(popup.track) },
                    onToggleLike = { toggleLike(popup.track.toOutifyUri()) },
                    onStartRadio = { startRadio(popup.track) },
                    onUseAsRecommendationSeed = {
                        scope.launch {
                            GlobalPopupController.show(PopupSpec.TrackRecommendation(listOf(popup.track)))
                        }
                    },
                    onOpenRadio = {
                        openRadio(popup.track)
                        popup.action?.invoke()
                    },
                    onScrollToLiked = {
                        scope.launch {
                            popup.action?.invoke()
                            backStack.add(
                                Route.LikedScreen(
                                    scrollToIndex = popup.likedTrackIndex ?: -1
                                )
                            )
                            GlobalPopupController.dismiss(popup.id)
                        }
                    },
                    onAddToWidget = {
                        scope.launch {
                            GlobalPopupController.show(PopupSpec.AddToWidgetInfo(popup.track))
                        }
                    }
                )
            }

            is PopupSpec.Lyrics -> {
                val lyricsViewModel: LyricsViewModel = hiltViewModel()

                LaunchedEffect(popup.id) {
                    lyricsViewModel.loadLyrics(popup.track, popup.shouldFollowCurrentTrack)
                }

                LyricsBottomSheet(
                    viewModel = lyricsViewModel,
                    onDismissRequest = { GlobalPopupController.dismiss(popup.id) },
                    onPlayPause = { lyricsViewModel.playPause() },
                    onSkipNext = { lyricsViewModel.skipNext() },
                    onSkipPrevious = { lyricsViewModel.skipPrevious() },
                    onSeek = { lyricsViewModel.seekTo(it) },
                    onSeekToTimestamp = { timestamp ->
                        lyricsViewModel.seekTo(timestamp)
                    },
                )
            }

            is PopupSpec.TrackRecommendation -> {
                RecommendationConfigBottomSheet(
                    seeds = popup.seed,
                    onSubmit = { config ->
                        PendingRecommendation.config = config
                        PendingRecommendation.seedIds = popup.seed.map { it.id }
                        GlobalPopupController.dismiss(popup.id)
                        backStack.add(Route.RecommendationsScreen)
                    },
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.AddToWidgetInfo -> {
                AddToWidgetBottomSheet(
                    track = popup.track,
                    viewModel = addToWidgetViewModel,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.PlaylistInfo -> {
                PlaylistInfoBottomSheet(
                    playlist = popup.playlist,
                    artworkUrl = popup.artworkUrl,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                    onOpenPlaylist = {
                        backStack.add(Route.PlaylistScreen(popup.playlist.uri))
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onOpenCreator = {
                        backStack.add(
                            Route.ProfileScreen(
                                popup.playlist.uri.substringBefore(":").let { "spotify:user:$it" })
                        )
                        GlobalPopupController.dismiss(popup.id)
                    },

                    onAddToQueue = { addToQueue(popup.playlist.toOutifyUri()) },
                    onPlayNext = { playNext(popup.playlist.toOutifyUri()) },
                    onToggleLike = { toggleLike(popup.playlist.toOutifyUri()) },
                )
            }

            is PopupSpec.ArtistInfo -> {
                ArtistInfoBottomSheet(
                    artist = popup.artist,
                    isSaved = popup.isSaved,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                    onToggleSave = {
                        popup.onToggleSave?.invoke()
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onAddToQueue = { addToQueue(popup.artist.toOutifyUri()) },
                    onPlayNext = { playNext(popup.artist.toOutifyUri()) },
                    onOpenArtist = {
                        backStack.add(Route.ArtistScreen(popup.artist.uri))
                        GlobalPopupController.dismiss(popup.id)
                    },
                )
            }

            is PopupSpec.AuthResult -> {
                AuthResultBottomSheet(
                    isSuccess = popup.isSuccess,
                    message = popup.message ?: stringResource(
                        if (popup.isSuccess) R.string.toast_login_success else R.string.toast_login_failed
                    ),
                    errorDetails = popup.errorDetails,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                        popup.onDismiss?.invoke()
                    },
                )
            }

            is PopupSpec.AddToPlaylist -> {
                AddToPlaylistBottomSheet(
                    viewModel = addToPlaylistViewModel,
                    tracks = popup.tracks,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                    }
                )
            }

            is PopupSpec.CreatePlaylist -> {
                CreatePlaylistBottomSheet(
                    viewModel = createPlaylistViewModel,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onCreated = { },
                )
            }

            is PopupSpec.ModifyPlaylist -> {
                CreatePlaylistBottomSheet(
                    viewModel = createPlaylistViewModel,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onCreated = { },
                    playlistId = popup.playlistId,
                    initialName = popup.name,
                    initialDescription = popup.description,
                    initialPublic = popup.public,
                    initialCollaborative = popup.collaborative,
                    canEditMetadata = popup.canEditMetadata,
                    canModifyPermissions = popup.canModifyPermissions,
                )
            }

            is PopupSpec.PlaybackDevices -> {
                PlaybackDevicesBottomSheet(
                    viewModel = playbackDevicesViewModel,
                    onDismiss = {
                        GlobalPopupController.dismiss(popup.id)
                    }
                )
            }

            is PopupSpec.Jam -> {
                JamManageBottomSheet(
                    viewModel = playbackDevicesViewModel,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.JamJoin -> {
                val jamInfoViewModel: JamInfoViewModel = hiltViewModel(key = popup.id)
                val joinSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                JoinJamBottomSheet(
                    viewModel = jamInfoViewModel,
                    jamToken = popup.token,
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                    onJoin = {
                        scope.launch {
                            if (jamInfoViewModel.join(popup.token, it) &&
                                GlobalPopupController.popups.value.any { current -> current.id == popup.id }
                            ) {
                                joinSheetState.hide()
                                GlobalPopupController.replace(popup.id, PopupSpec.Jam())
                            }
                        }
                    },
                    sheetState = joinSheetState,
                )
            }

            is PopupSpec.PlaybackLimited -> {
                AlertDialog(
                    onDismissRequest = { GlobalPopupController.dismiss(popup.id) },
                    title = { Text(stringResource(R.string.playback_limited_title)) },
                    text = { Text(stringResource(R.string.playback_limited_message)) },
                    confirmButton = {
                        TextButton(onClick = { GlobalPopupController.dismiss(popup.id) }) {
                            Text(stringResource(android.R.string.ok))
                        }
                    },
                )
            }

            is PopupSpec.NotificationPermission -> {
                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { }
                NotificationPermissionBottomSheet(
                    onAllow = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.BatteryOptimization -> {
                val context = LocalContext.current
                val batteryLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { }
                BatteryOptimizationBottomSheet(
                    onAllow = {
                        val intent =
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                        batteryLauncher.launch(intent)
                        GlobalPopupController.dismiss(popup.id)
                    },
                    onDismiss = { GlobalPopupController.dismiss(popup.id) },
                )
            }

            is PopupSpec.CreateFolder,
            is PopupSpec.EditFolder -> {
                // Handled locally in LibraryScreen
            }
        }
    }
}
