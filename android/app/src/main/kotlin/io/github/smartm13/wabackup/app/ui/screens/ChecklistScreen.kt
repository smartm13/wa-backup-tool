package io.github.smartm13.wabackup.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.ExistingFolders
import io.github.smartm13.wabackup.app.data.PermissionHelper
import io.github.smartm13.wabackup.app.data.WHATSAPP_BUSINESS_DESTINATION
import io.github.smartm13.wabackup.app.data.WHATSAPP_BUSINESS_PACKAGE
import io.github.smartm13.wabackup.app.data.WHATSAPP_DESTINATION
import io.github.smartm13.wabackup.app.data.whatsAppPackageFor
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.ConfirmationCheckbox
import io.github.smartm13.wabackup.app.ui.components.DetailScaffold
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PathText
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SectionCard
import io.github.smartm13.wabackup.app.ui.components.StatusPill
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.formatMtimeNs
import io.github.smartm13.wabackup.engine.api.JobStatus
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val STEP_COUNT = 5

/** What a finished or running restore means for the checklist. */
private class RestoreContext(
    val finalFolder: String,
    /** Where the files are now, if they still have to be moved to [finalFolder]. */
    val waitingIn: String?,
    val completed: Boolean,
)

/**
 * The five steps for importing restored chats without Google Drive. Ticks are saved per restore job, or
 * under `general` when opened from Home. The app never ticks a step itself: it cannot see into WhatsApp.
 */
@Composable
fun ChecklistScreen(
    graph: AppGraph,
    session: EngineSession,
    jobId: String?,
    onBack: () -> Unit,
    onOpenJob: (String) -> Unit,
) {
    val prefs by session.settings.prefs.collectAsStateWithLifecycle()
    val writer = screenViewModel { PrefsWriter(session) }
    val restore by produceState<RestoreContext?>(null, jobId) {
        if (jobId != null) attempt({ }) { value = loadRestore(session, jobId) }
    }
    val finalFolder = restore?.finalFolder ?: remember { defaultFinalFolder(graph.permissions) }
    val whatsAppPackage = whatsAppPackageFor(finalFolder)
    val prefix = "${jobId ?: "general"}/step"
    val done = (1..STEP_COUNT).count { prefs.checklistState["$prefix$it"] == true }

    @Composable
    fun Step(number: Int, title: String, confirmation: String, content: @Composable () -> Unit) {
        val key = "$prefix$number"
        val checked = prefs.checklistState[key] == true
        SectionCard(
            title = "$number. $title",
            trailing = if (checked) ({ StatusPill("Done", Tone.VERIFIED) }) else null,
        ) {
            content()
            ConfirmationCheckbox(confirmation, checked, { on ->
                writer.update { it.copy(checklistState = it.checklistState + (key to on)) }
            })
        }
    }

    DetailScaffold(
        title = "WhatsApp restore checklist",
        subtitle = "$done of $STEP_COUNT done",
        onBack = onBack,
        actions = {
            if (done > 0) {
                TextButton(
                    onClick = {
                        writer.update { prefs ->
                            prefs.copy(checklistState = prefs.checklistState.filterKeys { !it.startsWith(prefix) })
                        }
                    },
                ) { Text("Reset") }
            }
        },
    ) {
        SupportingText(
            "These steps make WhatsApp use the backup on this phone instead of Google Drive. WhatsApp's screens differ " +
                "between versions, so the wording may not match exactly.",
        )

        Step(1, "Prepare WhatsApp", "WhatsApp is installed, was opened once, and is now stopped.") {
            Text("Install WhatsApp, open it once until you see the language selection, then force-stop it from App info.")
            Notice(
                "Clearing WhatsApp's storage or uninstalling it deletes files that were already restored. Only do that before restoring.",
                Tone.WARNING,
            )
            SecondaryButton("Open WhatsApp App info", onClick = { graph.permissions.openWhatsAppAppInfo(whatsAppPackage) })
        }

        Step(2, "Check the files are in the final folder", "The files are in the final folder.") {
            Text("Backups, Databases and Media must be directly inside:")
            PathText(finalFolder)
            restore?.let { current ->
                if (!current.completed) Notice("The restore has not finished yet.", Tone.WARNING)
                if (current.waitingIn != null) {
                    Notice("The files are still in ${current.waitingIn} and have to be moved first.", Tone.WARNING)
                }
                if (jobId != null) TextButton(onClick = { onOpenJob(jobId) }) { Text("View restore") }
            }
            FinalFolderCheck(finalFolder)
        }

        Step(3, "Allow permissions (recommended)", "I reviewed WhatsApp's permissions.") {
            Text("In App info, open Permissions and allow Photos and videos, Music and audio, Contacts and Notifications.")
            SecondaryButton("Open WhatsApp App info", onClick = { graph.permissions.openWhatsAppAppInfo(whatsAppPackage) })
        }

        Step(4, "Sign in online, then restore offline", "WhatsApp found the local backup and I tapped Restore.") {
            Text(
                "a) With the internet on, open WhatsApp and verify your phone number.\n" +
                    "b) Stop when it looks for backups or offers Google Drive.\n" +
                    "c) Turn on Airplane mode and make sure Wi-Fi is off too.\n" +
                    "d) Continue or skip Google Drive. WhatsApp should now offer the local backup. Check its date and tap Restore.",
            )
            SecondaryButton("Open Airplane mode settings", onClick = graph.permissions::openAirplaneModeSettings)
        }

        Step(5, "Reconnect and confirm", "I can see my chats and have opened several photos and videos.") {
            Text(
                "Turn Airplane mode off when WhatsApp asks to verify the backup or needs the internet, then tap Retry or Next. " +
                    "Keep your backup until you have checked your chats and some media.",
            )
            SecondaryButton("Open Airplane mode settings", onClick = graph.permissions::openAirplaneModeSettings)
            SupportingText(
                "No local backup offered? Check that the folder above matches your app (WhatsApp or WhatsApp Business), that " +
                    "Databases contains a msgstore file, and that you use the same phone number.",
            )
        }

        if (done == STEP_COUNT) {
            Notice("You confirmed every step. Keep the backup for a while anyway.", Tone.VERIFIED, title = "WhatsApp recovery confirmed by you")
        }
    }
}

