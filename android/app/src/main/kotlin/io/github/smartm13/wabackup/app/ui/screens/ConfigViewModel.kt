package io.github.smartm13.wabackup.app.ui.screens

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.smartm13.wabackup.app.data.DriveSignInAttempt
import io.github.smartm13.wabackup.app.data.DriveSignInRequest
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.VaultState
import io.github.smartm13.wabackup.format.ConfigBundle
import io.github.smartm13.wabackup.format.ConfigPayload
import io.github.smartm13.wabackup.format.DriveCredentials
import io.github.smartm13.wabackup.format.ToolSettings
import io.github.smartm13.wabackup.format.formatBytes
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

private const val MAX_IMPORT_BYTES = 4 * 1024 * 1024

internal class CardMessage(val text: String, val isError: Boolean = false)

internal class ImportPreview(
    val payload: ConfigPayload,
    val newSettings: ToolSettings,
    val currentSettings: ToolSettings,
    /** Remotes that already exist here under the same name. */
    val conflicts: List<String>,
)

/** A saved rclone section. Its contents are secret, so they stay out of the UI state. */
internal data class StoredRemote(val name: String, val type: String) {
    val isDrive: Boolean get() = type == DriveCredentials.DRIVE_TYPE
}

internal class SignInRequestForm(val remoteName: String, val clientId: String, val clientSecret: String)

internal data class ConfigUiState(
    /** Everything in the vault, including remotes that only the command-line tool can use. */
    val storedRemotes: List<StoredRemote> = emptyList(),
    /** Why the vault is [VaultState.CORRUPT]. */
    val vaultProblem: String? = null,
    val stateWritable: Boolean? = null,

    val transferBusy: Boolean = false,
    val transferMessage: CardMessage? = null,
    /** An encrypted bundle that waits for its passphrase. */
    val lockedImport: JsonObject? = null,
    val importError: String? = null,
    val importPreview: ImportPreview? = null,

    val driveMessage: CardMessage? = null,
    val testResults: Map<String, CardMessage> = emptyMap(),
    val testing: Set<String> = emptySet(),
    val unlocking: Boolean = false,
    val unlockError: String? = null,
    /** The page to open in the browser while a sign-in is in progress. */
    val signInUrl: String? = null,
    val signInBusy: Boolean = false,
    val signInError: String? = null,
) {
    /** Names of the Google Drive connections. */
    val remotes: List<String> get() = storedRemotes.filter { it.isDrive }.map { it.name }
}

internal class ConfigViewModel(private val session: EngineSession) : ViewModel() {
    private val _state = MutableStateFlow(ConfigUiState())
    val state: StateFlow<ConfigUiState> = _state.asStateFlow()
    private val vault = session.vault

    /** Everything about signing in is confined to the main thread. */
    private class SignIn(val attemptId: Long, val form: SignInRequestForm, val attempt: DriveSignInAttempt)

    private var lastAttemptId = NO_ATTEMPT

    /** The only attempt that may still save credentials or change the sign-in UI. */
    private var activeAttemptId = NO_ATTEMPT
    private var signIn: SignIn? = null

    /** Owns the attempt: waits for the browser, and is the parent of a pasted address being checked. */
    private var signInJob: Job? = null

    init {
        viewModelScope.launch { vault.state.collect { reloadRemotes() } }
        checkStateFolder()
    }

    fun checkStateFolder() {
        viewModelScope.launch {
            val writable = withContext(Dispatchers.IO) { Files.isWritable(session.stateDir) }
            _state.update { it.copy(stateWritable = writable) }
        }
    }

    private suspend fun reloadRemotes() {
        val vaultState = vault.state.value
        val onError = { error: String ->
            _state.update {
                if (vaultState == VaultState.CORRUPT) {
                    it.copy(storedRemotes = emptyList(), vaultProblem = error)
                } else {
                    it.copy(storedRemotes = emptyList(), driveMessage = CardMessage(error, isError = true))
                }
            }
        }
        attempt(onError) {
            // Reading a corrupt vault fails with the reason.
            val readable = vaultState == VaultState.OPEN || vaultState == VaultState.CORRUPT
            val sections = if (readable) vault.exportRemotes() else emptyMap()
            val stored = sections.map { (name, section) -> StoredRemote(name, section["type"].orEmpty()) }
            _state.update { it.copy(storedRemotes = stored, vaultProblem = null) }
        }
    }

