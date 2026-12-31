package io.github.smartm13.wabackup.engine.state

import io.github.smartm13.wabackup.engine.api.SqlDriver
import io.github.smartm13.wabackup.engine.io.ensureDirectory
import io.github.smartm13.wabackup.engine.io.readText
import io.github.smartm13.wabackup.engine.io.writeFileAtomically
import io.github.smartm13.wabackup.format.AndroidPrefs
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.ConfigBundle
import io.github.smartm13.wabackup.format.ConfigBundleException
import io.github.smartm13.wabackup.format.ConfigPayload
import io.github.smartm13.wabackup.format.FormatJson
import io.github.smartm13.wabackup.format.ToolSettings
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

enum class StoredAuthState {
    NONE,
    PLAIN,

    /** Needs [WacfgAuthStore.unlock] before any remote can be used. */
    ENCRYPTED,

    /** The file exists but is not a config bundle. */
    UNREADABLE,
}

/** What an earlier installation left in the external state directory. */
data class ResurrectionReport(
    val stateDir: Path,
    val hasJobsDb: Boolean,
    val totalJobs: Int,
    /** Jobs that are not COMPLETED and can therefore be resumed. */
    val recoverableJobs: Int,
    /** Why the ledger could not be read, or `null`. */
    val jobsDbError: String?,
    val hasConfig: Boolean,
    val authState: StoredAuthState,
) {
    val hasExistingState: Boolean get() = hasJobsDb || hasConfig || authState != StoredAuthState.NONE
    val needsPassphraseUnlock: Boolean get() = authState == StoredAuthState.ENCRYPTED
}

/**
 * Layout of the state directory, which survives uninstalling the app because it lives in shared
 * storage. Upload session URIs authorise writes by themselves, so they stay in [privateDir].
 *
 * @param openLedger opens an existing `jobs.db` to count its jobs in [inspectResurrectionState].
 */
class ExternalStateManager(
    val privateDir: Path,
    val stateDir: Path = Paths.get(DEFAULT_STATE_DIR),
    private val openLedger: (Path) -> SqlDriver,
) {
    val jobsDbPath: Path = stateDir.resolve(JOBS_DB)
    val scratchDir: Path = stateDir.resolve("scratch")
    val configPath: Path = stateDir.resolve(CONFIG_FILE)
    val androidPrefsPath: Path = stateDir.resolve("android_prefs.json")
    val authStorePath: Path = stateDir.resolve(AUTH_FILE)
    val uploadSessionsPath: Path = privateDir.resolve("upload_sessions.json")

    val authStore: WacfgAuthStore = WacfgAuthStore(authStorePath, stateDir)
    val uploadSessionStore: FileUploadSessionStore = FileUploadSessionStore(uploadSessionsPath)

    private val settingsGuard = Any()

    /**
     * Creates the directories and `.nomedia`. It creates no other file, so
     * [inspectResurrectionState] stays meaningful afterwards, as long as `jobs.db` is not opened first.
     */
    fun initialize() {
        ensureDirectory(stateDir)
        ensureDirectory(scratchDir)
        ensureDirectory(privateDir)
        try {
            Files.createFile(stateDir.resolve(".nomedia"))
        } catch (_: FileAlreadyExistsException) {
        }
    }

    /** Missing, unreadable or mistyped settings fall back to their defaults, as in the CLI. */
    fun loadToolSettings(): ToolSettings = synchronized(settingsGuard) { readToolSettings(stateDir) }

    fun saveToolSettings(settings: ToolSettings) = synchronized(settingsGuard) {
        writeFileAtomically(configPath, FormatJson.encodeToString(ToolSettings.serializer(), settings).toByteArray())
    }

    fun loadAndroidPrefs(): AndroidPrefs = synchronized(settingsGuard) {
        try {
            FormatJson.decodeFromString(AndroidPrefs.serializer(), readText(androidPrefsPath))
        } catch (_: IOException) {
            AndroidPrefs()
        } catch (_: SerializationException) {
            AndroidPrefs()
        }
    }

    fun saveAndroidPrefs(prefs: AndroidPrefs) = synchronized(settingsGuard) {
        writeFileAtomically(androidPrefsPath, FormatJson.encodeToString(AndroidPrefs.serializer(), prefs).toByteArray())
    }

    /** Looks for state from an earlier installation. Creates nothing and never throws for bad files. */
    fun inspectResurrectionState(dir: Path = stateDir): ResurrectionReport {
        val db = dir.resolve(JOBS_DB)
        val hasDb = Files.isRegularFile(db)
        var counts = emptyMap<String, Int>()
        var dbError: String? = null
        if (hasDb) {
            try {
                counts = openLedger(db).use { driver ->
                    driver.withConnection { conn ->
                        conn.query("SELECT status, COUNT(*) FROM jobs GROUP BY status") { it.getString(0) to it.getInt(1) }
                    }.toMap()
                }
            } catch (e: Exception) { // drivers throw platform-specific SQL exceptions
                dbError = e.message ?: e.javaClass.simpleName
            }
        }
        return ResurrectionReport(
            stateDir = dir,
            hasJobsDb = hasDb,
            totalJobs = counts.values.sum(),
            recoverableJobs = counts.filterKeys { it != "COMPLETED" }.values.sum(),
            jobsDbError = dbError,
            hasConfig = Files.isRegularFile(dir.resolve(CONFIG_FILE)),
            authState = inspectAuth(dir.resolve(AUTH_FILE)),
        )
    }

    private fun inspectAuth(file: Path): StoredAuthState {
        if (!Files.isRegularFile(file)) return StoredAuthState.NONE
        return try {
            val bundle = readBundleFile(file)
            if (ConfigBundle.isEncrypted(bundle)) StoredAuthState.ENCRYPTED else StoredAuthState.PLAIN
        } catch (_: ConfigBundleException) {
            StoredAuthState.UNREADABLE
        } catch (_: IOException) {
            StoredAuthState.UNREADABLE
        }
    }

    companion object {
        const val DEFAULT_STATE_DIR: String = "/sdcard/Documents/WABackupTool"

        private const val JOBS_DB = "jobs.db"
        private const val AUTH_FILE = "auth_store.wacfg"
        internal const val CONFIG_FILE = "config.json"
    }
}

internal fun readToolSettings(stateDir: Path): ToolSettings {
    val raw = try {
        CompactJson.parseToJsonElement(readText(stateDir.resolve(ExternalStateManager.CONFIG_FILE))) as? JsonObject
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }
    // applySettingsTo() already tolerates missing and mistyped keys one by one.
    return ConfigPayload("", "", raw ?: JsonObject(emptyMap()), emptyMap()).toolSettings
}
