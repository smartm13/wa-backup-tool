package io.github.smartm13.wabackup.app.di

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import io.github.smartm13.wabackup.app.data.AndroidPlatformInfo
import io.github.smartm13.wabackup.app.data.AndroidSqlDriver
import io.github.smartm13.wabackup.app.data.AppUpdater
import io.github.smartm13.wabackup.app.data.CredentialVault
import io.github.smartm13.wabackup.app.data.DriveSignIn
import io.github.smartm13.wabackup.app.data.DriveSignInAttempt
import io.github.smartm13.wabackup.app.data.DriveSignInException
import io.github.smartm13.wabackup.app.data.DriveSignInRequest
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.EngineState
import io.github.smartm13.wabackup.app.data.JobVerifier
import io.github.smartm13.wabackup.app.data.JobsRepository
import io.github.smartm13.wabackup.app.data.PROVIDER_DRIVE
import io.github.smartm13.wabackup.app.data.PROVIDER_LOCAL
import io.github.smartm13.wabackup.app.data.PassphraseKeeper
import io.github.smartm13.wabackup.app.data.PermissionHelper
import io.github.smartm13.wabackup.app.data.PriorSetup
import io.github.smartm13.wabackup.app.data.ProbeResult
import io.github.smartm13.wabackup.app.data.RemoteImport
import io.github.smartm13.wabackup.app.data.SettingsStore
import io.github.smartm13.wabackup.app.data.StorageProviders
import io.github.smartm13.wabackup.app.data.VaultState
import io.github.smartm13.wabackup.app.data.VerifyReport
import io.github.smartm13.wabackup.app.data.WhatsAppFiles
import io.github.smartm13.wabackup.app.data.WhatsAppSource
import io.github.smartm13.wabackup.app.service.TransferController
import io.github.smartm13.wabackup.engine.api.AuthStore
import io.github.smartm13.wabackup.engine.api.OAuthRedirectResult
import io.github.smartm13.wabackup.engine.api.PlatformInfo
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.StorageProviderFactory
import io.github.smartm13.wabackup.engine.api.UploadSessionStore
import io.github.smartm13.wabackup.engine.drive.DriveProviderConfig
import io.github.smartm13.wabackup.engine.drive.GoogleDriveProvider
import io.github.smartm13.wabackup.engine.local.LocalStorageProvider
import io.github.smartm13.wabackup.engine.lock.FileRunnerLock
import io.github.smartm13.wabackup.engine.oauth.DriveOAuthClient
import io.github.smartm13.wabackup.engine.oauth.LoopbackOAuthWaiter
import io.github.smartm13.wabackup.engine.oauth.PkceChallenge
import io.github.smartm13.wabackup.engine.oauth.TokenManager
import io.github.smartm13.wabackup.engine.orchestrator.DefaultJobOrchestrator
import io.github.smartm13.wabackup.engine.orchestrator.verifyRestoredFiles
import io.github.smartm13.wabackup.engine.scan.AdbFallback
import io.github.smartm13.wabackup.engine.scan.WhatsAppScanner
import io.github.smartm13.wabackup.engine.state.ExternalStateManager
import io.github.smartm13.wabackup.engine.state.StoredAuthState
import io.github.smartm13.wabackup.engine.state.WacfgAuthStore
import io.github.smartm13.wabackup.engine.store.SqlJobStore
import io.github.smartm13.wabackup.format.AndroidPrefs
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.ConfigBundleException
import io.github.smartm13.wabackup.format.DriveCredentials
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.ScanResult
import io.github.smartm13.wabackup.format.ToolSettings
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/**
 * Process-wide dependencies, and the only file that names concrete engine classes. Everything that
 * lives in shared storage waits in [engine] until All Files Access is granted.
 */