    // ------------------------------------------------------------------ export

    /**
     * Exports the settings and exactly the remotes in [remoteNames], which the user has seen and chosen.
     * Calls [onReady] with the bundle on the main thread. A `null` [passphrase] leaves it unencrypted.
     */
    fun export(remoteNames: List<String>, passphrase: String?, onReady: (JsonObject) -> Unit) = transfer {
        val stored = if (remoteNames.isEmpty()) emptyMap() else vault.exportRemotes()
        val missing = remoteNames.filterNot { it in stored }
        if (missing.isNotEmpty()) throw IOException("No longer saved on this phone: ${missing.joinToString()}. Export again.")
        val settings = session.settings.tool()
        val bundle = withContext(Dispatchers.Default) {
            ConfigBundle.buildConfigBundle(
                toolSettings = settings,
                rcloneRemotes = stored,
                passphrase = passphrase.orEmpty(),
                selectedRemotes = remoteNames,
                includeRclone = remoteNames.isNotEmpty(),
                sourceHost = session.platform.deviceName,
            )
        }
        onReady(bundle)
    }

    fun writeExport(resolver: ContentResolver, uri: Uri, bundle: JsonObject) = transfer {
        withContext(Dispatchers.IO) {
            val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("The file could not be opened")
            stream.use { it.write(ConfigBundle.bundleToFileText(bundle).toByteArray()) }
        }
        showTransferMessage("Setup saved. On the other phone, open Config and choose Import file.")
    }

    fun showTransferMessage(text: String, isError: Boolean = false) =
        _state.update { it.copy(transferMessage = CardMessage(text, isError)) }

    // ------------------------------------------------------------------ import

