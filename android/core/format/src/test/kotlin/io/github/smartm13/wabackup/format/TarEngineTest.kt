package io.github.smartm13.wabackup.format

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.streams.toList
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class TarEngineTest {
    @TempDir
    lateinit var tmp: Path

    private val src: Path get() = tmp.resolve("src")
    private val dest: Path get() = tmp.resolve("dest")
    private val tar: Path get() = tmp.resolve("shard_0000.tar")

    /** 206 UTF-16 units and 226 UTF-8 bytes: long, but within the 255-byte NAME_MAX. */
    private val longName = "d".repeat(190) + "नमस्तेनम" + "😀🎉" + ".pdf"

    private fun source(relPath: String, data: ByteArray, mtime: Instant = Instant.parse("2026-12-31T02:35:12.123456700Z")): FileEntry {
        val path = src.resolve(relPath)
        Files.createDirectories(path.parent)
        Files.write(path, data)
        Files.setLastModifiedTime(path, FileTime.from(mtime))
        return FileEntry(relPath, data.size.toLong(), 0)
    }

    private fun pack(files: List<FileEntry>): Pair<ShardInfo, List<FileEntry>> {
        val shard = ShardInfo(0, "shard_0000.tar", files.size, files.sumOf { it.size })
        return TarEngine.writeShardTar(src, shard, files, tar)
    }

    private fun filesUnder(root: Path): Set<String> {
        if (!Files.exists(root)) return emptySet()
        return Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) }
                .map { root.relativize(it).toString().replace('\\', '/') }
                .toList().toSet()
        }
    }

    /** Writes a TAR that a well-behaved packer would never produce. */
    private fun hostileTar(vararg entries: TarArchiveEntry) {
        TarArchiveOutputStream(Files.newOutputStream(tar)).use { out ->
            for (entry in entries) {
                val data = "evil".toByteArray()
                val hasData = entry.linkFlag == TarConstants.LF_NORMAL
                if (hasData) entry.size = data.size.toLong()
                out.putArchiveEntry(entry)
                if (hasData) out.write(data)
                out.closeArchiveEntry()
            }
        }
    }

    // ------------------------------------------------------------------ round trip

    @Test
    fun `round trips unicode, long, empty and multi-buffer files`() {
        assertTrue(longName.length > 200)
        assertTrue(longName.toByteArray(Charsets.UTF_8).size in 201..255)
        val contents = mapOf(
            "Databases/msgstore.db.crypt14" to ByteArray(3 * 1024 * 1024 + 17) { (it * 31).toByte() },
            "Media/😀 party 🎉.jpg" to ByteArray(511) { it.toByte() },
            "Media/नमस्ते दुनिया.opus" to ByteArray(512) { it.toByte() },
            "Media/$longName" to "long".toByteArray(),
            "Media/.nomedia" to ByteArray(0),
        )
        val files = contents.map { (path, data) -> source(path, data) }

        var packedProgress = 0L
        val shard = ShardInfo(0, "shard_0000.tar", files.size, files.sumOf { it.size })
        val (packedShard, packedFiles) = TarEngine.writeShardTar(src, shard, files, tar) { packedProgress += it }

        val onDisk = computeFileHashes(tar)
        assertEquals(onDisk.sha256, packedShard.sha256)
        assertEquals(onDisk.md5, packedShard.md5)
        assertEquals(onDisk.sizeBytes, packedShard.tarBytes)
        assertEquals(0, packedShard.tarBytes % 10_240)
        assertEquals(shard.rawBytes, packedProgress)
        assertFalse(Files.exists(tmp.resolve("shard_0000.tar.part")))
        for (file in packedFiles) assertEquals(sha256Hex(contents.getValue(file.relPath)), file.sha256)

        var extractedProgress = 0L
        val (count, bytes) = TarEngine.extractShardTar(
            tar, dest, 1234, packedShard.sha256.uppercase(), packedFiles.associate { it.relPath to it.sha256 },
        ) { extractedProgress += it }

        assertEquals(files.size, count)
        assertEquals(shard.rawBytes, bytes)
        assertEquals(shard.rawBytes, extractedProgress)
        assertEquals(contents.keys, filesUnder(dest))
        for (file in packedFiles) {
            val target = dest.resolve(file.relPath)
            assertArrayEquals(contents.getValue(file.relPath), Files.readAllBytes(target), file.relPath)
            assertEquals(file.mtimeNs, Files.getLastModifiedTime(target).to(TimeUnit.NANOSECONDS), file.relPath)
        }
    }

    @Test
    fun `writes normalised headers in UTF-8 path order`() {
        val files = listOf("Media/\uFF5E.jpg", "Media/😀.jpg", "Databases/a", "Backups/b", "Media/a").map { source(it, ByteArray(3)) }
        val (_, packed) = pack(files.reversed())

        val expected = listOf("Backups/b", "Databases/a", "Media/a", "Media/\uFF5E.jpg", "Media/😀.jpg")
        assertEquals(expected, packed.map { it.relPath })
        TarArchiveInputStream(Files.newInputStream(tar), "UTF-8").use { input ->
            val entries = generateSequence { input.nextEntry }.onEach {
                assertEquals(432, it.mode)
                assertEquals(0L, it.longUserId)
                assertEquals(0L, it.longGroupId)
                assertEquals("", it.userName)
                assertEquals("", it.groupName)
            }.map { it.name }.toList()
            assertEquals(expected, entries)
        }
    }

    @Test
    fun `packs the current file, not the scanned size`() {
        val planned = source("a.txt", "old".toByteArray())
        source("a.txt", "much newer content".toByteArray())
        val (_, packed) = pack(listOf(planned))
        assertEquals(18, packed.single().size)
        assertEquals(sha256Hex("much newer content".toByteArray()), packed.single().sha256)
    }

    @Test
    fun `missing source file is reported and leaves nothing behind`() {
        val present = source("a.txt", ByteArray(10))
        val error = assertThrows(SourceFileMissingException::class.java) {
            pack(listOf(present, FileEntry("Media/gone.jpg", 5, 0)))
        }
        assertEquals("Media/gone.jpg", error.relPath)
        assertEquals(setOf("src/a.txt"), filesUnder(tmp))
    }

    @Test
    fun `a file that changes while it is packed fails the shard`() {
        val file = source("Databases/msgstore.db", ByteArray(100))
        val path = src.resolve("Databases/msgstore.db")
        val changes = mapOf<String, () -> Unit>(
            "grew" to { Files.write(path, ByteArray(10), StandardOpenOption.APPEND) },
            "rewritten in place" to { Files.setLastModifiedTime(path, FileTime.from(Instant.parse("2027-01-01T00:00:00Z"))) },
        )
        for ((label, change) in changes) {
            val error = assertThrows(IOException::class.java, {
                TarEngine.writeShardTar(src, ShardInfo(0, "shard_0000.tar", 1, 100), listOf(file), tar) { change() }
            }, label)
            assertEquals("Source file changed while packing: Databases/msgstore.db", error.message)
            assertEquals(setOf("src/Databases/msgstore.db"), filesUnder(tmp), label)
        }
    }

    @Test
    fun `failure in the progress callback cleans up and propagates`() {
        val file = source("a.txt", ByteArray(10))
        val shard = ShardInfo(0, "shard_0000.tar", 1, 10)
        assertThrows(IllegalStateException::class.java) {
            TarEngine.writeShardTar(src, shard, listOf(file), tar) { error("cancelled") }
        }
        assertEquals(setOf("src/a.txt"), filesUnder(tmp))

        pack(listOf(file))
        assertThrows(IllegalStateException::class.java) {
            TarEngine.extractShardTar(tar, dest, 1) { error("cancelled") }
        }
        assertEquals(emptySet<String>(), filesUnder(dest))
    }

    // ------------------------------------------------------------------ extraction safety

    @Test
    fun `extraction uses short temp names`() {
        pack(listOf(source("Media/$longName", ByteArray(10))))
        val seen = mutableSetOf<String>()
        TarEngine.extractShardTar(tar, dest, 98765) { seen += filesUnder(dest) }
        assertTrue(seen.single().matches(Regex("""Media/\.wa_tmp_98765_[0-9a-f]{8}""")), seen.toString())
        assertEquals(setOf("Media/$longName"), filesUnder(dest))
    }

    @Test
    fun `shard checksum mismatch writes nothing`() {
        pack(listOf(source("a.txt", ByteArray(10))))
        assertThrows(ShardChecksumException::class.java) {
            TarEngine.extractShardTar(tar, dest, 1, expectedSha256 = "0".repeat(64))
        }
        assertFalse(Files.exists(dest))
    }

    @Test
    fun `file checksum mismatch keeps the existing file`() {
        pack(listOf(source("Media/a.txt", "backup".toByteArray())))
        Files.createDirectories(dest.resolve("Media"))
        Files.write(dest.resolve("Media/a.txt"), "existing".toByteArray())

        val error = assertThrows(FileChecksumException::class.java) {
            TarEngine.extractShardTar(tar, dest, 1, expectedFileHashes = mapOf("Media/a.txt" to "0".repeat(64)))
        }
        assertEquals("Media/a.txt", error.relPath)
        assertEquals("existing", String(Files.readAllBytes(dest.resolve("Media/a.txt"))))
        assertEquals(setOf("Media/a.txt"), filesUnder(dest))
    }

    @Test
    fun `truncated shard fails instead of restoring partial files`() {
        pack(listOf(source("a.bin", ByteArray(100_000))))
        Files.write(tar, Files.readAllBytes(tar).copyOf(50_000))
        assertThrows(IOException::class.java) { TarEngine.extractShardTar(tar, dest, 1) }
        assertEquals(emptySet<String>(), filesUnder(dest))
    }

    @Test
    fun `rejects members that leave the destination`() {
        for (name in listOf("../evil.txt", "Media/../../evil.txt", "Media/..", "/etc/evil.txt", "..\\evil.txt", "\\evil.txt", "./.")) {
            hostileTar(TarArchiveEntry(name, true).also { it.name = name })
            // The commons-compress writer may normalise a leading slash; keep only names that survived.
            val stored = TarArchiveInputStream(Files.newInputStream(tar)).use { it.nextEntry.name }
            assertThrows(UnsafeTarEntryException::class.java, { TarEngine.extractShardTar(tar, dest, 1) }, "$name stored as $stored")
            assertEquals(setOf("shard_0000.tar"), filesUnder(tmp), name)
        }
    }

    @Test
    fun `rejects members that the manifest does not list`() {
        val evil = sha256Hex("evil".toByteArray())
        hostileTar(TarArchiveEntry("ok.txt"), TarArchiveEntry("extra.txt"))
        val expected = mapOf("ok.txt" to evil)
        assertThrows(UnsafeTarEntryException::class.java) { TarEngine.extractShardTar(tar, dest, 1, expectedFileHashes = expected) }
        assertEquals(setOf("ok.txt"), filesUnder(dest))

        // A skipped member is never written, and a listed one may lack a hash.
        assertEquals(1 to 4L, TarEngine.extractShardTar(tar, dest, 1, "", expected, setOf("extra.txt")))
        assertEquals(2 to 8L, TarEngine.extractShardTar(tar, dest, 1, "", expected + ("extra.txt" to "")))
    }

    @Test
    fun `rejects a member that appears twice`() {
        val expected = mapOf("a.txt" to sha256Hex("evil".toByteArray()))
        hostileTar(TarArchiveEntry("a.txt"), TarArchiveEntry("./a.txt"))
        assertThrows(UnsafeTarEntryException::class.java) { TarEngine.extractShardTar(tar, dest, 1, expectedFileHashes = expected) }
        assertThrows(UnsafeTarEntryException::class.java) {
            TarEngine.extractShardTar(tar, dest, 1, expectedFileHashes = expected, skipRelPaths = setOf("a.txt"))
        }
    }

    @Test
    fun `never extracts links or devices`() {
        hostileTar(
            TarArchiveEntry("link", TarConstants.LF_SYMLINK).apply { linkName = "/etc/passwd" },
            TarArchiveEntry("hard", TarConstants.LF_LINK).apply { linkName = "ok.txt" },
            TarArchiveEntry("fifo", TarConstants.LF_FIFO),
            TarArchiveEntry("ok.txt"),
        )
        assertEquals(1 to 4L, TarEngine.extractShardTar(tar, dest, 1))
        assertEquals(setOf("ok.txt"), filesUnder(dest))
        assertFalse(Files.exists(dest.resolve("link")))
    }

    @Test
    fun `refuses to follow an existing symlink out of the destination`() {
        val outside = Files.createDirectories(tmp.resolve("outside"))
        Files.createDirectories(dest)
        val link = dest.resolve("Media")
        if (System.getProperty("os.name").startsWith("Windows")) {
            // Symlinks need a privilege on Windows; directory junctions behave the same and do not.
            val mklink = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), outside.toString())
                .redirectErrorStream(true).start()
            mklink.inputStream.readBytes()
            assertEquals(0, mklink.waitFor())
        } else {
            Files.createSymbolicLink(link, outside)
        }
        pack(listOf(source("Media/a.txt", ByteArray(3))))
        assertThrows(UnsafeTarEntryException::class.java) { TarEngine.extractShardTar(tar, dest, 1) }
        assertEquals(emptySet<String>(), filesUnder(outside))
    }

    @Test
    fun `skipRelPaths leaves existing files untouched`() {
        val files = listOf(
            source("Databases/msgstore.db.crypt14", "old db".toByteArray()),
            source("Media/😀.jpg", "backup photo".toByteArray()),
            source("Media/new.jpg", "new".toByteArray()),
        )
        pack(files)
        Files.createDirectories(dest.resolve("Databases"))
        Files.write(dest.resolve("Databases/msgstore.db.crypt14"), "newer db".toByteArray())

        val skipped = setOf("Databases/msgstore.db.crypt14", "Media/😀.jpg")
        assertEquals(1 to 3L, TarEngine.extractShardTar(tar, dest, 1, skipRelPaths = skipped))
        assertEquals("newer db", String(Files.readAllBytes(dest.resolve("Databases/msgstore.db.crypt14"))))
        assertEquals(setOf("Databases/msgstore.db.crypt14", "Media/new.jpg"), filesUnder(dest))
    }

    // ------------------------------------------------------------------ planning

    @Test
    fun `planShards puts databases first and never splits oversized files`() {
        val files = listOf(
            FileEntry("Media/huge.mp4", 500, 0),
            FileEntry("Media/a.jpg", 40, 0),
            FileEntry("Backups/b", 30, 0),
            FileEntry("Databases/d", 30, 0),
            FileEntry("Media/z.jpg", 10, 0),
        )
        val (shards, assigned) = TarEngine.planShards(files, 100)
        assertEquals(
            listOf("Databases/d" to 0, "Backups/b" to 0, "Media/a.jpg" to 0, "Media/huge.mp4" to 1, "Media/z.jpg" to 2),
            assigned.map { it.relPath to it.shardIndex },
        )
        // 30 + 30 + 40 reaches the target exactly and closes shard 0.
        assertEquals(listOf(100L, 500L, 10L), shards.map { it.rawBytes })
        assertEquals(listOf(3, 1, 1), shards.map { it.fileCount })
        assertEquals(listOf("shard_0000.tar", "shard_0001.tar", "shard_0002.tar"), shards.map { it.filename })
        assertEquals(emptyList<ShardInfo>() to emptyList<FileEntry>(), TarEngine.planShards(emptyList()))
    }
}
