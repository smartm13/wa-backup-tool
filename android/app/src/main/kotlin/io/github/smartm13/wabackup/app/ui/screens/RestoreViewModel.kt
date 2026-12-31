package io.github.smartm13.wabackup.app.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.ExistingFolders
import io.github.smartm13.wabackup.app.data.FolderChange
import io.github.smartm13.wabackup.app.data.FolderContents
import io.github.smartm13.wabackup.app.data.ProbeResult
import io.github.smartm13.wabackup.app.data.StorageLocation
import io.github.smartm13.wabackup.app.data.stagingDestination
import io.github.smartm13.wabackup.app.data.whatsAppDestinationFor
import io.github.smartm13.wabackup.app.data.whatsAppFolderName
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobSummary
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.MergePreview
import io.github.smartm13.wabackup.engine.api.MergeStrategy
import io.github.smartm13.wabackup.engine.api.RestoreJobRequest
import io.github.smartm13.wabackup.format.BackupState
import io.github.smartm13.wabackup.format.BackupSummary
import io.github.smartm13.wabackup.format.DEFAULT_SHARD_BYTES
import io.github.smartm13.wabackup.format.SpaceCheck
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MIB = 1024L * 1024
private const val REMOTE_MARGIN_BYTES = 100 * MIB
private const val LOCAL_MARGIN_BYTES = 50 * MIB

internal enum class RestoreStep { BACKUP, DESTINATION, MERGE_PREVIEW, REVIEW }

internal enum class DestinationMode { DIRECT, CUSTOM, STAGING }

internal enum class ExistingChoice { MERGE, MOVE_ASIDE, DELETE }

internal data class RestoreUiState(
    val step: RestoreStep = RestoreStep.BACKUP,

    val location: StorageLocation? = null,
    val choosingLocation: Boolean = true,
    val loadingBackups: Boolean = false,
    /** `null` until a folder was read successfully. */
    val backups: List<BackupSummary>? = null,
    val backupsError: String? = null,
    val backup: BackupSummary? = null,

    val mode: DestinationMode? = null,
    val customFolder: String? = null,
    val probing: Boolean = false,
    val directProbe: ProbeResult? = null,
    /** Direct writing failed and Staging was selected instead. */
    val stagingFallback: Boolean = false,
    val checkingFolder: Boolean = false,
    val destinationError: String? = null,

    /** What is in the destination now; `null` if there are no files. */
    val existing: FolderContents? = null,
    val askAboutExisting: Boolean = false,
    val existingChoice: ExistingChoice? = null,
    val moveTarget: String? = null,

    val previewLoading: Boolean = false,
    val preview: MergePreview? = null,
    val previewError: String? = null,
    val strategy: MergeStrategy? = null,
    /** Something changed after the user reviewed it. */
    val changedNotice: String? = null,

    val checkingSpace: Boolean = false,
    val space: List<SpaceCheck> = emptyList(),
    val spaceError: String? = null,
    val confirmsDelete: Boolean = false,
    val confirmsDatabase: Boolean = false,

    val submitting: Boolean = false,
    val submitError: String? = null,
    val startedJobId: String? = null,
) {
    /** The folder that will hold `Databases/`, `Media/` and so on. */
    val destination: String?
        get() {
            val variant = backup?.whatsappVariant ?: return null
            return when (mode) {
                null -> null
                DestinationMode.DIRECT -> whatsAppDestinationFor(variant)
                DestinationMode.STAGING -> stagingDestination(backup.backupId, variant)
                DestinationMode.CUSTOM -> customFolder?.trimEnd('/')?.let { folder ->
                    val leaf = whatsAppFolderName(variant)
                    if (folder.substringAfterLast('/') == leaf) folder else "$folder/$leaf"
                }
            }
        }

    /** Newer database files on this phone that the chosen strategy keeps or replaces. */
    val databasesAtStake: List<String>
        get() = if (existingChoice == ExistingChoice.MERGE && strategy != null) {
            preview?.dateReport?.skippedDbFiles.orEmpty()
        } else {
            emptyList()
        }

    /** Moves or deletes files up front, which must never happen for a job that only gets queued. */
    val changesFolderFirst: Boolean
        get() = existingChoice == ExistingChoice.MOVE_ASIDE || existingChoice == ExistingChoice.DELETE

    val canStart: Boolean
        get() = !submitting && !checkingSpace && space.isNotEmpty() && space.all { it.sufficient } &&
            (existingChoice != ExistingChoice.DELETE || confirmsDelete) &&
            (databasesAtStake.isEmpty() || confirmsDatabase)
}

