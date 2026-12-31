package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.UploadSession
import io.github.smartm13.wabackup.engine.state.AuthStoreLockedException
import io.github.smartm13.wabackup.engine.state.ExternalStateManager
import io.github.smartm13.wabackup.engine.state.FileUploadSessionStore
import io.github.smartm13.wabackup.engine.state.StoredAuthState
import io.github.smartm13.wabackup.engine.store.SqlJobStore
import io.github.smartm13.wabackup.format.AndroidPrefs
import io.github.smartm13.wabackup.format.ConfigBundle
import io.github.smartm13.wabackup.format.ConfigBundleException
import io.github.smartm13.wabackup.format.DriveCredentials
import io.github.smartm13.wabackup.format.ToolSettings
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ExternalStateTest {
    @TempDir
    lateinit var dir: Path

    private val credentials = DriveCredentials("gdrive", clientId = "id", accessToken = "at", refreshToken = "SECRET_REFRESH")
    private val other = mapOf("sd card" to mapOf("type" to "local", "nounc" to "true"))

    /** A fresh instance, like a new process or a reinstalled app. */
    private fun manager() = ExternalStateManager(dir.resolve("private"), dir.resolve("state"), ::JdbcSqlDriver)

    private fun bundleText() = readFile(dir.resolve("state/auth_store.wacfg"))

    @Test
    fun `a fresh directory has nothing to resurrect, even after initialize`() {
        val state = manager()
        assertFalse(state.inspectResurrectionState().hasExistingState)
        state.initialize()
        state.initialize()
        assertTrue(Files.exists(dir.resolve("state/.nomedia")) && Files.isDirectory(dir.resolve("state/scratch")))
        val report = state.inspectResurrectionState()
        assertFalse(report.hasExistingState)
        assertFalse(Files.exists(state.jobsDbPath), "inspecting must not create a ledger")
    }

    @Test
    fun `state of a previous installation is recognised`() = runBlocking {
        manager().run {
            initialize()
            saveToolSettings(ToolSettings(defaultProvider = "gdrive"))
            SqlJobStore(JdbcSqlDriver(jobsDbPath)).use { store ->
                store.createJob(jobRecord("done", JobStatus.COMPLETED), emptyList(), emptyList())
                store.createJob(jobRecord("paused", JobStatus.PAUSED), emptyList(), emptyList())
                store.createJob(jobRecord("killed", JobStatus.RUNNING), emptyList(), emptyList())
            }
            authStore.unlock("pass")
            authStore.save(credentials)
        }

        val reinstalled = manager()
        val report = reinstalled.inspectResurrectionState()
        assertEquals(3, report.totalJobs)
        assertEquals(2, report.recoverableJobs)
        assertTrue(report.hasConfig && report.needsPassphraseUnlock && report.hasExistingState)
        assertNull(report.jobsDbError)
        assertEquals("gdrive", reinstalled.loadToolSettings().defaultProvider)

        assertTrue(reinstalled.authStore.isLocked)
        reinstalled.authStore.unlock("pass")
        assertEquals(credentials, reinstalled.authStore.load("gdrive"))
    }

    @Test
    fun `damaged state is reported instead of thrown`() {
        val state = manager()
        state.initialize()
        writeFile(state.jobsDbPath, "this is not a database, but it is long enough to look like one".repeat(20))
        writeFile(state.authStorePath, "{broken")
        writeFile(state.configPath, "{broken")
        writeFile(state.androidPrefsPath, "[]")

        val report = state.inspectResurrectionState()
        assertNotNull(report.jobsDbError)
        assertEquals(StoredAuthState.UNREADABLE, report.authState)
        assertEquals(ToolSettings(), state.loadToolSettings())
        assertEquals(AndroidPrefs(), state.loadAndroidPrefs())
        assertFalse(state.authStore.isLocked)
        assertThrows(ConfigBundleException::class.java) { state.authStore.exportRemotes() }
    }

    @Test
    fun `config json is shared with the CLI`() {
        val state = manager()
        val settings = ToolSettings("gdrive", "remote", "WhatsApp Backups/फ़ोन", 200, 1)
        state.saveToolSettings(settings)
        val script = """
            import sys
            from pathlib import Path
            from wa_backup.config_bundle import load_tool_settings, save_tool_settings
            print(sorted(load_tool_settings(Path(sys.argv[1])).items()))
            save_tool_settings({"default_shard_mib": 64}, Path(sys.argv[1]))
        """
        val seen = PythonCli.run(script, dir.resolve("state"))
        assertTrue("('default_master_dir', 'WhatsApp Backups/फ़ोन')" in seen, seen)
        assertEquals(settings.copy(defaultShardMib = 64), state.loadToolSettings())

        state.saveAndroidPrefs(AndroidPrefs(mapOf("installed" to true), keepScreenOn = true))
        assertEquals(AndroidPrefs(mapOf("installed" to true), keepScreenOn = true), manager().loadAndroidPrefs())
    }

    @Test
    fun `credentials are never stored unencrypted without an explicit choice`() = runBlocking {
        val store = manager().authStore
        assertFalse(store.hasStoredBundle || store.isLocked)
        assertThrows(AuthStoreLockedException::class.java) { runBlocking { store.save(credentials) } }
        assertFalse(store.hasStoredBundle)

        store.usePlainStorage()
        store.save(credentials)
        assertTrue("SECRET_REFRESH" in bundleText())

        // The choice survives a restart, and can be revoked.
        val restarted = manager().authStore
        assertFalse(restarted.isLocked)
        restarted.save(credentials.copy(accessToken = "at2"))
        restarted.setPassphrase("pass")
        assertFalse("SECRET_REFRESH" in bundleText())
        assertEquals("at2", restarted.load("gdrive")?.accessToken)
        assertTrue(manager().authStore.isLocked)
    }

    @Test
    fun `a locked store refuses access and keeps its content`() = runBlocking {
        manager().authStore.run {
            unlock("pass")
            save(credentials)
        }
        val before = bundleText()
        val store = manager().authStore
        assertThrows(AuthStoreLockedException::class.java) { runBlocking { store.load("gdrive") } }
        assertThrows(AuthStoreLockedException::class.java) { runBlocking { store.save(credentials) } }
        assertThrows(AuthStoreLockedException::class.java) { store.usePlainStorage() }
        assertThrows(ConfigBundleException::class.java) { store.unlock("wrong") }
        assertTrue(store.isLocked)
        assertEquals(before, bundleText())

        store.unlock("pass")
        assertEquals(listOf("gdrive"), store.listRemotes())
        store.lock()
        assertTrue(store.isLocked)
        store.discardBundle()
        assertFalse(store.hasStoredBundle || store.isLocked)
    }

    @Test
    fun `a corrupt store is reported as such, not as open or empty`() = runBlocking {
        val state = manager()
        val store = state.authStore
        assertFalse(store.isCorrupt, "missing is not corrupt")
        store.unlock("pass")
        store.save(credentials)
        assertFalse(store.isCorrupt)
        assertFalse(manager().authStore.isCorrupt, "locked is not corrupt")

        val good = bundleText()
        val withoutSalt = good.replace("\"salt\"", "\"no_salt\"")
        val badBase64 = good.replace(Regex("\"nonce\": \"[^\"]*\""), "\"nonce\": \"***\"")
        assertTrue(withoutSalt != good && badBase64 != good)
        val oversized = good + " ".repeat(ConfigBundle.MAX_INFLATED_BYTES)
        for (bad in listOf("", "{broken", "[]", """{"format":"other"}""", withoutSalt, badBase64, oversized)) {
            writeFile(state.authStorePath, bad)
            val reopened = manager().authStore
            assertTrue(reopened.isCorrupt && reopened.hasStoredBundle, bad.take(80))
            assertThrows(ConfigBundleException::class.java) { reopened.unlock("pass") }
            assertEquals(bad.length, bundleText().length, "the damaged file is kept")
        }
        assertEquals(StoredAuthState.UNREADABLE, manager().inspectResurrectionState().authState)

        manager().authStore.run {
            retryWhileLocked { discardBundle() }
            assertFalse(isCorrupt || hasStoredBundle)
        }
    }

    @Test
    fun `remotes import and export losslessly`() = runBlocking {
        val store = manager().authStore
        store.unlock("pass")
        store.save(credentials)

        val incoming = other + ("gdrive" to mapOf("type" to "drive", "client_id" to "new"))
        val kept = store.importRemotes(incoming)
        assertEquals(listOf("sd card") to listOf("gdrive"), kept.added to kept.skipped)
        assertEquals("id", store.load("gdrive")?.clientId)
        assertEquals(listOf("gdrive"), store.importRemotes(incoming, overwriteExisting = true).updated.filter { it == "gdrive" })
        assertEquals("new", store.load("gdrive")?.clientId)
        assertEquals(incoming, store.exportRemotes())
        assertEquals(listOf("gdrive"), store.listRemotes(), "only Drive remotes can be used")
        assertNull(store.load("sd card"))

        store.delete("gdrive")
        val payload = ConfigBundle.unpackConfigBundle(ConfigBundle.parseBundleInput(bundleText()), "pass")
        assertEquals(other, payload.rcloneRemotes)
    }

    @Test
    fun `a file that another process has open for a moment is still replaced`() {
        val file = dir.resolve("private/upload_sessions.json")
        val store = FileUploadSessionStore(file)
        val session = UploadSession("job/1", "job", "https://upload/1", 100, "md5", 0, 1)
        store.put(session)
        val reader = FileInputStream(file.toFile()) // on Windows, this blocks a rename over the file
        val closing = thread {
            Thread.sleep(80)
            reader.close()
        }
        store.put(session.copy(confirmedBytes = 42))
        closing.join()
        assertEquals(42, FileUploadSessionStore(file).get("job/1")?.confirmedBytes)
    }

    @Test
    fun `upload sessions persist and tolerate concurrent use`() {
        val file = dir.resolve("private/upload_sessions.json")
        val store = FileUploadSessionStore(file)
        fun session(job: String, shard: Int) = UploadSession("$job/$shard", job, "https://upload/$shard", 100, "md5", 0, 1)

        val pool = Executors.newFixedThreadPool(6)
        try {
            pool.invokeAll((0 until 30).map { i -> Callable { store.put(session("job${i % 2}", i)) } }).forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        store.put(session("job0", 0).copy(confirmedBytes = 42))
        store.remove("job1/1")

        val reopened = FileUploadSessionStore(file)
        assertEquals(42, reopened.get("job0/0")?.confirmedBytes)
        assertNull(reopened.get("job1/1"))
        assertEquals(session("job1", 29), reopened.get("job1/29"))
        reopened.removeForJob("job1")
        assertNull(FileUploadSessionStore(file).get("job1/29"))
        assertNotNull(FileUploadSessionStore(file).get("job0/28"))

        writeFile(file, "garbage")
        assertNull(FileUploadSessionStore(file).get("job0/0"))
    }
}