private sealed interface FolderCheck {
    data object NoDatabase : FolderCheck
    class Found(val name: String, val modifiedNs: Long) : FolderCheck
}

@Composable
private fun FinalFolderCheck(folder: String) {
    val scope = rememberCoroutineScope()
    var result by remember(folder) { mutableStateOf<FolderCheck?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SecondaryButton("Check final folder", onClick = { scope.launch { result = findDatabase(folder) } })
    }
    when (val found = result) {
        null -> Unit
        FolderCheck.NoDatabase -> Notice("No chat database was found in Databases.", Tone.ERROR)
        is FolderCheck.Found -> {
            Text("Newest chat database", style = MaterialTheme.typography.titleSmall)
            PathText("Databases/${found.name}")
            SupportingText("From ${formatMtimeNs(found.modifiedNs)}. This checks only that it is there, not its contents.")
        }
    }
}

private suspend fun findDatabase(folder: String): FolderCheck = withContext(Dispatchers.IO) {
    File(folder, "Databases").listFiles { file -> file.isFile && file.name.startsWith("msgstore") }
        ?.maxByOrNull { it.lastModified() }
        ?.let { FolderCheck.Found(it.name, TimeUnit.MILLISECONDS.toNanos(it.lastModified())) }
        ?: FolderCheck.NoDatabase
}

private suspend fun loadRestore(session: EngineSession, jobId: String): RestoreContext? {
    val job = session.jobs.job(jobId) ?: return null
    val finalFolder = session.jobs.restoreExtras(jobId).finalDestination.ifEmpty { WHATSAPP_DESTINATION }
    val elsewhere = withContext(Dispatchers.IO) { !ExistingFolders.overlaps(job.localPath, finalFolder) }
    return RestoreContext(finalFolder, job.localPath.takeIf { elsewhere }, job.status == JobStatus.COMPLETED)
}

/** Without a restore to go by, the only installed variant is the best guess. */
private fun defaultFinalFolder(permissions: PermissionHelper): String {
    val onlyBusiness = permissions.isInstalled(WHATSAPP_BUSINESS_PACKAGE) && !permissions.isInstalled("com.whatsapp")
    return if (onlyBusiness) WHATSAPP_BUSINESS_DESTINATION else WHATSAPP_DESTINATION
}
