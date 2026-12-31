package io.github.smartm13.wabackup.app.data

import io.github.smartm13.wabackup.engine.api.AuthStore
import io.github.smartm13.wabackup.engine.api.JobOrchestrator
import io.github.smartm13.wabackup.engine.api.JobStore
import io.github.smartm13.wabackup.engine.api.PlatformInfo
import io.github.smartm13.wabackup.engine.api.RunnerLock
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.format.AndroidPrefs
import io.github.smartm13.wabackup.format.DriveCredentials
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.ScanResult
import io.github.smartm13.wabackup.format.ToolSettings
import java.nio.file.Path
import kotlinx.coroutines.flow.StateFlow

const val PROVIDER_LOCAL: String = "local"
const val PROVIDER_DRIVE: String = "gdrive"

/**
 * Everything that needs the shared state folder, and therefore All Files Access. Built in one place,
 * `di/AppGraph.kt`; the rest of the app sees only these interfaces and the engine contracts.
 */
class EngineSession(
    val stateDir: Path,
    val platform: PlatformInfo,
    val jobStore: JobStore,
    val runnerLock: RunnerLock,
    val orchestrator: JobOrchestrator,
    val vault: CredentialVault,
    val driveSignIn: DriveSignIn,
    val providers: StorageProviders,
    val whatsApp: WhatsAppFiles,
    val settings: SettingsStore,
    val jobs: JobsRepository,
    val verifier: JobVerifier,
)

sealed interface EngineState {
    data object NeedsPermission : EngineState
    data object Opening : EngineState
    data class Failed(val message: String) : EngineState
    data class Ready(val session: EngineSession) : EngineState
}

/** What an earlier installation left in the state folder. */
data class PriorSetup(
    val recoveredJobs: Int,
    val hasSettings: Boolean,
    val hasCredentials: Boolean,
)

/** Where backups live. [remoteName] is used only for Google Drive. */
data class StorageLocation(
    val providerType: String,
    val remoteName: String = "",
    /** `null` until chosen; `""` is the root of a Drive remote. */
    val folder: String? = null,
) {
    val isLocal: Boolean get() = providerType == PROVIDER_LOCAL
    val isComplete: Boolean get() = folder != null && (isLocal || remoteName.isNotEmpty())
}

interface StorageProviders {
    fun local(): StorageProvider
    fun drive(remoteName: String): StorageProvider

    fun at(location: StorageLocation): StorageProvider =
        if (location.isLocal) local() else drive(location.remoteName)
}

data class WhatsAppSource(val path: String, val variant: String)

data class ProbeResult(val ok: Boolean, val message: String)

/** Outcome of re-hashing a job's files on this phone. */
data class VerifyReport(
    val expected: Int,
    /** Files whose SHA-256 matched. */
    val verified: Int,
    /** Kept by a merge; only their presence was checked. */
    val preserved: Int,
    val missing: Int,
    val mismatched: Int,
    /** Paths of a few missing or mismatched files. */
    val problems: List<String>,
) {
    val ok: Boolean get() = missing == 0 && mismatched == 0
}

interface WhatsAppFiles {
    suspend fun detectSources(): List<WhatsAppSource>

    /** [onProgress] gets the file count and bytes found so far, on a background thread. */
    suspend fun scan(source: WhatsAppSource, onProgress: (Int, Long) -> Unit): ScanResult

    /** Writes, reads back and deletes a tiny file; leaves nothing behind. */
    suspend fun probeWrite(directory: String): ProbeResult

    fun adbMoveScript(stagingDir: String, finalDir: String, expectedFiles: Int): String

    /** Re-hashes every file except the [preserved] ones. [onProgress] gets the number checked so far. */
    suspend fun verify(
        root: String,
        files: List<FileEntry>,
        preserved: Set<String>,
        onProgress: (Int) -> Unit,
    ): VerifyReport
}

enum class VaultState {
    /** Nothing stored and no protection chosen yet. */
    EMPTY,
    LOCKED,
    OPEN,

    /** A file is there, but it cannot be read as saved connections. No passphrase can fix that. */
    CORRUPT,
}

/** Drive credentials in `auth_store.wacfg`, which survives an uninstall. */
interface CredentialVault : AuthStore {
    val state: StateFlow<VaultState>

    /** Returns `false` for a wrong passphrase. */
    suspend fun unlock(passphrase: String): Boolean

    /** Chooses how an [VaultState.EMPTY] vault is stored; `null` means unencrypted. */
    suspend fun initialize(passphrase: String?)

    /** Deletes the stored credentials, for when the passphrase is lost. */
    suspend fun reset()

    /**
     * Renames a [VaultState.CORRUPT] file to `auth_store.wacfg.corrupt_<timestamp>` and starts empty.
     * If the file cannot be renamed, this throws and changes nothing.
     *
     * @return the name of the kept file.
     */
    suspend fun backUpCorruptAndReset(): String

    /** Every rclone section, including remotes other than Google Drive that came from the CLI. */
    suspend fun exportRemotes(): Map<String, Map<String, String>>

    suspend fun importRemotes(remotes: Map<String, Map<String, String>>, replaceExisting: Boolean): RemoteImport
}

/** Names of the remotes that an import added, replaced, or left alone because they already existed. */
data class RemoteImport(val added: List<String>, val replaced: List<String>, val kept: List<String>)

interface SettingsStore {
    suspend fun tool(): ToolSettings
    suspend fun updateTool(transform: (ToolSettings) -> ToolSettings)

    val prefs: StateFlow<AndroidPrefs>
    suspend fun updatePrefs(transform: (AndroidPrefs) -> AndroidPrefs)
}

class DriveSignInRequest(val remoteName: String, val clientId: String, val clientSecret: String)

fun interface DriveSignIn {
    /** Starts listening for the redirect. Close the attempt when done. */
    suspend fun begin(request: DriveSignInRequest): DriveSignInAttempt
}

interface DriveSignInAttempt : AutoCloseable {
    val authorizationUrl: String

    /**
     * Waits for the browser to return, then exchanges the code.
     *
     * @throws DriveSignInException if the user declined or took too long.
     */
    suspend fun awaitRedirect(): DriveCredentials

    /** Same, from an address the user copied out of the browser. */
    suspend fun completeWith(pastedUrl: String): DriveCredentials
}

class DriveSignInException(message: String) : Exception(message)
