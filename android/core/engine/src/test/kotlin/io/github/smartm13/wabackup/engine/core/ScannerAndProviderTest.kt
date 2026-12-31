package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.api.ShardIssueKind
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.local.LocalStorageProvider
import io.github.smartm13.wabackup.engine.local.summarizeBackup
import io.github.smartm13.wabackup.engine.scan.WhatsAppFolder
import io.github.smartm13.wabackup.engine.scan.WhatsAppScanner
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.MsgstoreInfo
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.computeFileHashes
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ScannerAndProviderTest {
    @TempDir
    lateinit var dir: Path
    private val provider = LocalStorageProvider(JvmPlatformInfo())

    // ------------------------------------------------------------------ scanner

    @Test
    fun `scan matches the CLI`() {
        val src = dir.resolve("src")
        writeFile(src.resolve("Databases/msgstore-2026-12-30.1.db.crypt14"), "older", T0_NS)
        writeFile(src.resolve("Databases/msgstore.db.crypt14"), "newest", T0_NS + 90 * SECOND_NS + 123_456_700)
        writeFile(src.resolve("Databases/.wa_tmp_1_abcdef01"), "junk")
        writeFile(src.resolve("Media/msgstore.db.crypt15"), "not in Databases", T0_NS + 999 * SECOND_NS)
        writeFile(src.resolve("Media/\uFF5E.jpg"), "x")
        writeFile(src.resolve("Media/\uD83D\uDE00.jpg"), ByteArray(5000))
        writeFile(src.resolve("Media/Sent/deep/a.txt"), "deep")
        writeFile(src.resolve("root file.txt"), "root")
        Files.createDirectories(src.resolve("Media/Empty/Nested"))

        val result = WhatsAppScanner.scanWhatsAppFolder(src.toString())
        val expected = CompactJson.parseToJsonElement(
            PythonCli.run(
                """
                import json, sys
                from dataclasses import asdict
                from wa_backup.scanner import scan_whatsapp_folder
                print(json.dumps(asdict(scan_whatsapp_folder(sys.argv[1]))))
                """,
                src,
            ),
        ).jsonObject

        fun <T> cli(key: String, serializer: kotlinx.serialization.KSerializer<T>) =
            CompactJson.decodeFromJsonElement(serializer, expected.getValue(key))
        // Python walks siblings in the same order; mtimes go through a double there.
        assertEquals(
            expected.getValue("files").jsonArray.map { CompactJson.decodeFromJsonElement(FileEntry.serializer(), it).relPath },
            result.files.map { it.relPath },
        )
        assertEquals(cli("latest_msgstore", MsgstoreInfo.serializer()), result.latestMsgstore)
        for (key in listOf("empty_dirs", "total_dirs", "total_bytes", "estimated_tar_bytes", "breakdown", "largest_file_bytes")) {
            val actual = CompactJson.encodeToJsonElement(io.github.smartm13.wabackup.format.ScanResult.serializer(), result)
            assertEquals(expected[key], actual.jsonObject[key], key)
        }
        assertEquals("Databases/msgstore.db.crypt14", result.latestMsgstore?.relPath)
        assertFalse(result.hasErrors)
        assertThrows(FileNotFoundException::class.java) { WhatsAppScanner.scanWhatsAppFolder(dir.resolve("none").toString()) }
    }

    @Test
    fun `an unreadable folder is an error, never silently skipped`() {
        val src = dir.resolve("src")
        writeFile(src.resolve("Media/ok.jpg"), "ok")
        val locked = src.resolve("Media/Private")
        writeFile(locked.resolve("secret.jpg"), "secret")
        val restore = denyListing(locked)
        try {
            assumeTrue(runCatching { Files.newDirectoryStream(locked).close() }.isFailure, "cannot deny access here")
            val result = WhatsAppScanner.scanWhatsAppFolder(src.toString())
            assertEquals(listOf("Media/ok.jpg"), result.files.map { it.relPath })
            assertTrue(result.errors.single().startsWith("Directory unreadable: $locked"), result.errors.toString())
            assertTrue(result.emptyDirs.isEmpty())
        } finally {
            restore()
        }
    }

    private fun denyListing(path: Path): () -> Unit {
        val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        if (acl != null) {
            val original = acl.acl
            val deny = AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(Files.getOwner(path))
                .setPermissions(AclEntryPermission.LIST_DIRECTORY).build()
            val everyone = path.fileSystem.userPrincipalLookupService
                .lookupPrincipalByName(System.getProperty("user.name"))
            acl.acl = listOf(deny, AclEntry.newBuilder(deny).setPrincipal(everyone).build()) + original
            return { acl.acl = original }
        }
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("---------"))
        return { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x")) }
    }

    @Test
    fun `detection lists existing folders once`() {
        val real = Files.createDirectories(dir.resolve("WhatsApp"))
        val business = Files.createDirectories(dir.resolve("WhatsApp Business"))
        val candidates = listOf(
            WhatsAppFolder(real.toString(), "a"),
            WhatsAppFolder(dir.resolve("x/../WhatsApp").toString(), "missing parent on POSIX, same folder on Windows"),
            WhatsAppFolder("$real/.", "same"),
            WhatsAppFolder(dir.resolve("absent").toString(), "none"),
            WhatsAppFolder(business.toString(), "b"),
        )
        assertEquals(listOf("a", "b"), WhatsAppScanner.detectWhatsAppFolders(candidates).map { it.variant })
        assertEquals(WhatsAppScanner.DEFAULT_WHATSAPP_BUSINESS_DEST, WhatsAppScanner.defaultDestForVariant("com.whatsapp.w4b"))
        assertEquals(WhatsAppScanner.DEFAULT_WHATSAPP_DEST, WhatsAppScanner.defaultDestForVariant("com.whatsapp (legacy)"))
    }

    @Test
    fun `write probe leaves nothing behind`() {
        val existing = Files.createDirectories(dir.resolve("media"))
        assertTrue(WhatsAppScanner.probeWriteAccess(existing.resolve("com.whatsapp/WhatsApp").toString()).writable)
        assertTrue(WhatsAppScanner.probeWriteAccess(existing.toString()).writable)
        assertEquals(emptyList<String>(), fileNames(existing))

        writeFile(dir.resolve("file"), "x")
        assertFalse(WhatsAppScanner.probeWriteAccess(dir.resolve("file/WhatsApp").toString()).writable)
    }

    // ------------------------------------------------------------------ local provider

    @Test
    fun `local provider copies, verifies and reports errors`() = runBlocking {
        writeFile(dir.resolve("in.bin"), ByteArray(3_000_000) { it.toByte() })
        val hashes = computeFileHashes(dir.resolve("in.bin"))
        val target = provider.join(dir.toString(), "master", "shards", "shard_0000.tar")
        provider.uploadFile(dir.resolve("in.bin"), target, hashes.md5)

        val good = ShardInfo(0, "shard_0000.tar", 1, 3_000_000, 3_000_000, hashes.sha256, hashes.md5)
        val shardsDir = provider.join(dir.toString(), "master", "shards")
        assertTrue(provider.verifyRemoteShards(shardsDir, listOf(good)).isEmpty())
        val issues = provider.verifyRemoteShards(
            shardsDir,
            listOf(good.copy(index = 1, filename = "gone.tar"), good.copy(index = 2, tarBytes = 7), good.copy(index = 3, sha256 = "00")),
        )
        assertEquals(
            listOf(1 to ShardIssueKind.MISSING, 2 to ShardIssueKind.SIZE_MISMATCH, 3 to ShardIssueKind.MD5_MISMATCH),
            issues.map { it.shardIndex to it.kind },
        )

        fun failure(block: suspend () -> Unit) =
            assertThrows(StorageProviderException::class.java) { runBlocking { block() } }.kind
        assertEquals(StorageErrorKind.INTEGRITY, failure { provider.uploadFile(dir.resolve("in.bin"), "$target.2", "bad") })
        assertEquals(StorageErrorKind.NOT_FOUND, failure { provider.downloadFile("$target.absent", dir.resolve("out")) })
        assertEquals(listOf("shard_0000.tar"), fileNames(dir.resolve("master/shards")))

        assertNull(provider.readBytes("$target.absent"))
        assertTrue(provider.listDirs(dir.resolve("absent").toString()).isEmpty())
        assertEquals("""{"root_hint":"/x"}""", LocalStorageProvider.fromConfigJson("""{"root_hint": "/x"}""", JvmPlatformInfo()).configJson())

        val space = LocalStorageProvider(JvmPlatformInfo(freeBytes = 100)).checkSpace(dir.toString(), 150)
        assertFalse(space.sufficient)
        assertTrue(space.note.startsWith("Short by 50 bytes"))
    }

    @Test
    fun `backups are classified like the CLI`() = runBlocking {
        fun shards(n: Int) = List(n) { """{"index":$it,"filename":"s","file_count":1,"raw_bytes":5,"tar_bytes":${it * 10}}""" }
        fun manifest(id: String, n: Int) = """{"backup_id":"$id","created_at":"c","total_files":3,"shards":${shards(n)},"files":[]}"""
        fun status(id: String, n: Int, state: String = "COMPLETE") = """{"backup_id":"$id","state":"$state","shard_count":$n}"""
        val master = dir.resolve("master")
        fun backup(name: String, status: String?, manifest: String?) {
            status?.let { writeFile(master.resolve("$name/status.json"), it) }
            manifest?.let { writeFile(master.resolve("$name/manifest.json"), it) }
            Files.createDirectories(master.resolve(name))
        }
        backup("WA_1_complete", status("WA_1_complete", 2), manifest("WA_1_complete", 2))
        backup("WA_2_count", status("WA_2_count", 3), manifest("WA_2_count", 2))
        backup("WA_3_id", status("other", 1), manifest("WA_3_id", 1))
        backup("WA_4_running", null, manifest("WA_4_running", 1))
        backup("WA_5_state", status("WA_5_state", 1, "IN_PROGRESS"), null)
        backup("WA_6_status_only", status("WA_6_status_only", 4), null)
        backup("not a backup", null, null)

        val actual = provider.listBackups(master.toString()).map { it.summary }
        val expected = PythonCli.run(
            """
            import sys
            from wa_backup.providers.local import LocalFileSystemProvider
            for b in LocalFileSystemProvider().list_backups(sys.argv[1]):
                print(b.backup_id, b.state, b.total_files, b.shard_count, b.largest_shard_bytes, b.created_at)
            """,
            master,
        )
        assertEquals(
            expected.trimEnd().split("\n").map { it.trimEnd() },
            actual.map { "${it.backupId} ${it.state} ${it.totalFiles} ${it.shardCount} ${it.largestShardBytes} ${it.createdAt}".trimEnd() },
        )
        assertEquals("CORRUPT", summarizeBackup("x", "x", status("x", 1).toByteArray(), "{".toByteArray())?.state)
        assertEquals("IN_PROGRESS", summarizeBackup("x", "x", "{".toByteArray(), null)?.state)
    }

    @Test
    fun `a source that is not a folder is an IOException`() {
        writeFile(dir.resolve("plain"), "x")
        assertThrows(IOException::class.java) { WhatsAppScanner.scanWhatsAppFolder(dir.resolve("plain").toString()) }
    }
}