    fun readImport(resolver: ContentResolver, uri: Uri) = transfer {
        val text = withContext(Dispatchers.IO) {
            val stream = resolver.openInputStream(uri) ?: throw IOException("The file could not be opened")
            stream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    if (out.size() > MAX_IMPORT_BYTES) throw IOException("This file is too large to be a setup file")
                }
                out.toString(Charsets.UTF_8.name())
            }
        }
        openImport(text)
    }

    fun readImport(text: String) = transfer { openImport(text) }

    private suspend fun openImport(text: String) {
        val bundle = withContext(Dispatchers.Default) { ConfigBundle.parseBundleInput(text) }
        if (ConfigBundle.isEncrypted(bundle)) {
            _state.update { it.copy(lockedImport = bundle, importError = null) }
        } else {
            preview(bundle, "")
        }
    }

    fun unlockImport(passphrase: String) {
        val bundle = _state.value.lockedImport ?: return
        if (_state.value.transferBusy) return
        _state.update { it.copy(transferBusy = true, importError = null) }
        viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(importError = error) } }) { preview(bundle, passphrase) }
            _state.update { it.copy(transferBusy = false) }
        }
    }

    private suspend fun preview(bundle: JsonObject, passphrase: String) {
        val payload = withContext(Dispatchers.Default) { ConfigBundle.unpackConfigBundle(bundle, passphrase) }
        val current = session.settings.tool()
        val existing = if (vault.state.value == VaultState.OPEN) vault.exportRemotes().keys else emptySet()
        val preview = ImportPreview(
            payload = payload,
            newSettings = payload.applySettingsTo(current),
            currentSettings = current,
            conflicts = payload.rcloneRemotes.keys.filter { it in existing },
        )
        _state.update { it.copy(lockedImport = null, importError = null, importPreview = preview) }
    }

    fun cancelImport() = _state.update { it.copy(lockedImport = null, importPreview = null, importError = null) }

    /** [newVaultPassphrase] is used only if this phone has no stored connections yet; `null` means unencrypted. */
    fun applyImport(replaceExisting: Boolean, newVaultPassphrase: String?) {
        val preview = _state.value.importPreview ?: return
        _state.update { it.copy(importPreview = null) }
        transfer {
            val remotes = preview.payload.rcloneRemotes
            val result = if (remotes.isEmpty()) {
                null
            } else {
                if (vault.state.value == VaultState.EMPTY) vault.initialize(newVaultPassphrase)
                vault.importRemotes(remotes, replaceExisting)
            }
            session.settings.updateTool { preview.payload.applySettingsTo(it) }
            reloadRemotes()
            val lines = listOfNotNull(
                "Settings applied.",
                result?.added?.takeIf { it.isNotEmpty() }?.let { "Added: ${it.joinToString()}." },
                result?.replaced?.takeIf { it.isNotEmpty() }?.let { "Replaced: ${it.joinToString()}." },
                result?.kept?.takeIf { it.isNotEmpty() }?.let { "Kept as they were: ${it.joinToString()}." },
                "Test the connection before you rely on it.".takeIf { result != null },
            )
            showTransferMessage(lines.joinToString(" "))
        }
    }

    private fun transfer(block: suspend () -> Unit) {
        if (_state.value.transferBusy) return
        _state.update { it.copy(transferBusy = true, transferMessage = null) }
        viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(transferMessage = CardMessage(error, isError = true)) } }, block)
            _state.update { it.copy(transferBusy = false) }
        }
    }

    // ------------------------------------------------------------------ vault

    fun unlockVault(passphrase: String) {
        if (_state.value.unlocking) return
        _state.update { it.copy(unlocking = true, unlockError = null) }
        viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(unlockError = error) } }) {
                if (!vault.unlock(passphrase)) _state.update { it.copy(unlockError = "That passphrase does not match, or the file is damaged.") }
            }
            _state.update { it.copy(unlocking = false) }
        }
    }

    fun resetVault() = drive {
        vault.reset()
        _state.update { it.copy(driveMessage = CardMessage("Saved connections were removed. Connect Google Drive again.")) }
    }

    /** For a vault that no passphrase can open. The damaged file is kept under a new name. */
    fun backUpAndResetVault() = drive {
        val keptAs = vault.backUpCorruptAndReset()
        _state.update { it.copy(driveMessage = CardMessage("The damaged file was kept as $keptAs. Connect Google Drive again.")) }
    }

    // ------------------------------------------------------------------ Google Drive

    /** Client details of an existing connection, to prefill a reconnect. */
    suspend fun formFor(remoteName: String): SignInRequestForm? {
        var form: SignInRequestForm? = null
        attempt({ error -> _state.update { it.copy(driveMessage = CardMessage(error, isError = true)) } }) {
            form = vault.load(remoteName)?.let { SignInRequestForm(it.remoteName, it.clientId, it.clientSecret) }
        }
        return form
    }

    /** [newVaultPassphrase] as in [applyImport]. */
    fun connect(form: SignInRequestForm, newVaultPassphrase: String?) {
        if (activeAttemptId != NO_ATTEMPT) return
        val attemptId = ++lastAttemptId
        activeAttemptId = attemptId
        _state.update { it.copy(signInBusy = true, driveMessage = null) }
        signInJob = viewModelScope.launch {
            attempt({ error -> failSignIn(attemptId, error) }) {
                if (vault.state.value == VaultState.EMPTY) vault.initialize(newVaultPassphrase)
                // NonCancellable: a listener that is already open must reach use(), which closes it.
                val opened = withContext(NonCancellable) {
                    session.driveSignIn.begin(DriveSignInRequest(form.remoteName, form.clientId, form.clientSecret))
                }
                opened.use { current ->
                    if (attemptId != activeAttemptId) return@attempt
                    signIn = SignIn(attemptId, form, current)
                    _state.update { it.copy(signInUrl = current.authorizationUrl, signInBusy = false) }
                    finishSignIn(attemptId, form, current.awaitRedirect())
                }
            }
        }
    }

    /** For when the browser could not return to the app by itself. */
    fun completeSignIn(pastedUrl: String) {
        val current = signIn ?: return
        val owner = signInJob ?: return
        val attemptId = current.attemptId
        if (attemptId != activeAttemptId || _state.value.signInBusy) return
        _state.update { it.copy(signInBusy = true, signInError = null) }
        viewModelScope.launch(owner) {
            attempt({ error -> if (attemptId == activeAttemptId) _state.update { it.copy(signInBusy = false, signInError = error) } }) {
                val credentials = current.attempt.completeWith(pastedUrl.trim())
                if (finishSignIn(attemptId, current.form, credentials)) owner.cancel() // Stops waiting for the browser.
            }
        }
    }

    fun cancelSignIn() {
        // Once an attempt has been claimed by finishSignIn() its dialog is gone and it must run to its end.
        if (activeAttemptId == NO_ATTEMPT) return
        endAttempt()
        signInJob?.cancel()
    }

    /**
     * Saves the result of [attemptId], unless that attempt was cancelled or the other route (browser or
     * pasted address) was faster. Claiming the attempt before saving makes sure that only one succeeds.
     *
     * @return whether this call claimed the attempt.
     */
    private suspend fun finishSignIn(attemptId: Long, form: SignInRequestForm, credentials: DriveCredentials): Boolean {
        if (attemptId != activeAttemptId) return false
        endAttempt()
        attempt({ error -> _state.update { it.copy(driveMessage = CardMessage(error, isError = true)) } }) {
            saveSignIn(credentials, form)
        }
        return true
    }

    private fun failSignIn(attemptId: Long, error: String) {
        if (attemptId != activeAttemptId) return
        endAttempt()
        _state.update { it.copy(driveMessage = CardMessage(error, isError = true)) }
    }

    /** Invalidates the active attempt and closes its dialog. */
    private fun endAttempt() {
        activeAttemptId = NO_ATTEMPT
        signIn = null
        _state.update { it.copy(signInUrl = null, signInBusy = false, signInError = null) }
    }

    private suspend fun saveSignIn(credentials: DriveCredentials, form: SignInRequestForm) {
        // A reconnect keeps settings such as the root folder.
        val merged = vault.load(form.remoteName)?.copy(
            clientId = credentials.clientId,
            clientSecret = credentials.clientSecret,
            accessToken = credentials.accessToken,
            refreshToken = credentials.refreshToken,
            tokenType = credentials.tokenType,
            expiryIso = credentials.expiryIso,
            scope = credentials.scope,
        )
        vault.save(merged ?: credentials)
        reloadRemotes()
        _state.update {
            it.copy(
                driveMessage = CardMessage("${form.remoteName} is signed in. Test the connection to check access."),
                testResults = it.testResults - form.remoteName,
            )
        }
    }

    fun testConnection(remoteName: String) {
        if (remoteName in _state.value.testing) return
        _state.update { it.copy(testing = it.testing + remoteName, testResults = it.testResults - remoteName) }
        viewModelScope.launch {
            var result = CardMessage("Not checked", isError = true)
            attempt({ result = CardMessage(it, isError = true) }) {
                val space = session.providers.drive(remoteName).checkSpace("", 0)
                result = CardMessage(
                    space.availableBytes?.let { "Google Drive answered · ${formatBytes(it)} free" }
                        ?: "Google Drive answered · free space not reported",
                )
            }
            _state.update { it.copy(testing = it.testing - remoteName, testResults = it.testResults + (remoteName to result)) }
        }
    }

    fun removeRemote(remoteName: String) = drive {
        vault.delete(remoteName)
        reloadRemotes()
    }

    private fun drive(block: suspend () -> Unit) {
        _state.update { it.copy(driveMessage = null) }
        viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(driveMessage = CardMessage(error, isError = true)) } }, block)
        }
    }

    override fun onCleared() {
        activeAttemptId = NO_ATTEMPT
        signIn?.attempt?.close()
    }

    private companion object {
        const val NO_ATTEMPT = 0L
    }
}
