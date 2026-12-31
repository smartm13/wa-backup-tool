package io.github.smartm13.wabackup.app.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.ExistingFolders
import io.github.smartm13.wabackup.app.data.StorageLocation
import io.github.smartm13.wabackup.app.data.WhatsAppSource
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.engine.api.BackupJobRequest
import io.github.smartm13.wabackup.format.ScanResult
import io.github.smartm13.wabackup.format.SpaceCheck
import java.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class BackupStep(val label: String) {
    SOURCE("Source"),
    SCAN("Scan"),
    DESTINATION("Destination"),
    REVIEW("Review & start"),
}

internal const val MIN_SHARD_MIB = 10
private const val MAX_SHARD_MIB = 4096
private const val MIB = 1024L * 1024
private const val SCRATCH_MARGIN_BYTES = 100 * MIB

internal data class BackupUiState(
    val step: BackupStep = BackupStep.SOURCE,
    /** `null` while looking. */
    val detected: List<WhatsAppSource>? = null,
    val source: WhatsAppSource? = null,
    val customPath: String? = null,

    val scanning: Boolean = false,
    val scannedFiles: Int = 0,
    val scannedBytes: Long = 0,
    val scan: ScanResult? = null,
    val scanError: String? = null,
    val whatsAppStopped: Boolean = false,

    val location: StorageLocation? = null,
    val locationError: String? = null,

    val deviceName: String = "",
    val label: String = "",
    val shardMibText: String = "256",
    val destinationSpace: SpaceCheck? = null,
    /** `null` for local destinations, which are written directly. */
    val scratchSpace: SpaceCheck? = null,
    val checkingSpace: Boolean = false,
    val spaceError: String? = null,
    val acceptsMissingDatabase: Boolean = false,

    val submitting: Boolean = false,
    val submitError: String? = null,
    val startedJobId: String? = null,
) {
    val shardMib: Int? get() = shardMibText.toIntOrNull()?.takeIf { it in MIN_SHARD_MIB..MAX_SHARD_MIB }

    /** Unreadable files would make the backup incomplete, so they block it. */
    val scanUsable: Boolean get() = scan != null && !scan.hasErrors && scan.totalFiles > 0

    val canStart: Boolean
        get() = shardMib != null && deviceName.isNotBlank() && !checkingSpace && !submitting &&
            destinationSpace?.sufficient == true && scratchSpace?.sufficient != false &&
            (scan?.latestMsgstore != null || acceptsMissingDatabase)
}

internal class BackupViewModel(private val graph: AppGraph, private val session: EngineSession) : ViewModel() {
    private val _state = MutableStateFlow(BackupUiState(deviceName = session.platform.deviceName))
    val state: StateFlow<BackupUiState> = _state.asStateFlow()
    private var scanJob: Job? = null
    private var spaceJob: Job? = null

    init {
        viewModelScope.launch {
            attempt({ _state.update { it.copy(detected = emptyList()) } }) {
                val found = session.whatsApp.detectSources()
                // With several folders the user must choose.
                _state.update { it.copy(detected = found, source = it.source ?: found.singleOrNull()) }
            }
        }
        viewModelScope.launch {
            attempt({ }) {
                val shardMib = session.settings.tool().defaultShardMib
                val location = session.lastLocation()
                _state.update { it.copy(shardMibText = shardMib.toString(), location = it.location ?: location) }
            }
        }
    }

    fun selectSource(source: WhatsAppSource) = setSource(source, customPath = _state.value.customPath)

    fun selectCustom(path: String, variant: String) = setSource(WhatsAppSource(path, variant), customPath = path)

    private fun setSource(source: WhatsAppSource, customPath: String?) {
        if (source != _state.value.source) scanJob?.cancel()
        _state.update {
            if (source == it.source) {
                it.copy(customPath = customPath)
            } else {
                it.copy(source = source, customPath = customPath, scan = null, scanError = null, scanning = false, whatsAppStopped = false)
            }
        }
    }

    fun openScan() {
        _state.update { it.copy(step = BackupStep.SCAN) }
        if (_state.value.scan == null && !_state.value.scanning) rescan()
    }