class AppGraph(private val app: Application) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val permissions = PermissionHelper(app)
    val transfers = TransferController(app, appScope)
    val appUpdater = AppUpdater(app, appScope).apply { checkSilently() }

    private val _engine = MutableStateFlow<EngineState>(EngineState.NeedsPermission)
    val engine: StateFlow<EngineState> = _engine.asStateFlow()

    private val _priorSetup = MutableStateFlow<PriorSetup?>(null)

    /** Set after a reinstall that found saved state, until the user dismisses it. */
    val priorSetup: StateFlow<PriorSetup?> = _priorSetup.asStateFlow()

    private val _corruptLedger = MutableStateFlow<File?>(null)

    /** Where a damaged `jobs.db` was moved, if that happened in this process. */
    val corruptLedger: StateFlow<File?> = _corruptLedger.asStateFlow()

    private val installPrefs = app.getSharedPreferences("install", Context.MODE_PRIVATE)

    /** Main thread only. Opens the engine once the permission is there. Call whenever the app resumes. */
    fun refresh() {
        when {
            !permissions.hasAllFilesAccess() -> {
                if (_engine.value !is EngineState.Ready) _engine.value = EngineState.NeedsPermission
            }
            _engine.value is EngineState.Ready || _engine.value is EngineState.Opening -> Unit
            else -> {
                _engine.value = EngineState.Opening
                appScope.launch(Dispatchers.IO) {
                    _engine.value = try {
                        EngineState.Ready(openSession())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        EngineState.Failed(e.message ?: e.javaClass.simpleName)
                    }
                }
            }
        }
    }

    fun dismissPriorSetup() {
        installPrefs.edit { putBoolean(KEY_PRIOR_SETUP_PENDING, false) }
        _priorSetup.value = null
    }

    private suspend fun openSession(): EngineSession {
        val platform = AndroidPlatformInfo()
        val openLedger = { file: File -> AndroidSqlDriver(file, onCorrupt = { _corruptLedger.value = it }) }
        val state = ExternalStateManager(
            privateDir = app.filesDir.toPath(),
            openLedger = { path -> openLedger(path.toFile()) },
        )
        state.initialize()
        detectPriorSetup(state) // Before anything creates files.

        val jobStore = SqlJobStore(openLedger(state.jobsDbPath.toFile()))
        val runnerLock = FileRunnerLock(state.stateDir, platform.pid, state.loadToolSettings().maxParallelJobs)
        jobStore.reconcileInterruptedJobs(runnerLock)

        val vault = EngineVault(state.authStore, state.authStorePath, PassphraseKeeper(app)).apply { unlockWithSavedPassphrase() }
        val oauthClient = DriveOAuthClient()
        val providers = EngineProviders(platform, vault, oauthClient, state.uploadSessionStore)
        val orchestrator = DefaultJobOrchestrator(
            store = jobStore,
            lock = runnerLock,
            providers = providers,
            uploadSessions = state.uploadSessionStore,
            platform = platform,
            scratchRoot = state.scratchDir,
        )
        val jobs = JobsRepository(jobStore, orchestrator, appScope)
        return EngineSession(
            stateDir = state.stateDir,
            platform = platform,
            jobStore = jobStore,
            runnerLock = runnerLock,
            orchestrator = orchestrator,
            vault = vault,
            driveSignIn = EngineDriveSignIn(oauthClient),
            providers = providers,
            whatsApp = EngineWhatsAppFiles,
            settings = EngineSettings(state),
            jobs = jobs,
            verifier = JobVerifier(jobStore, EngineWhatsAppFiles, jobs::restoreExtras, appScope),
        )
    }

    private fun detectPriorSetup(state: ExternalStateManager) {
        val firstOpen = !installPrefs.getBoolean(KEY_OPENED_BEFORE, false)
        if (!firstOpen && !installPrefs.getBoolean(KEY_PRIOR_SETUP_PENDING, false)) return
        val report = state.inspectResurrectionState()
        installPrefs.edit {
            putBoolean(KEY_OPENED_BEFORE, true)
            putBoolean(KEY_PRIOR_SETUP_PENDING, report.hasExistingState)
        }
        if (report.hasExistingState) {
            _priorSetup.value = PriorSetup(
                recoveredJobs = report.totalJobs,
                hasSettings = report.hasConfig,
                hasCredentials = report.authState != StoredAuthState.NONE,
            )
        }
    }

    private companion object {
        const val KEY_OPENED_BEFORE = "opened_before"
        const val KEY_PRIOR_SETUP_PENDING = "prior_setup_pending"
    }
}

