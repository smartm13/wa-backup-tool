package io.github.smartm13.wabackup.engine.scan

import io.github.smartm13.wabackup.engine.io.RESTORE_TEMP_PREFIX
import io.github.smartm13.wabackup.engine.io.deleteQuietly
import io.github.smartm13.wabackup.engine.io.randomHex
import io.github.smartm13.wabackup.format.DEFAULT_WHATSAPP_VARIANT
import io.github.smartm13.wabackup.format.DirBreakdown
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.MsgstoreInfo
import io.github.smartm13.wabackup.format.ScanResult
import io.github.smartm13.wabackup.format.Utf8PathComparator
import java.io.FileNotFoundException
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.io.path.readBytes

data class WhatsAppFolder(val path: String, val variant: String)

data class WriteProbeResult(val writable: Boolean, val message: String)

/** Finds and inventories WhatsApp folders, like the CLI's `scanner.py`. Everything here blocks. */
object WhatsAppScanner {
    const val DEFAULT_WHATSAPP_DEST: String = "/sdcard/Android/media/com.whatsapp/WhatsApp"
    const val DEFAULT_WHATSAPP_BUSINESS_DEST: String = "/sdcard/Android/media/com.whatsapp.w4b/WhatsApp Business"

    val CANDIDATE_FOLDERS: List<WhatsAppFolder> = listOf(
        WhatsAppFolder(DEFAULT_WHATSAPP_DEST, "com.whatsapp"),
        WhatsAppFolder(DEFAULT_WHATSAPP_BUSINESS_DEST, "com.whatsapp.w4b"),
        WhatsAppFolder("/sdcard/WhatsApp", "com.whatsapp (legacy)"),
        WhatsAppFolder("/sdcard/WhatsApp Business", "com.whatsapp.w4b (legacy)"),
    )