    fun rescan() {
        val source = _state.value.source ?: return
        scanJob?.cancel()
        _state.update {
            it.copy(scanning = true, scannedFiles = 0, scannedBytes = 0, scan = null, scanError = null, whatsAppStopped = false)
        }
        scanJob = viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(scanning = false, scanError = error) } }) {
                val result = session.whatsApp.scan(source) { files, bytes ->
                    _state.update { it.copy(scannedFiles = files, scannedBytes = bytes) }
                }
                _state.update { it.copy(scanning = false, scan = result) }
            }
        }
    }

    fun setWhatsAppStopped(value: Boolean) = _state.update { it.copy(whatsAppStopped = value) }

    fun openDestination() = _state.update { it.copy(step = BackupStep.DESTINATION) }

    fun setLocation(location: StorageLocation) = _state.update { it.copy(location = location, locationError = null) }

    fun openReview() {
        val current = _state.value
        val location = current.location?.takeIf { it.isComplete } ?: return
        viewModelScope.launch {
            val insideSource = location.isLocal && withContext(Dispatchers.IO) {
                ExistingFolders.isInside(location.folder.orEmpty(), current.source?.path.orEmpty())
            }
            if (insideSource) {
                _state.update { it.copy(locationError = "Choose a folder outside the WhatsApp folder that is being backed up.") }
            } else {
                _state.update { it.copy(step = BackupStep.REVIEW, submitError = null) }
                checkSpace()
            }
        }
    }

    fun setDeviceName(value: String) = _state.update { it.copy(deviceName = value) }

    fun setLabel(value: String) = _state.update { it.copy(label = value) }

    fun setAcceptsMissingDatabase(value: Boolean) = _state.update { it.copy(acceptsMissingDatabase = value) }

    fun setShardMib(value: String) {
        _state.update { it.copy(shardMibText = value.filter(Char::isDigit).take(5)) }
        if (_state.value.shardMib != null) checkSpace()
    }

    fun checkSpace() {
        val current = _state.value
        val location = current.location ?: return
        val scan = current.scan ?: return
        val shardMib = current.shardMib ?: return
        spaceJob?.cancel()
        _state.update { it.copy(checkingSpace = true, spaceError = null) }
        spaceJob = viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(checkingSpace = false, spaceError = error) } }) {
                // The scratch figure depends on the shard size, but the Drive quota does not.
                val destination = session.providers.at(location)
                    .checkSpace(location.folder.orEmpty(), scan.estimatedTarBytes)
                val scratch = if (location.isLocal) null else {
                    localSpace(session, session.stateDir.toString(), maxOf(shardMib * MIB, scan.largestFileBytes) + SCRATCH_MARGIN_BYTES)
                }
                _state.update { it.copy(checkingSpace = false, destinationSpace = destination, scratchSpace = scratch) }
            }
        }
    }

    fun back(): Boolean {
        val previous = BackupStep.entries.getOrNull(_state.value.step.ordinal - 1) ?: return false
        _state.update { it.copy(step = previous) }
        return true
    }

    fun start() {
        val current = _state.value
        val scan = current.scan
        val location = current.location
        val shardMib = current.shardMib
        if (!current.canStart || scan == null || location == null || shardMib == null) return
        _state.update { it.copy(submitting = true, submitError = null) } // Before launching: taps must not double up.
        viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(submitting = false, submitError = error) } }) {
                session.rememberLocation(location, shardMib)
                val job = session.orchestrator.createBackupJob(
                    BackupJobRequest(
                        scan = scan,
                        provider = session.providers.at(location),
                        masterDir = location.folder.orEmpty(),
                        deviceName = current.deviceName.trim(),
                        label = current.label.trim(),
                        targetShardBytes = shardMib * MIB,
                    ),
                )
                withContext(NonCancellable) {
                    graph.transfers.startOrQueue(session, job.jobId)
                        .onFailure { graph.transfers.keepForResume(session, job.jobId, it.userMessage()) }
                    session.jobs.refresh()
                }
                _state.update { it.copy(startedJobId = job.jobId) } // Also if it did not start: resume it from there.
            }
        }
    }
}

/** Free space on the volume holding [path]. An unknown amount does not count as insufficient. */
internal suspend fun localSpace(session: EngineSession, path: String, required: Long, freedFirst: Long = 0): SpaceCheck =
    withContext(Dispatchers.IO) {
        val target = Paths.get(path)
        val available = session.platform.availableBytes(target)?.plus(freedFirst)
        SpaceCheck(
            targetPath = path,
            requiredBytes = required,
            availableBytes = available,
            totalBytes = session.platform.totalBytes(target),
            sufficient = available == null || available >= required,
        )
    }
