package io.github.smartm13.wabackup.engine.state

import io.github.smartm13.wabackup.engine.api.AuthStore
import io.github.smartm13.wabackup.engine.io.readText
import io.github.smartm13.wabackup.engine.io.writeFileAtomically
import io.github.smartm13.wabackup.format.ConfigBundle
import io.github.smartm13.wabackup.format.ConfigBundleException
import io.github.smartm13.wabackup.format.DriveCredentials
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** The credentials need [WacfgAuthStore.unlock], or no storage mode has been chosen yet. */
class AuthStoreLockedException(message: String) : IOException(message)

data class RemoteImportResult(
    val added: List<String>,
    val updated: List<String>,
    val skipped: List<String>,
)

/**
 * Keeps rclone remotes in a config bundle (`auth_store.wacfg`) that the CLI can import too.
 *
 * The bundle is encrypted with a passphrase that is held only in memory. Storing it unencrypted
 * needs an explicit [usePlainStorage]; that choice persists because the file itself is then plain.
 *
 * The non-suspending members block: they read files, and changing or opening an encrypted bundle
 * runs PBKDF2.
 */
class WacfgAuthStore(private val bundleFile: Path, private val stateDir: Path) : AuthStore {
    private val guard = Any()
    private var passphrase: String? = null
    private var plainChosen = false

    /** Decrypted remotes, or `null` until the bundle has been opened. */
    private var opened: Map<String, Map<String, String>>? = null

    val hasStoredBundle: Boolean get() = Files.isRegularFile(bundleFile)

    /** True if an encrypted bundle exists and has not been unlocked in this process. */
    val isLocked: Boolean
        get() = synchronized(guard) {
            try {
                opened == null && readBundle()?.let(ConfigBundle::isEncrypted) == true
            } catch (_: IOException) {
                false // unreadable, which a passphrase cannot fix
            }
        }

    /**
     * True if a stored bundle exists but no passphrase can open it: it is unreadable, larger than any
     * bundle we write, or malformed. Such a store is neither empty nor open; only [discardBundle] or
     * replacing the file gets it working again.
     */
    val isCorrupt: Boolean
        get() = synchronized(guard) {
            try {
                readBundle()?.let(ConfigBundle::requireWellFormed)
                false
            } catch (_: IOException) {
                true
            }
        }

    /**
     * Opens an encrypted bundle. Without a stored bundle, [passphrase] will encrypt the first save.
     * A plain bundle is opened and stays plain; use [setPassphrase] to encrypt it.
     *
     * @throws ConfigBundleException if the passphrase is wrong or the bundle is corrupt.
     */
    fun unlock(passphrase: String) {
        require(passphrase.isNotEmpty()) { "Passphrase must not be empty" }
        synchronized(guard) {
            val bundle = readBundle()
            if (bundle == null) {
                this.passphrase = passphrase
                plainChosen = false
                return
            }
            opened = ConfigBundle.unpackConfigBundle(bundle, passphrase).rcloneRemotes
            if (ConfigBundle.isEncrypted(bundle)) {
                this.passphrase = passphrase
                plainChosen = false
            } else {
                plainChosen = true
            }
        }
    }

    /** Forgets the passphrase and the decrypted remotes. */
    fun lock() = synchronized(guard) {
        passphrase = null
        opened = null
    }

    /** Encrypts the store with a new passphrase. It must be unlocked, plain or empty. */
    fun setPassphrase(passphrase: String) {
        require(passphrase.isNotEmpty()) { "Passphrase must not be empty" }
        synchronized(guard) { persist(openRemotes(), passphrase) }
    }

    /** Explicit opt-in to storing credentials unencrypted in shared storage. */
    fun usePlainStorage() = synchronized(guard) { persist(openRemotes(), null) }

    /** Deletes the stored bundle, e.g. when its passphrase is lost. */
    fun discardBundle() = synchronized(guard) {
        Files.deleteIfExists(bundleFile)
        passphrase = null
        plainChosen = false
        opened = null
    }

