package cc.tomko.outify.ui.screens.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import cc.tomko.outify.R
import cc.tomko.outify.soloist.SoloistManager
import cc.tomko.outify.ui.components.bottomsheet.soloist.SoloistSetupBottomSheet
import cc.tomko.outify.ui.components.PreferenceEntry
import cc.tomko.outify.ui.components.SettingsSection
import cc.tomko.outify.ui.components.SwitchPreferenceEntry

/** Settings for running Spotify Soloist as the phone's player. */
@Composable
fun SoloistSettingsSection() {
    val state by SoloistManager.state.collectAsState()
    var showGuide by remember { mutableStateOf(false) }
    if (showGuide) SoloistSetupBottomSheet(onDismiss = { showGuide = false })

    val status = when {
        !state.supported -> stringResource(R.string.soloist_unsupported)
        !state.enabled -> stringResource(R.string.soloist_status_off)
        !state.hasKey -> stringResource(R.string.soloist_status_no_key)
        state.error != null && !state.running -> stringResource(R.string.soloist_status_error, state.error!!)
        state.downloading -> stringResource(R.string.soloist_status_downloading) +
            (state.downloadProgress?.let { " ${(it * 100).toInt()} %" } ?: "")
        !state.running -> stringResource(R.string.soloist_status_starting)
        !state.loggedIn -> stringResource(R.string.soloist_status_waiting)
        else -> stringResource(R.string.soloist_status_ready, state.deviceName)
    }

    SettingsSection(
        title = stringResource(R.string.soloist_section),
        icon = Icons.Default.Speaker
    ) {
        entry {
            SwitchPreferenceEntry(
                title = { Text(stringResource(R.string.soloist_enable)) },
                description = stringResource(R.string.soloist_enable_desc),
                icon = { Icon(Icons.Default.Speaker, contentDescription = null) },
                onCheckedChange = {
                    // Without a key or account, the guide walks through the rest.
                    if (it && (!state.hasKey || !state.loggedIn)) showGuide = true
                    if (it && !state.hasKey) return@SwitchPreferenceEntry
                    SoloistManager.setEnabled(it)
                },
                isChecked = state.enabled,
                isEnabled = state.supported,
            )
        }
        if (state.supported) {
            entry {
                PreferenceEntry(
                    title = { Text(stringResource(R.string.soloist_guide)) },
                    description = stringResource(R.string.soloist_guide_desc),
                    icon = { Icon(Icons.AutoMirrored.Filled.MenuBook, contentDescription = null) },
                    onClick = { showGuide = true },
                )
            }
            entry {
                // Never shown in full: the key is a secret. Edited in the guide.
                val key = SoloistManager.key()
                PreferenceEntry(
                    title = { Text(stringResource(R.string.soloist_key)) },
                    description = if (key.isBlank()) stringResource(R.string.soloist_status_no_key)
                    else key.take(5) + "••••" + key.takeLast(4),
                    icon = { Icon(Icons.Default.Key, contentDescription = null) },
                    onClick = { showGuide = true },
                )
            }
            entry {
                PreferenceEntry(
                    title = { Text(stringResource(R.string.soloist_status)) },
                    description = status,
                    icon = { Icon(Icons.Default.Info, contentDescription = null) },
                )
            }
            if (state.enabled && state.running && !state.loggedIn) {
                entry {
                    PreferenceEntry(
                        title = { Text(stringResource(R.string.soloist_pair)) },
                        description = stringResource(R.string.soloist_pair_desc),
                        icon = { Icon(Icons.Default.Link, contentDescription = null) },
                        onClick = { showGuide = true },
                    )
                }
            }
        }
    }
}
