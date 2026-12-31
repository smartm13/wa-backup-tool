package io.github.smartm13.wabackup.app.data

import io.github.smartm13.wabackup.engine.api.JobOrchestrator
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobStore
import io.github.smartm13.wabackup.engine.api.JobSummary
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.format.CompactJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

data class JobLists(
    /** The job this app is running right now. */
    val active: JobSummary?,
    /** In the order they will run. */
    val queued: List<JobSummary>,
    /** Everything else, most recent first. */
    val history: List<JobSummary>,
    val error: String? = null,
) {
    val latestBackup: JobSummary?
        get() = history.firstOrNull { it.jobType == JobType.UPLOAD && it.status == JobStatus.COMPLETED }

    /** The most recent interrupted job, worth offering to resume. */
    val resumable: JobSummary?
        get() = history.firstOrNull { it.status != JobStatus.COMPLETED }
}

/** Parts of a restore's `extra_json` that the UI needs. */
data class RestoreExtras(
    val usesStaging: Boolean = false,
    val finalDestination: String = "",
    val mergeStrategy: String = "",
    val skippedPaths: Set<String> = emptySet(),
)

/** Ledger lists that reload whenever the orchestrator commits something or [refresh] is called. */
class JobsRepository(
    private val store: JobStore,
    private val orchestrator: JobOrchestrator,
    scope: CoroutineScope,
) {
    private val refreshes = MutableStateFlow(0)

    /** `null` until first loaded. */
    val lists: StateFlow<JobLists?> = combine(
        orchestrator.snapshot
            .map { listOf(it.activeJobId, it.phase, it.completedShards, it.queuedCount) }
            .distinctUntilChanged(),
        refreshes,
    ) { _, _ -> }
        .conflate()
        .map { load() }
        .flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.Eagerly, null)

    fun refresh() = refreshes.update { it + 1 }

    suspend fun job(jobId: String): JobRecord? = withContext(Dispatchers.IO) { store.getJob(jobId) }

    suspend fun restoreExtras(jobId: String): RestoreExtras = withContext(Dispatchers.IO) {
        val json = CompactJson.parseToJsonElement(store.readExtraJson(jobId)) as? JsonObject
            ?: return@withContext RestoreExtras()
        fun text(key: String) = (json[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        RestoreExtras(
            usesStaging = (json["use_staging_adb"] as? JsonPrimitive)?.booleanOrNull ?: false,
            finalDestination = text("final_whatsapp_dest"),
            mergeStrategy = text("merge_strategy"),
            skippedPaths = (json["skip_rel_paths"] as? JsonArray).orEmpty()
                .mapNotNullTo(HashSet()) { (it as? JsonPrimitive)?.contentOrNull },
        )
    }

    /** Keeps the job and its progress; it can be resumed later. */
    suspend fun removeFromQueue(jobId: String) {
        withContext(Dispatchers.IO) {
            // It may have started since the list was drawn.
            if (store.getJob(jobId)?.status == JobStatus.QUEUED) {
                store.updateJobStatus(jobId, JobStatus.PAUSED, "Removed from queue")
            }
        }
        refresh()
    }

    private fun load(): JobLists = try {
        val snapshot = orchestrator.snapshot.value
        val activeId = snapshot.activeJobId.takeIf { snapshot.isRunning }
        val jobs = store.listJobs(HISTORY_LIMIT)
        val queued = store.listQueuedJobs().filter { it.jobId != activeId }
        val queuedIds = queued.mapTo(HashSet()) { it.jobId }
        JobLists(
            active = jobs.firstOrNull { it.jobId == activeId },
            queued = queued,
            history = jobs.filter { it.jobId != activeId && it.jobId !in queuedIds },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        JobLists(null, emptyList(), emptyList(), error = e.message ?: "Could not read the job history")
    }

    private companion object {
        const val HISTORY_LIMIT = 100
    }
}