    /** All rclone sections, including remotes that are not Google Drive, for a config export. */
    fun exportRemotes(): Map<String, Map<String, String>> = synchronized(guard) { openRemotes() }

    /** Merges rclone sections, e.g. from a config bundle or `rclone.conf`. */
    fun importRemotes(remotes: Map<String, Map<String, String>>, overwriteExisting: Boolean = false): RemoteImportResult =
        synchronized(guard) {
            val current = openRemotes()
            val (existing, added) = remotes.keys.partition { it in current }
            val incoming = if (overwriteExisting) remotes else remotes.filterKeys { it in added }
            if (incoming.isNotEmpty()) save(current + incoming)
            RemoteImportResult(
                added = added,
                updated = if (overwriteExisting) existing else emptyList(),
                skipped = if (overwriteExisting) emptyList() else existing,
            )
        }

    /** Names of the Google Drive remotes. */
    override suspend fun listRemotes(): List<String> = locked {
        openRemotes().filterValues { it["type"] == DriveCredentials.DRIVE_TYPE }.keys.toList()
    }

    override suspend fun load(remoteName: String): DriveCredentials? = locked {
        openRemotes()[remoteName]
            ?.takeIf { it["type"] == DriveCredentials.DRIVE_TYPE }
            ?.let { DriveCredentials.fromRcloneSection(remoteName, it) }
    }

    override suspend fun save(credentials: DriveCredentials) = locked {
        save(openRemotes() + (credentials.remoteName to credentials.toRcloneSection()))
    }

    override suspend fun delete(remoteName: String) = locked {
        val current = openRemotes()
        if (remoteName in current) save(current - remoteName)
    }

    private suspend fun <T> locked(block: () -> T): T =
        withContext(Dispatchers.IO) { synchronized(guard) { block() } }

    private fun readBundle(): JsonObject? =
        if (hasStoredBundle) readBundleFile(bundleFile) else null

    private fun openRemotes(): Map<String, Map<String, String>> {
        opened?.let { return it }
        val bundle = readBundle() ?: return emptyMap()
        if (ConfigBundle.isEncrypted(bundle)) {
            throw AuthStoreLockedException("Saved credentials are encrypted; enter the passphrase to unlock them.")
        }
        plainChosen = true
        return ConfigBundle.unpackConfigBundle(bundle).rcloneRemotes.also { opened = it }
    }

    private fun save(remotes: Map<String, Map<String, String>>) {
        if (passphrase == null && !plainChosen) {
            throw AuthStoreLockedException("Set a passphrase, or choose unencrypted storage, before saving credentials.")
        }
        persist(remotes, passphrase)
    }

    private fun persist(remotes: Map<String, Map<String, String>>, newPassphrase: String?) {
        val bundle = ConfigBundle.buildConfigBundle(readToolSettings(stateDir), remotes, newPassphrase.orEmpty())
        val content = ConfigBundle.bundleToFileText(bundle).toByteArray()
        if (content.size > MAX_BUNDLE_FILE_BYTES) throw ConfigBundleException("Too many remotes to store.")
        writeFileAtomically(bundleFile, content, ownerOnly = true)
        opened = remotes
        passphrase = newPassphrase
        plainChosen = newPassphrase == null
    }
}

/** Files in shared storage can be replaced by anything, so do not load an arbitrarily large one. */
private const val MAX_BUNDLE_FILE_BYTES = ConfigBundle.MAX_INFLATED_BYTES

/** @throws ConfigBundleException if [file] is too large or not a config bundle. */
internal fun readBundleFile(file: Path): JsonObject {
    if (Files.size(file) > MAX_BUNDLE_FILE_BYTES) throw ConfigBundleException("The stored credentials file is too large.")
    return ConfigBundle.parseBundleInput(readText(file))
}
