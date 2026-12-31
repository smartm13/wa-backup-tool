package io.github.smartm13.wabackup.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.PROVIDER_DRIVE
import io.github.smartm13.wabackup.app.data.PROVIDER_LOCAL
import io.github.smartm13.wabackup.app.data.StorageLocation
import io.github.smartm13.wabackup.app.data.VaultState
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.ChoiceCard
import io.github.smartm13.wabackup.app.ui.components.FolderBrowserDialog
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PathText
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import java.nio.file.Files
import java.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The location used last time, on either tool, if it still makes sense on this phone. */
internal suspend fun EngineSession.lastLocation(): StorageLocation? {
    val saved = settings.tool()
    return when (saved.defaultProvider) {
        PROVIDER_LOCAL -> {
            val folder = saved.defaultMasterDir.takeIf { it.isNotEmpty() } ?: return null
            // An imported path may belong to a drive of the old phone.
            val exists = withContext(Dispatchers.IO) { Files.isDirectory(Paths.get(folder)) }
            StorageLocation(PROVIDER_LOCAL, folder = folder.takeIf { exists })
        }
        PROVIDER_DRIVE -> {
            val known = vault.state.value == VaultState.OPEN && saved.defaultRcloneRemote in vault.listRemotes()
            if (known) StorageLocation(PROVIDER_DRIVE, saved.defaultRcloneRemote, saved.defaultMasterDir) else null
        }
        else -> null
    }
}

internal suspend fun EngineSession.rememberLocation(location: StorageLocation, shardMib: Int? = null) =
    settings.updateTool { current ->
        current.copy(
            defaultProvider = location.providerType,
            defaultMasterDir = location.folder.orEmpty(),
            defaultRcloneRemote = if (location.isLocal) current.defaultRcloneRemote else location.remoteName,
            defaultShardMib = shardMib ?: current.defaultShardMib,
        )
    }

/** Google Drive or a local volume, plus the folder that holds all backups. */
@Composable
internal fun LocationPicker(
    graph: AppGraph,
    session: EngineSession,
    location: StorageLocation?,
    onChange: (StorageLocation) -> Unit,
    onOpenConfig: () -> Unit,
) {
    val vault by session.vault.state.collectAsStateWithLifecycle()
    var remotes by remember { mutableStateOf<List<String>>(emptyList()) }
    var remotesError by remember { mutableStateOf<String?>(null) }
    var browsing by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(vault) {
        remotesError = null
        remotes = emptyList()
        if (vault == VaultState.OPEN) attempt({ remotesError = it }) { remotes = session.vault.listRemotes() }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val onDrive = location?.providerType == PROVIDER_DRIVE
        ChoiceCard(
            title = "Google Drive",
            supporting = "Uploads resume after a lost connection.",
            selected = onDrive,
            onSelect = {
                if (!onDrive) onChange(StorageLocation(PROVIDER_DRIVE, remotes.singleOrNull().orEmpty()))
            },
        ) {
            if (!onDrive) return@ChoiceCard
            val problem = remotesError
            when {
                problem != null -> Notice(problem, Tone.ERROR)
                vault == VaultState.LOCKED -> Notice("Your saved connection is locked.", Tone.WARNING) {
                    TextButton(onClick = onOpenConfig) { Text("Unlock in Config") }
                }
                vault == VaultState.CORRUPT -> Notice("Your saved connections are damaged.", Tone.ERROR) {
                    TextButton(onClick = onOpenConfig) { Text("Repair in Config") }
                }
                remotes.isEmpty() -> Notice("No Google Drive is connected yet.", Tone.ACTIVE) {
                    TextButton(onClick = onOpenConfig) { Text("Connect in Config") }
                }
                else -> {
                    remotes.forEach { name ->
                        FilterChip(
                            selected = location?.remoteName == name,
                            onClick = { onChange(StorageLocation(PROVIDER_DRIVE, name)) },
                            label = { Text(name) },
                        )
                    }
                    if (location?.remoteName.isNullOrEmpty()) {
                        SupportingText("Choose a connection.")
                    } else {
                        ChosenFolder(location, onBrowse = { browsing = true })
                    }
                }
            }
        }
        ChoiceCard(
            title = "Local storage",
            supporting = "Internal storage, SD card or USB drive.",
            selected = location?.isLocal == true,
            onSelect = { if (location?.isLocal != true) onChange(StorageLocation(PROVIDER_LOCAL)) },
        ) {
            if (location?.isLocal == true) ChosenFolder(location, onBrowse = { browsing = true })
        }
    }

    if (browsing && location != null) {
        val provider = remember(location.providerType, location.remoteName) { session.providers.at(location) }
        FolderBrowserDialog(
            title = "Backup folder",
            provider = provider,
            initialFolder = location.folder,
            volumes = remember { graph.permissions.storageVolumes() },
            onFolderChosen = {
                browsing = false
                onChange(location.copy(folder = it))
            },
            onDismiss = { browsing = false },
        )
    }
}

@Composable
private fun ChosenFolder(location: StorageLocation?, onBrowse: () -> Unit) {
    val folder = location?.folder
    if (folder == null) {
        SupportingText("Choose the folder that holds your backups.")
    } else {
        PathText(folder.ifEmpty { "My Drive" })
    }
    SecondaryButton(if (folder == null) "Choose folder" else "Change folder", onClick = onBrowse)
}
