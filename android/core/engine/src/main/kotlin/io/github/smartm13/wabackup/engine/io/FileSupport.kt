package io.github.smartm13.wabackup.engine.io

import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.path.readBytes

/** Prefix of the temp files `TarEngine.extractShardTar` (and the CLI) writes next to their targets. */
internal const val RESTORE_TEMP_PREFIX = ".wa_tmp_"

internal const val IO_BUFFER_BYTES = 1024 * 1024

private const val HEX = "0123456789abcdef"

// createDirectories() alone fails on some JDKs when the path is a symlink to a directory.
internal fun ensureDirectory(dir: Path) {
    if (!Files.isDirectory(dir)) Files.createDirectories(dir)
}

/**
 * Windows refuses to replace a file while another process, such as a virus scanner, has it open.
 * That usually lasts only a moment, so being denied access is retried briefly.
 */
internal fun moveReplacing(source: Path, target: Path) {
    repeat(MOVE_RETRIES) {
        try {
            return moveOnce(source, target)
        } catch (_: AccessDeniedException) {
            Thread.sleep(MOVE_RETRY_DELAY_MS)
        }
    }
    moveOnce(source, target)
}

private const val MOVE_RETRIES = 10
private const val MOVE_RETRY_DELAY_MS = 30L

private fun moveOnce(source: Path, target: Path) {
    try {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

internal fun deleteQuietly(path: Path) {
    try {
        Files.deleteIfExists(path)
    } catch (_: IOException) {
    }
}

internal fun deleteTreeQuietly(root: Path) {
    if (!Files.exists(root)) return
    try {
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                deleteQuietly(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                deleteQuietly(dir)
                return FileVisitResult.CONTINUE
            }
        })
    } catch (_: IOException) {
    }
}

/**
 * Writes `<name><tmpSuffix>`, fsyncs it and renames it over [target], so readers see either the old
 * or the new content. Callers serialise writes to the same target.
 */
internal fun writeFileAtomically(
    target: Path,
    data: ByteArray,
    ownerOnly: Boolean = false,
    tmpSuffix: String = ".tmp",
) {
    target.toAbsolutePath().parent?.let(::ensureDirectory)
    val tmp = target.resolveSibling("${target.fileName}$tmpSuffix")
    try {
        if (ownerOnly && "posix" in tmp.fileSystem.supportedFileAttributeViews()) {
            // Restrict access before any secret is written, not after.
            Files.deleteIfExists(tmp)
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }
        FileOutputStream(tmp.toFile()).use { out ->
            out.write(data)
            out.fd.sync()
        }
        moveReplacing(tmp, target)
    } catch (t: Throwable) {
        deleteQuietly(tmp)
        throw t
    }
}

internal fun readText(path: Path): String = String(path.readBytes(), Charsets.UTF_8)

/** Resolves a `/`-separated manifest path below [root], ignoring empty, `.` and `..` components. */
internal fun resolveRelPath(root: Path, relPath: String): Path =
    relPath.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }.fold(root) { path, part -> path.resolve(part) }

/** Streams a file through SHA-256. [onChunk] may throw to abort, e.g. on cancellation. */
internal fun sha256OfFile(path: Path, onChunk: (Int) -> Unit = {}): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(IO_BUFFER_BYTES)
    Files.newInputStream(path).use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
            onChunk(read)
        }
    }
    return digest.digest().toHexString()
}

internal fun ByteArray.toHexString(): String {
    val out = StringBuilder(size * 2)
    for (byte in this) {
        val v = byte.toInt() and 0xFF
        out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
    }
    return out.toString()
}

internal fun randomHex(length: Int): String = UUID.randomUUID().toString().replace("-", "").take(length)
