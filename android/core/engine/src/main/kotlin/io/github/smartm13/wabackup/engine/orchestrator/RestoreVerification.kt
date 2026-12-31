package io.github.smartm13.wabackup.engine.orchestrator

import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.io.resolveRelPath
import io.github.smartm13.wabackup.engine.io.sha256OfFile
import io.github.smartm13.wabackup.format.BackupSummary
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.Manifest
import io.github.smartm13.wabackup.format.sha256Hex
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

data class RestoreVerification(
    val expectedFiles: Int,
    val verifiedFiles: Int,
    /** Part of [verifiedFiles]: files kept by a merge, checked only for presence. */
    val skippedPreservedFiles: Int,
    val verifiedBytes: Long,
    val missing: List<String>,
    /** Files with the wrong size or digest. */
    val mismatched: List<String>,
) {
    val ok: Boolean get() = missing.isEmpty() && mismatched.isEmpty()
}

/**
 * Checks that every expected file exists below [destRoot] with its size and, if [deepSha256] is set,
 * its SHA-256. Files in [skipRelPaths] only need to exist. Main-safe and cancellable.
 *
 * @param onProgress receives the number of files checked and the bytes verified so far.
 */
suspend fun verifyRestoredFiles(
    destRoot: Path,
    expectedFiles: List<FileEntry>,
    deepSha256: Boolean = true,
    skipRelPaths: Set<String> = emptySet(),
    onProgress: ((Int, Long) -> Unit)? = null,
): RestoreVerification = withContext(Dispatchers.IO) {
    val missing = ArrayList<String>()
    val mismatched = ArrayList<String>()
    var preserved = 0
    var bytes = 0L
    expectedFiles.forEachIndexed { index, entry ->
        ensureActive()
        val path = resolveRelPath(destRoot, entry.relPath)
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java).takeIf { it.isRegularFile }
        } catch (_: IOException) {
            null
        }
        when {
            attrs == null -> missing += entry.relPath
            entry.relPath in skipRelPaths -> {
                preserved++
                bytes += attrs.size()
            }
            attrs.size() != entry.size -> mismatched += entry.relPath
            deepSha256 && entry.sha256.isNotEmpty() &&
                !sha256OfFile(path) { ensureActive() }.equals(entry.sha256, ignoreCase = true) -> mismatched += entry.relPath
            else -> bytes += attrs.size()
        }
        onProgress?.invoke(index + 1, bytes)
    }
    RestoreVerification(
        expectedFiles = expectedFiles.size,
        verifiedFiles = expectedFiles.size - missing.size - mismatched.size,
        skippedPreservedFiles = preserved,
        verifiedBytes = bytes,
        missing = missing,
        mismatched = mismatched,
    )
}

/**
 * Downloads `manifest.json` and checks it against the digest in `status.json`.
 *
 * @throws StorageProviderException if it is missing, does not match or cannot be parsed.
 */
suspend fun loadVerifiedManifest(backup: BackupSummary, provider: StorageProvider): Manifest {
    val raw = provider.readBytes(provider.join(backup.remoteFolder, "manifest.json"))
        ?: throw StorageProviderException(
            StorageErrorKind.NOT_FOUND, "manifest.json is missing in backup ${backup.remoteFolder}",
        )
    return withContext(Dispatchers.Default) {
        val actual = sha256Hex(raw)
        if (backup.manifestSha256.isNotEmpty() && !actual.equals(backup.manifestSha256, ignoreCase = true)) {
            throw StorageProviderException(
                StorageErrorKind.INTEGRITY,
                "manifest.json SHA-256 mismatch: expected ${backup.manifestSha256}, got $actual",
            )
        }
        try {
            CompactJson.decodeFromString(Manifest.serializer(), String(raw, Charsets.UTF_8))
        } catch (e: SerializationException) {
            throw StorageProviderException(StorageErrorKind.INTEGRITY, "manifest.json is not valid: ${e.message}", e)
        }
    }
}
