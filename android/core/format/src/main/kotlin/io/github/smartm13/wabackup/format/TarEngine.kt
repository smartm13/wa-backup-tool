package io.github.smartm13.wabackup.format

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants

/** A planned source file vanished between the scan and packing its shard. */
class SourceFileMissingException(val relPath: String, message: String) : IOException(message)

/** The shard TAR does not match its expected SHA-256. Nothing was extracted. */
class ShardChecksumException(message: String) : IOException(message)

/** An extracted file does not match its manifest SHA-256. The destination file was left untouched. */
class FileChecksumException(val relPath: String, message: String) : IOException(message)

/**
 * A TAR member would be written outside the destination root, is not declared by the manifest, or
 * appears twice in its shard.
 */
class UnsafeTarEntryException(message: String) : IOException(message)

/** Deterministic uncompressed PAX TAR shards, interoperable with the CLI's `tar_engine.py`. */
object TarEngine {
    private const val TAR_BLOCK_BYTES = 10_240
    private const val TAR_ENCODING = "UTF-8"
    private const val FILE_MODE = 432 // 0660

    private val planOrder: Comparator<FileEntry> =
        compareBy<FileEntry> { topLevelPriority(it.relPath) }
            .then(compareBy(Utf8PathComparator) { it.relPath })

    private val relPathOrder: Comparator<FileEntry> = compareBy(Utf8PathComparator) { it.relPath }

    private fun topLevelPriority(relPath: String): Int = when (relPath.substringBefore('/')) {
        "Databases" -> 0
        "Backups" -> 1
        else -> 2
    }

    /**
     * Assigns every file to a shard. Files at or above [targetShardBytes] are never split and get a
     * shard of their own.
     *
     * @return the shards and the files in packing order with [FileEntry.shardIndex] set.
     */
    fun planShards(
        files: List<FileEntry>,
        targetShardBytes: Long = DEFAULT_SHARD_BYTES,
    ): Pair<List<ShardInfo>, List<FileEntry>> {
        val shards = ArrayList<ShardInfo>()
        val assigned = ArrayList<FileEntry>(files.size)
        var curCount = 0
        var curBytes = 0L

        fun flush() {
            if (curCount == 0) return
            val index = shards.size
            shards += ShardInfo(
                index = index,
                filename = String.format(Locale.ROOT, "shard_%04d.tar", index),
                fileCount = curCount,
                rawBytes = curBytes,
            )
            curCount = 0
            curBytes = 0L
        }

        for (entry in files.sortedWith(planOrder)) {
            if (curCount > 0 && curBytes + entry.size > targetShardBytes) flush()
            assigned += entry.copy(shardIndex = shards.size)
            curCount++
            curBytes += entry.size
            if (curBytes >= targetShardBytes) flush()
        }
        flush()
        return shards to assigned
    }

    /**
     * Packs [shardFiles] into [destTarPath], hashing the TAR (SHA-256 + MD5) and every member
     * (SHA-256) in a single pass. The TAR is built in `<name>.part`, fsynced, then moved into place;
     * the `.part` file is removed on any failure, including an exception from [byteProgressCb].
     *
     * Members are written in `rel_path` order regardless of the input order. Commons Compress stores
     * member mtimes at 100 ns resolution; the exact value is in the returned [FileEntry.mtimeNs].
     *
     * @return [shard] with size and digests filled in, and the files in TAR order with the size,
     *   mtime and SHA-256 that were actually packed.
     * @throws SourceFileMissingException if a planned file no longer exists.
     * @throws IOException if a file changes while it is read, since the copy could be torn: part old
     *   and part new, with a valid checksum.
     */
    fun writeShardTar(
        sourceRoot: Path,
        shard: ShardInfo,
        shardFiles: List<FileEntry>,
        destTarPath: Path,
        byteProgressCb: ((Long) -> Unit)? = null,
    ): Pair<ShardInfo, List<FileEntry>> {
        destTarPath.toAbsolutePath().parent?.let(::ensureDirectory)
        val partPath = destTarPath.resolveSibling("${destTarPath.fileName}.part")
        val packed = ArrayList<FileEntry>(shardFiles.size)
        val buffer = ByteArray(COPY_BUFFER_BYTES)

        try {
            val finished = FileOutputStream(partPath.toFile()).use { fileOut ->
                val hashing = DualHashingOutputStream(fileOut)
                val buffered = BufferedOutputStream(hashing, COPY_BUFFER_BYTES)
                // Not closed through use(): close() would mask an error raised mid-entry.
                val tar = TarArchiveOutputStream(buffered, TAR_BLOCK_BYTES, TAR_ENCODING).apply {
                    setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                    setAddPaxHeadersForNonAsciiNames(true)
                }
                for (entry in shardFiles.sortedWith(relPathOrder)) {
                    packed += packFile(tar, sourceRoot, entry, buffer, byteProgressCb)
                }
                tar.finish()
                buffered.flush()
                fileOut.fd.sync()
                shard.copy(
                    tarBytes = hashing.bytesWritten,
                    sha256 = hashing.sha256.digest().toHex(),
                    md5 = hashing.md5.digest().toHex(),
                )
            }
            moveReplacing(partPath, destTarPath)
            return finished to packed
        } catch (t: Throwable) {
            deleteQuietly(partPath)
            throw t
        }
    }

