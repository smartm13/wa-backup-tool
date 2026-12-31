package io.github.smartm13.wabackup.app.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.SdStorage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.smartm13.wabackup.app.data.PROVIDER_LOCAL
import io.github.smartm13.wabackup.app.data.StorageVolumeInfo
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import kotlinx.coroutines.launch

/** Shown for local storage above the volumes; never a folder that can be chosen. */
private const val VOLUME_LIST = ""

private sealed interface Listing {
    data object Loading : Listing
    data class Failed(val message: String) : Listing
    data class Loaded(val folders: List<String>) : Listing
}

/**
 * Full-screen folder picker for any [StorageProvider]: open, go up, create a folder, use this folder.
 *
 * @param volumes local volumes; the browser cannot go above them. Ignored for Drive.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderBrowserDialog(
    title: String,
    provider: StorageProvider,
    initialFolder: String?,
    volumes: List<StorageVolumeInfo>,
    onFolderChosen: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val isLocal = provider.providerType == PROVIDER_LOCAL
    val scope = rememberCoroutineScope()
    var folder by rememberSaveable { mutableStateOf(initialFolder ?: if (isLocal) VOLUME_LIST else "") }
    var listing by remember { mutableStateOf<Listing>(Listing.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    var naming by rememberSaveable { mutableStateOf(false) }
    var createError by remember { mutableStateOf<String?>(null) }

    val atVolumeList = isLocal && folder == VOLUME_LIST
    val atRoot = if (isLocal) atVolumeList else folder.isEmpty()

    fun goUp() {
        createError = null
        folder = when {
            isLocal && volumes.any { it.path == folder } -> VOLUME_LIST
            isLocal -> folder.substringBeforeLast('/', VOLUME_LIST)
            else -> folder.substringBeforeLast('/', "")
        }
    }

    LaunchedEffect(folder, reload) {
        if (atVolumeList) return@LaunchedEffect
        listing = Listing.Loading
        listing = try {
            Listing.Loaded(provider.listDirs(folder))
        } catch (e: StorageProviderException) {
            Listing.Failed(e.message ?: "Could not list this folder")
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BackHandler(enabled = !atRoot) { goUp() }
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = { Text(title) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, contentDescription = "Close") }
                    },
                )
            },
            bottomBar = {
                Column(
                    Modifier.navigationBarsPadding().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val usable = !atVolumeList && listing is Listing.Loaded
                    OutlinedButton(
                        onClick = { naming = true },
                        enabled = usable,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.CreateNewFolder, contentDescription = null, Modifier.padding(end = 8.dp))
                        Text("Create folder")
                    }
                    PrimaryButton("Use this folder", onClick = { onFolderChosen(folder) }, enabled = usable)
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::goUp, enabled = !atRoot) {
                        Icon(Icons.Outlined.ArrowUpward, contentDescription = "Up one level")
                    }
                    PathText(
                        when {
                            atVolumeList -> "Choose a storage volume"
                            folder.isEmpty() -> "My Drive"
                            else -> folder
                        },
                    )
                }
                createError?.let { Notice(it, Tone.ERROR, Modifier.padding(16.dp)) }
                if (atVolumeList) {
                    volumes.forEach { volume ->
                        ListItem(
                            headlineContent = { Text(volume.label) },
                            supportingContent = { Text(volume.path) },
                            leadingContent = { Icon(Icons.Outlined.SdStorage, contentDescription = null) },
                            modifier = Modifier.clickable { folder = volume.path },
                        )
                    }
                } else {
                    when (val current = listing) {
                        Listing.Loading -> LoadingRow("Loading folders…", Modifier.padding(16.dp))
                        is Listing.Failed -> Notice(current.message, Tone.ERROR, Modifier.padding(16.dp)) {
                            TextButton(onClick = { reload++ }) { Text("Retry") }
                        }
                        is Listing.Loaded -> FolderList(current.folders) { name ->
                            createError = null
                            folder = provider.join(folder, name)
                        }
                    }
                }
            }
        }
    }

    if (naming) {
        NewFolderDialog(
            onDismiss = { naming = false },
            onCreate = { name ->
                naming = false
                scope.launch {
                    val created = provider.join(folder, name)
                    try {
                        provider.ensureDir(created)
                        createError = null
                        folder = created
                    } catch (e: StorageProviderException) {
                        createError = e.message ?: "Could not create the folder"
                    }
                }
            },
        )
    }
}

@Composable
private fun FolderList(folders: List<String>, onOpen: (String) -> Unit) {
    if (folders.isEmpty()) {
        SupportingText("No folders here yet.", Modifier.padding(16.dp))
        return
    }
    LazyColumn {
        items(folders, key = { it }) { name ->
            ListItem(
                headlineContent = { Text(name) },
                leadingContent = { Icon(Icons.Outlined.Folder, contentDescription = null) },
                modifier = Modifier.clickable { onOpen(name) },
            )
        }
    }
}

@Composable
private fun NewFolderDialog(onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("WhatsAppBackups") }
    val trimmed = name.trim()
    val valid = trimmed.isNotEmpty() && trimmed != "." && trimmed != ".." && '/' !in trimmed && '\\' !in trimmed
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New folder") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Folder name") },
                singleLine = true,
                isError = !valid,
            )
        },
        confirmButton = { TextButton(onClick = { onCreate(trimmed) }, enabled = valid) { Text("Create") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