    private const val ROOT_BUCKET = "(root)"
    private const val PROGRESS_INTERVAL_FILES = 500
    private const val PROBE_PREFIX = ".wa_backup_probe_"
    private val MSGSTORE = Regex("^msgstore.*\\.db\\.crypt\\d+$", RegexOption.IGNORE_CASE)
    private val ISO_SECONDS: DateTimeFormatter =
        DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC)

    fun defaultDestForVariant(variant: String): String =
        if (variant.contains("w4b", ignoreCase = true)) DEFAULT_WHATSAPP_BUSINESS_DEST else DEFAULT_WHATSAPP_DEST

    /** Existing WhatsApp folders; candidates that resolve to the same real path are listed once. */
    fun detectWhatsAppFolders(candidates: List<WhatsAppFolder> = CANDIDATE_FOLDERS): List<WhatsAppFolder> {
        val seen = HashSet<Path>()
        return candidates.filter { candidate ->
            try {
                val path = Paths.get(candidate.path)
                Files.isDirectory(path) && seen.add(path.toRealPath())
            } catch (_: IOException) {
                false
            }
        }
    }

    /**
     * Inventories [sourcePath] in a deterministic order without following symlinks. Anything that
     * cannot be read is reported in [ScanResult.errors] and left out of [ScanResult.files].
     *
     * @param progressCb receives the file and byte counts so far; it may throw to abort the scan.
     * @throws FileNotFoundException if [sourcePath] is not a directory.
     */
    fun scanWhatsAppFolder(
        sourcePath: String,
        variant: String = DEFAULT_WHATSAPP_VARIANT,
        progressCb: ((Int, Long) -> Unit)? = null,
    ): ScanResult {
        val root = Paths.get(sourcePath)
        if (!Files.isDirectory(root)) {
            throw FileNotFoundException("Source directory does not exist or is not readable: $sourcePath")
        }
        val scan = Scan(progressCb)
        scan.walk(root, "")
        progressCb?.invoke(scan.files.size, scan.totalBytes)
        return ScanResult(
            sourcePath = root.toString(),
            variant = variant,
            files = scan.files,
            emptyDirs = scan.emptyDirs.sortedWith(Utf8PathComparator),
            totalDirs = scan.totalDirs,
            totalBytes = scan.totalBytes,
            estimatedTarBytes = estimateTarBytes(scan.files.size, scan.totalBytes),
            breakdown = scan.buckets.map { (name, totals) -> DirBreakdown(name, totals.files, totals.bytes) }
                .sortedByDescending { it.totalBytes },
            latestMsgstore = scan.latestMsgstore,
            errors = scan.errors,
            largestFileBytes = scan.files.maxOfOrNull { it.size } ?: 0,
        )
    }

    /** Upper estimate of the backup size: PAX headers, block padding, metadata and a safety buffer. */
    fun estimateTarBytes(fileCount: Int, rawBytes: Long, safetyBufferBytes: Long = 50L * 1024 * 1024): Long =
        rawBytes + fileCount * 2048L + maxOf(2L * 1024 * 1024, fileCount * 256L) + safetyBufferBytes

    /**
     * Creates, writes, reads back and deletes a tiny file in [targetDir]. Folders created for the
     * probe are removed again, so a denied probe never leaves an empty WhatsApp tree behind.
     */
    fun probeWriteAccess(targetDir: String): WriteProbeResult {
        val created = ArrayList<Path>()
        var probe: Path? = null
        try {
            val target = Paths.get(targetDir).toAbsolutePath()
            generateSequence(target) { it.parent }
                .takeWhile { !Files.isDirectory(it) }
                .toList()
                .asReversed()
                .forEach { dir ->
                    Files.createDirectory(dir)
                    created.add(dir)
                }
            val file = target.resolve(PROBE_PREFIX + randomHex(8)).also { probe = it }
            val data = byteArrayOf('1'.code.toByte())
            Files.write(file, data)
            if (!file.readBytes().contentEquals(data)) return WriteProbeResult(false, "Probe read-back mismatch")
            Files.delete(file)
            return WriteProbeResult(true, "Direct read/write verified")
        } catch (e: IOException) {
            return WriteProbeResult(false, "${e.javaClass.simpleName}: ${e.message}")
        } catch (e: SecurityException) {
            return WriteProbeResult(false, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            probe?.let(::deleteQuietly)
            created.asReversed().forEach(::deleteQuietly) // fails harmlessly if something else moved in
        }
    }

    private class Totals(var files: Int = 0, var bytes: Long = 0)

    private class Scan(private val progressCb: ((Int, Long) -> Unit)?) {
        val files = ArrayList<FileEntry>()
        val emptyDirs = ArrayList<String>()
        val errors = ArrayList<String>()
        val buckets = LinkedHashMap<String, Totals>()
        var totalDirs = 0
        var totalBytes = 0L
        var latestMsgstore: MsgstoreInfo? = null

        fun walk(dir: Path, relDir: String) {
            val children = try {
                Files.newDirectoryStream(dir).use { stream -> stream.map { it.fileName.toString() } }
            } catch (e: IOException) {
                errors += "Directory unreadable: $dir ($e)"
                return
            } catch (e: DirectoryIteratorException) {
                errors += "Directory unreadable: $dir (${e.cause})"
                return
            }.filterNot { it.startsWith(RESTORE_TEMP_PREFIX) }.sortedWith(Utf8PathComparator)

            if (relDir.isNotEmpty()) {
                totalDirs++
                if (children.isEmpty()) emptyDirs += relDir
            }
            val subdirs = ArrayList<String>()
            for (name in children) {
                val rel = if (relDir.isEmpty()) name else "$relDir/$name"
                val path = dir.resolve(name)
                val attrs = try {
                    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (e: IOException) {
                    errors += "File unreadable: $rel ($e)"
                    continue
                }
                when {
                    attrs.isDirectory -> subdirs += name
                    !attrs.isRegularFile -> Unit // symlinks, sockets and FIFOs are not backed up
                    !Files.isReadable(path) -> errors += "File unreadable: $rel (access denied)"
                    else -> addFile(rel, name, attrs)
                }
            }
            for (name in subdirs) walk(dir.resolve(name), if (relDir.isEmpty()) name else "$relDir/$name")
        }

        private fun addFile(rel: String, name: String, attrs: BasicFileAttributes) {
            val entry = FileEntry(rel, attrs.size(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS))
            files += entry
            totalBytes += entry.size
            val bucket = if ('/' in rel) rel.substringBefore('/') else ROOT_BUCKET
            buckets.getOrPut(bucket) { Totals() }.let {
                it.files++
                it.bytes += entry.size
            }
            if (bucket == "Databases" && MSGSTORE.matches(name)) considerMsgstore(entry)
            if (files.size % PROGRESS_INTERVAL_FILES == 0) progressCb?.invoke(files.size, totalBytes)
        }

        private fun considerMsgstore(entry: FileEntry) {
            val epoch = BigDecimal.valueOf(entry.mtimeNs, 9).toDouble()
            if (epoch > (latestMsgstore?.mtimeEpoch ?: Double.NEGATIVE_INFINITY)) {
                latestMsgstore = MsgstoreInfo(entry.relPath, entry.size, pythonIsoUtc(epoch), epoch)
            }
        }
    }

    /** `datetime.fromtimestamp(epoch, tz=utc).isoformat()`: microseconds appear only when non-zero. */
    internal fun pythonIsoUtc(epochSeconds: Double): String {
        val micros = BigDecimal(epochSeconds).movePointRight(6).setScale(0, RoundingMode.HALF_EVEN).toLong()
        val fraction = Math.floorMod(micros, 1_000_000L)
        val seconds = ISO_SECONDS.format(Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L)))
        return seconds + (if (fraction == 0L) "" else String.format(Locale.ROOT, ".%06d", fraction)) + "+00:00"
    }
}