private class EngineProviders(
    private val platform: PlatformInfo,
    authStore: AuthStore,
    oauthClient: DriveOAuthClient,
    private val uploadSessions: UploadSessionStore,
) : StorageProviders, StorageProviderFactory {
    private val tokenManager = TokenManager(authStore, oauthClient)

    override fun local(): StorageProvider = LocalStorageProvider(platform)

    override fun drive(remoteName: String): StorageProvider = drive(DriveProviderConfig(remoteName))

    override fun create(providerType: String, configJson: String): StorageProvider = when (providerType) {
        PROVIDER_LOCAL -> local()
        PROVIDER_DRIVE -> try {
            drive(CompactJson.decodeFromString<DriveProviderConfig>(configJson))
        } catch (e: SerializationException) {
            throw StorageProviderException(StorageErrorKind.OTHER, "This job's Google Drive settings are damaged", e)
        }
        else -> throw StorageProviderException(StorageErrorKind.OTHER, "Unknown storage type '$providerType'")
    }

    private fun drive(config: DriveProviderConfig) = GoogleDriveProvider(config, tokenManager, uploadSessions)
}

private class EngineVault(
    private val store: WacfgAuthStore,
    private val storeFile: Path,
    private val keeper: PassphraseKeeper,
) : CredentialVault, AuthStore by store {
    private val _state = MutableStateFlow(currentState())
    override val state: StateFlow<VaultState> = _state.asStateFlow()

    suspend fun unlockWithSavedPassphrase() {
        if (_state.value == VaultState.LOCKED) keeper.recall()?.let { unlock(it) }
    }

    override suspend fun unlock(passphrase: String): Boolean = change {
        try {
            store.unlock(passphrase)
            keeper.remember(passphrase)
            true
        } catch (_: ConfigBundleException) {
            false
        }
    }

    override suspend fun initialize(passphrase: String?) = change {
        if (passphrase == null) {
            store.usePlainStorage()
            keeper.forget()
        } else {
            store.setPassphrase(passphrase)
            keeper.remember(passphrase)
        }
    }

    override suspend fun reset() = change {
        store.discardBundle()
        keeper.forget()
    }

    override suspend fun backUpCorruptAndReset(): String = change {
        // It may only have been unreadable for a moment.
        check(currentState() == VaultState.CORRUPT) { "The saved connections can be read again, so nothing was reset." }
        val backup = storeFile.resolveSibling("${storeFile.fileName}.corrupt_${CORRUPT_STAMP.format(LocalDateTime.now())}")
        Files.move(storeFile, backup) // Never overwrites an earlier copy.
        store.discardBundle() // The file is gone already; this resets what is held in memory.
        keeper.forget()
        backup.fileName.toString()
    }

    override suspend fun exportRemotes() = change { store.exportRemotes() }

    override suspend fun importRemotes(remotes: Map<String, Map<String, String>>, replaceExisting: Boolean) = change {
        store.importRemotes(remotes, overwriteExisting = replaceExisting).let { RemoteImport(it.added, it.updated, it.skipped) }
    }

    private suspend fun <T> change(block: () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } finally {
            _state.value = currentState()
        }
    }

    private fun currentState(): VaultState = when {
        !store.hasStoredBundle -> VaultState.EMPTY
        store.isCorrupt -> VaultState.CORRUPT
        store.isLocked -> VaultState.LOCKED
        isReadable() -> VaultState.OPEN
        else -> VaultState.CORRUPT
    }

    /** The store reports a file that it cannot parse as "not locked", so only opening it tells. */
    private fun isReadable(): Boolean = try {
        store.exportRemotes()
        true
    } catch (_: IOException) { // Includes ConfigBundleException.
        false
    }

    private companion object {
        val CORRUPT_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss_SSS", Locale.ROOT)
    }
}

private class EngineDriveSignIn(private val client: DriveOAuthClient) : DriveSignIn {
    override suspend fun begin(request: DriveSignInRequest): DriveSignInAttempt = withContext(Dispatchers.IO) {
        Attempt(client, request, LoopbackOAuthWaiter())
    }

