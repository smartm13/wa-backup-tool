package io.github.smartm13.wabackup.app.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.smartm13.wabackup.app.data.AppUpdater
import io.github.smartm13.wabackup.app.data.UpdateStatus
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.ConfirmDialog
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PrimaryButton
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.formatBytePair
import io.github.smartm13.wabackup.app.ui.theme.MetricTextStyle
import java.io.File

/** The next step towards installing an update. Shows nothing if there is no update. */
@Composable
internal fun UpdateActions(graph: AppGraph, status: UpdateStatus) {
    val context = LocalContext.current
    val updater = graph.appUpdater
    val transfer by graph.transfers.state.collectAsStateWithLifecycle()
    var installWhenReady by remember { mutableStateOf(false) }
    var installerMissing by remember { mutableStateOf(false) }
    var askingToAllow by rememberSaveable { mutableStateOf(false) }

    fun install(apk: File) {
        when {
            !apk.isFile -> updater.checkNow() // Android has cleared the cache, so it has to be downloaded again.
            !launchInstaller(context, apk) -> installerMissing = true
        }
    }

    fun proceed() {
        when (val current = updater.status.value) {
            is UpdateStatus.Available -> {
                installWhenReady = true
                updater.downloadUpdate()
            }
            is UpdateStatus.ReadyToInstall -> install(current.apkPath.toFile())
            else -> Unit
        }
    }

    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (AppUpdater.canRequestPackageInstalls(context)) proceed()
    }
    // Asked before the download: Android may stop the app when this is switched on.
    val onStart = { if (AppUpdater.canRequestPackageInstalls(context)) proceed() else askingToAllow = true }

    LaunchedEffect(status) {
        if (status is UpdateStatus.ReadyToInstall && installWhenReady) {
            installWhenReady = false
            // A transfer may have been started during the download.
            if (!graph.transfers.state.value.running) install(status.apkPath.toFile())
        } else if (status is UpdateStatus.Available && status.downloadError != null) {
            installWhenReady = false
        }
    }

    when (status) {
        is UpdateStatus.Available -> {
            status.downloadError?.let { Notice(it, Tone.ERROR, title = "The update could not be downloaded") }
            PrimaryButton("Download & install", onClick = onStart, enabled = !transfer.running)
        }
        is UpdateStatus.Downloading -> {
            LinearProgressIndicator(
                progress = {
                    if (status.totalBytes <= 0) 0f else (status.downloadedBytes.toFloat() / status.totalBytes).coerceIn(0f, 1f)
                },
                modifier = Modifier.fillMaxWidth().height(8.dp),
            )
            Text(formatBytePair(status.downloadedBytes, status.totalBytes), style = MetricTextStyle)
        }
        is UpdateStatus.ReadyToInstall -> PrimaryButton("Install now", onClick = onStart, enabled = !transfer.running)
        else -> return
    }
    if (transfer.running) SupportingText("Installing closes the app, so wait until the current transfer has finished.")
    if (installerMissing) {
        Notice("Download the APK from GitHub instead.", Tone.ERROR, title = "Android's installer could not be opened")
    }

    if (askingToAllow) {
        ConfirmDialog(
            title = "Allow this app to install updates",
            text = "Android asks for this once. On the next screen, switch on “Allow from this source”, then come back. " +
                "If the app closes, open it again and continue from there.",
            confirmLabel = "Open settings",
            onConfirm = {
                askingToAllow = false
                try {
                    settings.launch(AppUpdater.unknownSourcesSettingsIntent(context))
                } catch (_: ActivityNotFoundException) {
                    installerMissing = true
                }
            },
            onDismiss = { askingToAllow = false },
        )
    }
}

private fun launchInstaller(context: Context, apk: File): Boolean = try {
    context.startActivity(AppUpdater.buildInstallIntent(context, apk))
    true
} catch (_: ActivityNotFoundException) {
    false
}