internal class RestoreViewModel(private val graph: AppGraph, private val session: EngineSession) : ViewModel() {
    private val _state = MutableStateFlow(RestoreUiState())
    val state: StateFlow<RestoreUiState> = _state.asStateFlow()
    private var listing: Job? = null
    private var destinationWork: Job? = null
    private var previewWork: Job? = null
    private var spaceWork: Job? = null

    init {
        viewModelScope.launch {
            attempt({ }) {
                val last = session.lastLocation() ?: return@attempt
                if (_state.value.location != null) return@attempt
                _state.update { it.copy(location = last) }
                if (last.isComplete) loadBackups()
            }
        }
    }

    // ------------------------------------------------------------------ backup

    fun setLocation(location: StorageLocation) {
        listing?.cancel()
        _state.update {
            it.copy(location = location, backups = null, backupsError = null, loadingBackups = false, backup = null)
        }
    }

    fun changeLocation() = _state.update { it.copy(choosingLocation = true) }

    fun loadBackups() {
        val location = _state.value.location?.takeIf { it.isComplete } ?: return
        listing?.cancel()
        _state.update { it.copy(choosingLocation = false, loadingBackups = true, backups = null, backupsError = null, backup = null) }
        listing = viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(loadingBackups = false, backupsError = error) } }) {
                val found = session.providers.at(location).listBackups(location.folder.orEmpty()).map { it.summary }
                _state.update { it.copy(loadingBackups = false, backups = found) }
            }
        }
    }

    fun selectBackup(backup: BackupSummary) {
        if (backup.state != BackupState.COMPLETE || backup == _state.value.backup) return
        _state.update { it.withoutDestination().copy(backup = backup) }
    }

    fun openDestination() = _state.update { it.copy(step = RestoreStep.DESTINATION) }

    // ------------------------------------------------------------------ destination

    fun selectMode(mode: DestinationMode) {
        val current = _state.value
        if (mode == current.mode && mode != DestinationMode.DIRECT) return
        _state.update { it.withoutDestination().copy(mode = mode, customFolder = it.customFolder) }
        if (mode == DestinationMode.DIRECT) probeDirect()
    }

    fun setCustomFolder(folder: String) =
        _state.update { it.withoutDestination().copy(mode = DestinationMode.CUSTOM, customFolder = folder) }

    private fun probeDirect() {
        val target = _state.value.destination ?: return
        destinationWork?.cancel()
        _state.update { it.copy(probing = true) }
        destinationWork = viewModelScope.launch {
            val result = probe(target)
            _state.update {
                if (it.mode != DestinationMode.DIRECT) {
                    it.copy(probing = false)
                } else if (result.ok) {
                    it.copy(probing = false, directProbe = result)
                } else {
                    // Only a suggestion: the user still has to continue from here.
                    it.copy(probing = false, directProbe = result, mode = DestinationMode.STAGING, stagingFallback = true)
                }
            }
        }
    }

    private suspend fun probe(target: String): ProbeResult {
        var result = ProbeResult(false, "Not checked")
        attempt({ result = ProbeResult(false, it) }) { result = session.whatsApp.probeWrite(target) }
        return result
    }

    /** Looks at the destination, then asks about existing files or goes straight to the review. */
    fun checkDestination() {
        val target = _state.value.destination ?: return
        destinationWork?.cancel()
        _state.update { it.copy(checkingFolder = true, destinationError = null, changedNotice = null) }
        destinationWork = viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(checkingFolder = false, destinationError = error) } }) {
                val writable = probe(target)
                if (!writable.ok) throw IOException("This folder cannot be written: ${writable.message}")
                val contents = ExistingFolders.inspect(target)
                val moveTarget = contents?.let { withContext(Dispatchers.IO) { ExistingFolders.moveAsideTarget(target) } }
                _state.update {
                    it.copy(
                        checkingFolder = false,
                        existing = contents,
                        moveTarget = moveTarget,
                        askAboutExisting = contents != null,
                        existingChoice = null,
                        preview = null,
                        strategy = null,
                    )
                }
                if (contents == null) openReview()
            }
        }
    }

    fun dismissExistingSheet() = _state.update { it.copy(askAboutExisting = false) }

    fun chooseExisting(choice: ExistingChoice) {
        _state.update {
            it.copy(askAboutExisting = false, existingChoice = choice, confirmsDelete = false, confirmsDatabase = false)
        }
        if (choice == ExistingChoice.MERGE) loadPreview() else openReview()
    }

    // ------------------------------------------------------------------ merge preview

    fun loadPreview() {
        val current = _state.value
        val backup = current.backup ?: return
        val location = current.location ?: return
        val target = current.destination ?: return
        previewWork?.cancel()
        _state.update {
            it.copy(step = RestoreStep.MERGE_PREVIEW, previewLoading = true, preview = null, previewError = null, strategy = null)
        }
        previewWork = viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(previewLoading = false, previewError = error) } }) {
                // Fails on anything unreadable, which the preview itself would silently leave out.
                ExistingFolders.inspect(target)
                val preview = session.orchestrator.previewMerge(backup, session.providers.at(location), target)
                _state.update { it.copy(previewLoading = false, preview = preview) }
            }
        }
    }

    fun selectStrategy(strategy: MergeStrategy) =
        _state.update { it.copy(strategy = strategy, confirmsDatabase = false) }

    // ------------------------------------------------------------------ review

    fun openReview() {
        _state.update { it.copy(step = RestoreStep.REVIEW, submitError = null, changedNotice = null) }
        checkSpace()
    }

    fun checkSpace() {
        val current = _state.value
        spaceWork?.cancel()
        _state.update { it.copy(checkingSpace = true, spaceError = null, space = emptyList()) }
        spaceWork = viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(checkingSpace = false, spaceError = error) } }) {
                val checks = spaceFor(current)
                _state.update { it.copy(checkingSpace = false, space = checks) }
            }
        }
    }

    /** One check if temporary files share the destination's volume, otherwise one for each volume. */
    private suspend fun spaceFor(state: RestoreUiState): List<SpaceCheck> {
        val backup = state.backup ?: return emptyList()
        val target = state.destination ?: return emptyList()
        val merge = state.strategy?.let { state.preview?.report(it) }
        val data = merge?.netExtraBytes ?: backup.totalBytes
        val temporary = when {
            merge != null && merge.shardsToDownload == 0 -> 0
            state.location?.isLocal == true -> LOCAL_MARGIN_BYTES
            else -> maxOf(DEFAULT_SHARD_BYTES, backup.largestShardBytes) + REMOTE_MARGIN_BYTES
        }
        val freed = if (state.existingChoice == ExistingChoice.DELETE) state.existing?.bytes ?: 0 else 0
        val stateDir = session.stateDir.toString()
        val sameVolume = withContext(Dispatchers.IO) { ExistingFolders.sameVolume(target, stateDir) }
        return if (sameVolume) {
            listOf(localSpace(session, target, data + temporary, freed))
        } else {
            listOf(localSpace(session, target, data, freed), localSpace(session, stateDir, temporary))
        }
    }

    fun setConfirmsDelete(value: Boolean) = _state.update { it.copy(confirmsDelete = value) }

    fun setConfirmsDatabase(value: Boolean) = _state.update { it.copy(confirmsDatabase = value) }

    /** Returns false when the wizard should close. */
    fun back(): Boolean {
        val current = _state.value
        if (current.submitting) return true
        val previous = when (current.step) {
            RestoreStep.BACKUP -> return false
            RestoreStep.DESTINATION -> RestoreStep.BACKUP
            RestoreStep.MERGE_PREVIEW -> RestoreStep.DESTINATION
            RestoreStep.REVIEW ->
                if (current.existingChoice == ExistingChoice.MERGE) RestoreStep.MERGE_PREVIEW else RestoreStep.DESTINATION
        }
        previewWork?.cancel()
        _state.update { it.copy(step = previous, previewLoading = false) }
        return true
    }

    // ------------------------------------------------------------------ start

    fun start() {
        val reviewed = _state.value
        if (!reviewed.canStart) return
        _state.update { it.copy(submitting = true, submitError = null) } // Before launching: taps must not double up.
        viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(submitError = error) } }) {
                if (stillAsReviewed(reviewed)) create(reviewed)
            }
            _state.update { it.copy(submitting = false) }
        }
    }

    /** Rechecks everything the user agreed to. If it changed, sends them back without writing anything. */
    private suspend fun stillAsReviewed(reviewed: RestoreUiState): Boolean {
        val target = checkNotNull(reviewed.destination)
        refuseConflicts(reviewed, target)
        val writable = probe(target)
        if (!writable.ok) throw IOException("The destination can no longer be written: ${writable.message}")

        val contents = ExistingFolders.inspect(target)
        if (reviewed.existingChoice == ExistingChoice.MERGE) {
            val strategy = checkNotNull(reviewed.strategy)
            val before = checkNotNull(reviewed.preview)
            val now = session.orchestrator.previewMerge(
                checkNotNull(reviewed.backup), session.providers.at(checkNotNull(reviewed.location)), target,
            )
            if (now.report(strategy) != before.report(strategy) || now.skipRelPaths(strategy) != before.skipRelPaths(strategy)) {
                _state.update {
                    it.copy(
                        step = RestoreStep.MERGE_PREVIEW,
                        preview = now,
                        existing = contents,
                        strategy = null,
                        confirmsDatabase = false,
                        changedNotice = "Files on this phone changed since you reviewed this. Nothing was written. Review the new result.",
                    )
                }
                return false
            }
        } else if (contents != reviewed.existing) {
            _state.update {
                it.withoutDestination().copy(
                    step = RestoreStep.DESTINATION,
                    mode = it.mode,
                    customFolder = it.customFolder,
                    changedNotice = "The destination folder changed since you reviewed it. Nothing was written. Continue to check it again.",
                )
            }
            return false
        }

        val space = spaceFor(reviewed)
        if (!space.all { it.sufficient }) {
            _state.update { it.copy(space = space) }
            throw IOException("There is no longer enough free space.")
        }
        return true
    }

    private suspend fun refuseConflicts(reviewed: RestoreUiState, target: String) = withContext(Dispatchers.IO) {
        val jobs = session.jobStore.listJobs(Int.MAX_VALUE)
        fun touchesTarget(job: JobSummary) = ExistingFolders.overlaps(job.localPath, target)
        val waiting = setOf(JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.VERIFYING)
        if (jobs.any { it.status in waiting && touchesTarget(it) }) {
            throw IOException("Another transfer that is running or queued uses this folder. Finish or remove it first.")
        }
        if (!reviewed.changesFolderFirst) return@withContext
        if (jobs.any { it.jobType == JobType.UPLOAD && it.status != JobStatus.COMPLETED && touchesTarget(it) }) {
            throw IOException("An unfinished backup still needs the files in this folder. Finish it or remove it from Jobs first.")
        }
        val location = checkNotNull(reviewed.location)
        if (location.isLocal && ExistingFolders.isInside(location.folder.orEmpty(), target)) {
            throw IOException("Your backups are stored inside this folder, so it cannot be moved or deleted.")
        }
    }

    // Leaving the screen must not stop this halfway.
    private suspend fun create(reviewed: RestoreUiState) = withContext(NonCancellable) {
        val location = checkNotNull(reviewed.location)
        val backup = checkNotNull(reviewed.backup)
        val target = checkNotNull(reviewed.destination)
        val strategy = reviewed.strategy.takeIf { reviewed.existingChoice == ExistingChoice.MERGE }
        session.rememberLocation(location)
        // Also verifies the manifest, so a damaged backup fails before the old folder is touched.
        val job = session.orchestrator.createRestoreJob(
            RestoreJobRequest(
                backup = backup,
                provider = session.providers.at(location),
                masterDir = location.folder.orEmpty(),
                localDestDir = target,
                useStagingAdb = reviewed.mode == DestinationMode.STAGING,
                finalWhatsappDest = whatsAppDestinationFor(backup.whatsappVariant),
                mergeStrategy = strategy,
                skipRelPaths = strategy?.let { reviewed.preview?.skipRelPaths(it) }.orEmpty(),
            ),
        )
        try {
            // The new job must not write anything before the old folder is out of its way.
            graph.transfers.holdingBackJobs { replaceAndStart(reviewed, target, job.jobId) }
        } finally {
            session.jobs.refresh()
        }
        _state.update { it.copy(startedJobId = job.jobId) }
    }

    /**
     * Moves the existing folder away if asked to, then starts [jobId]. A folder to be deleted is only
     * renamed at first and really deleted once Android has let the transfer start.
     *
     * The job is discarded only if nothing has changed on this phone. Otherwise it is the way forward,
     * so any failure leaves it in the ledger to be resumed.
     */
    private suspend fun replaceAndStart(reviewed: RestoreUiState, target: String, jobId: String) {
        val transfers = graph.transfers
        val change = try {
            if (reviewed.changesFolderFirst && transfers.state.value.running) {
                throw IOException("Another transfer has just started. Nothing was changed; wait until it finishes.")
            }
            when (reviewed.existingChoice) {
                ExistingChoice.MOVE_ASIDE -> ExistingFolders.moveAside(target, checkNotNull(reviewed.moveTarget))
                ExistingChoice.DELETE -> ExistingFolders.setAsideForDeletion(target)
                else -> null
            }
        } catch (e: Exception) {
            session.orchestrator.discardJob(jobId)
            throw e
        }
        if (change is FolderChange.Failed) {
            if (change.mutated) return transfers.keepForResume(session, jobId, change.message)
            session.orchestrator.discardJob(jobId)
            throw IOException(change.message)
        }

        val aside = (change as? FolderChange.Moved)?.backupPath
        transfers.startOrQueue(session, jobId).onFailure { error ->
            val kept = aside?.let { "\n\nYour previous folder was not deleted. It is now $it" }.orEmpty()
            transfers.keepForResume(session, jobId, "${error.userMessage()} The restore is saved in Jobs, where you can start it again.$kept")
            return
        }
        if (aside != null && reviewed.existingChoice == ExistingChoice.DELETE) {
            val deletion = ExistingFolders.deleteSetAside(aside)
            if (deletion is FolderChange.Failed) {
                transfers.showWarning("The restore has started, but the previous folder is still using space. ${deletion.message}")
            }
        }
    }

    private fun RestoreUiState.withoutDestination(): RestoreUiState {
        destinationWork?.cancel()
        previewWork?.cancel()
        return copy(
            mode = null,
            customFolder = null,
            probing = false,
            directProbe = null,
            stagingFallback = false,
            checkingFolder = false,
            destinationError = null,
            existing = null,
            askAboutExisting = false,
            existingChoice = null,
            moveTarget = null,
            previewLoading = false,
            preview = null,
            previewError = null,
            strategy = null,
            changedNotice = null,
            confirmsDelete = false,
            confirmsDatabase = false,
        )
    }
}