    private fun packFile(
        tar: TarArchiveOutputStream,
        sourceRoot: Path,
        entry: FileEntry,
        buffer: ByteArray,
        byteProgressCb: ((Long) -> Unit)?,
    ): FileEntry {
        val source = entry.relPath.split('/').fold(sourceRoot) { path, part -> path.resolve(part) }
        try {
            val attrs = Files.readAttributes(source, BasicFileAttributes::class.java)
            val size = attrs.size()
            val sha256 = MessageDigest.getInstance("SHA-256")

            Files.newInputStream(source).use { input ->
                val header = TarArchiveEntry(entry.relPath).apply {
                    this.size = size
                    mode = FILE_MODE
                    setIds(0, 0)
                    userName = ""
                    groupName = ""
                    lastModifiedTime = attrs.lastModifiedTime()
                }
                if (header.name != entry.relPath) {
                    throw IOException("Path cannot be stored losslessly in a TAR: ${entry.relPath}")
                }
                tar.putArchiveEntry(header)
                var remaining = size
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (read < 0) throw sourceChanged(entry)
                    tar.write(buffer, 0, read)
                    sha256.update(buffer, 0, read)
                    remaining -= read
                    byteProgressCb?.invoke(read.toLong())
                }
                tar.closeArchiveEntry()
            }
            val after = Files.readAttributes(source, BasicFileAttributes::class.java)
            if (after.size() != size || after.lastModifiedTime() != attrs.lastModifiedTime()) throw sourceChanged(entry)
            return entry.copy(
                size = size,
                mtimeNs = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                sha256 = sha256.digest().toHex(),
            )
        } catch (e: NoSuchFileException) {
            throw SourceFileMissingException(
                entry.relPath,
                "Source file vanished after scan: ${entry.relPath} ($source)",
            ).apply { initCause(e) }
        }
    }

    private fun sourceChanged(entry: FileEntry) = IOException("Source file changed while packing: ${entry.relPath}")

    /**
     * Extracts a shard into [destRoot]. The whole TAR is checked against [expectedSha256] before
     * anything is written. Each member goes to a short temp name (`.wa_tmp_<pid>_<8hex>`, so long
     * UTF-8 names cannot exceed the 255-byte NAME_MAX), is verified against [expectedFileHashes] and
     * fsynced, and only then replaces the target atomically.
     *
     * @param pid the current process id (`android.os.Process.myPid()` on Android).
     * @param expectedFileHashes every file the shard may contain, with an empty hash if it is not
     *   known. Other members are rejected. An empty map allows any member.
     * @param skipRelPaths members to leave alone, for merge restores.
     * @return the number of files and bytes extracted, excluding skipped members.
     */
    fun extractShardTar(
        tarPath: Path,
        destRoot: Path,
        pid: Int,
        expectedSha256: String = "",
        expectedFileHashes: Map<String, String> = emptyMap(),
        skipRelPaths: Set<String> = emptySet(),
        byteProgressCb: ((Long) -> Unit)? = null,
    ): Pair<Int, Long> {
        if (expectedSha256.isNotEmpty()) {
            val actual = computeFileHashes(tarPath).sha256
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                throw ShardChecksumException(
                    "Shard checksum mismatch for ${tarPath.fileName}: expected $expectedSha256, got $actual",
                )
            }
        }

        ensureDirectory(destRoot)
        val root = destRoot.toRealPath()
        val verifiedDirs = HashSet<Path>()
        val seen = HashSet<String>()
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var fileCount = 0
        var totalBytes = 0L

        val rawInput = BufferedInputStream(Files.newInputStream(tarPath), COPY_BUFFER_BYTES)
        TarArchiveInputStream(rawInput, TAR_BLOCK_BYTES, TAR_ENCODING).use { tar ->
            while (true) {
                val member = tar.nextEntry ?: break
                val parts = safeParts(member.name)
                val target = resolveInside(root, parts, member.name)

                if (member.isDirectory) {
                    ensureDirectoryInside(root, target, verifiedDirs)
                    continue
                }
                if (!isRegularFile(member)) continue

                val relPath = parts.joinToString("/")
                if (!seen.add(relPath)) throw UnsafeTarEntryException("Duplicate TAR member rejected: '$relPath'")
                if (relPath in skipRelPaths) continue
                if (expectedFileHashes.isNotEmpty() && relPath !in expectedFileHashes) {
                    throw UnsafeTarEntryException("TAR member is not listed in the manifest: '$relPath'")
                }

                ensureDirectoryInside(root, target.parent, verifiedDirs)
                val tmp = target.resolveSibling(".wa_tmp_${pid}_${randomHex8()}")
                try {
                    val sha256 = MessageDigest.getInstance("SHA-256")
                    FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { outChannel ->
                        while (true) {
                            val read = tar.read(buffer)
                            if (read < 0) break
                            val chunk = ByteBuffer.wrap(buffer, 0, read)
                            while (chunk.hasRemaining()) outChannel.write(chunk)
                            sha256.update(buffer, 0, read)
                            totalBytes += read
                            byteProgressCb?.invoke(read.toLong())
                        }
                        // Before the rename, or a power loss could leave an empty file in a finished shard.
                        outChannel.force(true)
                    }
                    val expected = expectedFileHashes[relPath].orEmpty()
                    if (expected.isNotEmpty()) {
                        val actual = sha256.digest().toHex()
                        if (!actual.equals(expected, ignoreCase = true)) {
                            throw FileChecksumException(
                                relPath,
                                "Extracted file SHA-256 mismatch for $relPath: expected $expected, got $actual",
                            )
                        }
                    }
                    moveReplacing(tmp, target)
                } catch (t: Throwable) {
                    deleteQuietly(tmp)
                    throw t
                }
                restoreMtime(target, member)
                fileCount++
            }
        }
        return fileCount to totalBytes
    }

    // TarArchiveEntry.isFile() also returns true for symlinks, hard links and devices.
    private fun isRegularFile(member: TarArchiveEntry): Boolean = when (member.linkFlag) {
        TarConstants.LF_NORMAL, TarConstants.LF_OLDNORM, TarConstants.LF_CONTIG -> true
        else -> member.isSparse
    }

    private fun safeParts(memberName: String): List<String> {
        val normalized = memberName.replace('\\', '/')
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (normalized.startsWith("/") || parts.isEmpty() || ".." in parts) {
            throw UnsafeTarEntryException("Unsafe TAR member path rejected: '$memberName'")
        }
        return parts
    }

    private fun resolveInside(root: Path, parts: List<String>, memberName: String): Path {
        val target = try {
            parts.fold(root) { path, part -> path.resolve(part) }.normalize()
        } catch (e: InvalidPathException) {
            throw UnsafeTarEntryException("Invalid TAR member path '$memberName': ${e.reason}")
        }
        if (target == root || !target.startsWith(root)) {
            throw UnsafeTarEntryException("TAR member escapes destination root: '$memberName'")
        }
        return target
    }

    /** Creates [dir], first proving that no pre-existing symlink on the way leads outside [root]. */
    private fun ensureDirectoryInside(root: Path, dir: Path, verified: MutableSet<Path>) {
        if (dir in verified) return
        var existing = dir
        while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
        if (!existing.toRealPath().startsWith(root)) {
            throw UnsafeTarEntryException("Destination folder escapes the restore root via a symlink: $dir")
        }
        ensureDirectory(dir)
        verified.add(dir)
    }

    // createDirectories() alone fails on some JDKs when the path is a symlink to a directory.
    private fun ensureDirectory(dir: Path) {
        if (!Files.isDirectory(dir)) Files.createDirectories(dir)
    }

    private fun moveReplacing(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Best effort: Android's FUSE storage may refuse to change timestamps. */
    private fun restoreMtime(target: Path, member: TarArchiveEntry) {
        val mtime = member.lastModifiedTime ?: return
        if (mtime.to(TimeUnit.NANOSECONDS) == 0L) return
        try {
            Files.setLastModifiedTime(target, mtime)
        } catch (_: IOException) {
        } catch (_: SecurityException) {
        }
    }

    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (_: IOException) {
        }
    }

    private fun randomHex8(): String = UUID.randomUUID().toString().substring(0, 8)

    private class DualHashingOutputStream(private val out: OutputStream) : OutputStream() {
        val sha256: MessageDigest = MessageDigest.getInstance("SHA-256")
        val md5: MessageDigest = MessageDigest.getInstance("MD5")
        var bytesWritten: Long = 0
            private set

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            sha256.update(b, off, len)
            md5.update(b, off, len)
            bytesWritten += len
        }

        override fun flush() = out.flush()
    }
}