    private class Attempt(
        private val client: DriveOAuthClient,
        private val request: DriveSignInRequest,
        private val waiter: LoopbackOAuthWaiter,
    ) : DriveSignInAttempt {
        private val pkce = PkceChallenge.generate()

        override val authorizationUrl: String =
            client.buildAuthorizationUrl(request.clientId, waiter.redirectUri, pkce)

        override suspend fun awaitRedirect(): DriveCredentials =
            finish(waiter.awaitRedirect(pkce.state, SIGN_IN_TIMEOUT_MS))

        override suspend fun completeWith(pastedUrl: String): DriveCredentials = finish(
            client.parseRedirectUrl(pastedUrl, pkce.state) ?: throw DriveSignInException(
                "That is not the address from this sign-in. Copy the full address that starts with ${waiter.redirectUri}",
            ),
        )

        private suspend fun finish(result: OAuthRedirectResult): DriveCredentials = when (result) {
            is OAuthRedirectResult.Success -> client.exchangeAuthorizationCode(
                clientId = request.clientId,
                clientSecret = request.clientSecret,
                code = result.code,
                redirectUri = waiter.redirectUri,
                codeVerifier = pkce.codeVerifier,
                remoteName = request.remoteName,
            )
            is OAuthRedirectResult.Denied ->
                throw DriveSignInException("Google did not grant access (${result.error}).")
            OAuthRedirectResult.TimedOut ->
                throw DriveSignInException("The sign-in took too long. Start again.")
        }

        override fun close() = waiter.close()
    }

    private companion object {
        const val SIGN_IN_TIMEOUT_MS = 10 * 60 * 1000L
    }
}

private object EngineWhatsAppFiles : WhatsAppFiles {
    override suspend fun detectSources(): List<WhatsAppSource> = withContext(Dispatchers.IO) {
        WhatsAppScanner.detectWhatsAppFolders().map { WhatsAppSource(it.path, it.variant) }
    }

    override suspend fun scan(source: WhatsAppSource, onProgress: (Int, Long) -> Unit): ScanResult =
        withContext(Dispatchers.IO) {
            WhatsAppScanner.scanWhatsAppFolder(source.path, source.variant) { files, bytes ->
                ensureActive() // Throwing from the callback is how a scan is cancelled.
                onProgress(files, bytes)
            }
        }

    override suspend fun probeWrite(directory: String): ProbeResult = withContext(Dispatchers.IO) {
        WhatsAppScanner.probeWriteAccess(directory).let { ProbeResult(it.writable, it.message) }
    }

    override fun adbMoveScript(stagingDir: String, finalDir: String, expectedFiles: Int): String =
        runCatching {
            AdbFallback.generateAdbMoveScript(stagingDir, finalDir, expectedFiles)
        }.getOrElse { exc ->
            "# Could not generate safe ADB script for these paths: ${exc.message}\n" +
                "# Move files manually from:\n#   $stagingDir\n# to:\n#   $finalDir"
        }

    override suspend fun verify(
        root: String,
        files: List<FileEntry>,
        preserved: Set<String>,
        onProgress: (Int) -> Unit,
    ): VerifyReport {
        val result = verifyRestoredFiles(
            destRoot = Paths.get(root),
            expectedFiles = files,
            deepSha256 = true,
            skipRelPaths = preserved,
            onProgress = { checked, _ -> onProgress(checked) },
        )
        return VerifyReport(
            expected = result.expectedFiles,
            verified = result.verifiedFiles - result.skippedPreservedFiles,
            preserved = result.skippedPreservedFiles,
            missing = result.missing.size,
            mismatched = result.mismatched.size,
            problems = (result.missing + result.mismatched).take(20),
        )
    }
}

private class EngineSettings(private val state: ExternalStateManager) : SettingsStore {
    private val writes = Mutex()
    private val _prefs = MutableStateFlow(state.loadAndroidPrefs())
    override val prefs: StateFlow<AndroidPrefs> = _prefs.asStateFlow()

    override suspend fun tool(): ToolSettings = withContext(Dispatchers.IO) { state.loadToolSettings() }

    override suspend fun updateTool(transform: (ToolSettings) -> ToolSettings) = writes.withLock {
        withContext(Dispatchers.IO) { state.saveToolSettings(transform(state.loadToolSettings())) }
    }

    override suspend fun updatePrefs(transform: (AndroidPrefs) -> AndroidPrefs) = writes.withLock {
        val updated = transform(_prefs.value)
        withContext(Dispatchers.IO) { state.saveAndroidPrefs(updated) }
        _prefs.value = updated
    }
}
