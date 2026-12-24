package cc.tomko.outify.ui.screens.settings

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import cc.tomko.outify.R
import cc.tomko.outify.data.repository.SettingsRepository
import cc.tomko.outify.playback.OfflineDownloadManager
import cc.tomko.outify.playback.OfflineNative
import cc.tomko.outify.playback.model.Bitrate
import cc.tomko.outify.ui.components.DropdownOption
import cc.tomko.outify.ui.components.DropdownPreferenceEntry
import cc.tomko.outify.ui.components.PreferenceEntry
import cc.tomko.outify.ui.components.SettingsScaffold
import cc.tomko.outify.ui.components.SettingsSection
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class StorageUsage(val used: Long, val free: Long, val tracks: Int)

@HiltViewModel
class OfflineStorageViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: OfflineDownloadManager,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {
    private val mutableUsage = MutableStateFlow<StorageUsage?>(null)
    val usage = mutableUsage.asStateFlow()

    val downloadBitrate = settingsRepository.offlineDownloadBitrate
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), Bitrate.KBPS320)

    init {
        // Reload on open, and whenever a download finishes or is removed
        viewModelScope.launch {
            downloads.states
                .map { states -> states.filterValues { it.downloaded }.keys }
                .distinctUntilChanged()
                .collect { load() }
        }
    }

    private suspend fun load() {
        mutableUsage.value = withContext(Dispatchers.IO) {
            StorageUsage(
                used = OfflineNative.nativeStorageBytes(),
                free = context.filesDir.usableSpace,
                tracks = OfflineNative.nativeListDownloads().size,
            )
        }
    }

    fun setDownloadBitrate(bitrate: Bitrate) {
        viewModelScope.launch {
            settingsRepository.setOfflineDownloadBitrate(bitrate)
        }
    }

    fun removeAll() {
        viewModelScope.launch {
            // Entries may be "uri<TAB>size<TAB>...", so keep only the URI
            val uris = withContext(Dispatchers.IO) {
                OfflineNative.nativeListDownloads().map { it.substringBefore('\t') }
            }
            uris.forEach { downloads.remove(it) }
            load()
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OfflineStorageScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: OfflineStorageViewModel = hiltViewModel(),
) {
    val downloadBitrate by viewModel.downloadBitrate.collectAsStateWithLifecycle()

    val usage by viewModel.usage.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf(false) }
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    SettingsScaffold(
        title = "Offline storage",
        onNavigateBack = onNavigateBack,
        modifier = modifier
    ) {
        val current = usage
        if (current == null) {
            item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    LoadingIndicator()
                }
            }
        } else {
            item {
                SettingsSection(title = "Settings", icon = Icons.Default.DownloadForOffline) {
                    entry {
                        DropdownPreferenceEntry(
                            title = { Text(stringResource(R.string.settings_bitrate)) },
                            description = stringResource(R.string.settings_bitrate_offline_desc),
                            icon = { Icon(Icons.Default.HighQuality, contentDescription = null) },
                            options = listOf(
                                DropdownOption(
                                    Bitrate.KBPS320,
                                    stringResource(
                                        R.string.settings_bitrate_value, 320,
                                        stringResource(R.string.bitrate_very_high)
                                    )
                                ),
                                DropdownOption(
                                    Bitrate.KBPS160,
                                    stringResource(
                                        R.string.settings_bitrate_value, 160,
                                        stringResource(R.string.bitrate_high)
                                    )
                                ),
                                DropdownOption(
                                    Bitrate.KBPS96,
                                    stringResource(
                                        cc.tomko.outify.R.string.settings_bitrate_value, 96,
                                        stringResource(R.string.bitrate_normal)
                                    )
                                ),
                            ),
                            selectedValue = downloadBitrate,
                            onValueChange = { viewModel.setDownloadBitrate(it) }
                        )
                    }
                }
            }

            item {
                SettingsSection(title = "Storage", icon = Icons.Default.Storage) {
                    entry {
                        PreferenceEntry(
                            title = { Text("Space used") },
                            description = "${size(current.used)} used, ${size(current.free)} free",
                            icon = { Icon(Icons.Default.Storage, contentDescription = null) }
                        )
                    }
                    entry {
                        val total = current.used + current.free
                        LinearWavyProgressIndicator(
                            progress = { if (total > 0) current.used.toFloat() / total else 0f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 14.dp)
                        )
                    }
                    entry {
                        PreferenceEntry(
                            title = { Text("Downloaded tracks") },
                            description = current.tracks.toString(),
                            icon = { Icon(Icons.Default.DownloadDone, contentDescription = null) }
                        )
                    }
                }
            }

            if (current.tracks > 0) {
                item {
                    SettingsSection(title = "Manage", icon = Icons.Default.DownloadForOffline) {
                        entry {
                            PreferenceEntry(
                                title = { Text("Remove all downloads") },
                                description = "Frees up ${size(current.used)}",
                                icon = { Icon(Icons.Default.Delete, contentDescription = null) },
                                onClick = { confirm = true }
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Remove all downloads?") },
            text = { Text("You'll need to download these tracks again to play them offline.") },
            confirmButton = {
                TextButton(onClick = { confirm = false; viewModel.removeAll() }) { Text("Remove all") }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text("Cancel") }
            },
        )
    }
}