package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.ShardIssue
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.TransferSink
import io.github.smartm13.wabackup.engine.local.LocalStorageProvider
import io.github.smartm13.wabackup.format.ShardInfo
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue

const val T0_NS = 1_700_000_000_000_000_000L
const val SECOND_NS = 1_000_000_000L

/** On Windows, a virus scanner may have a file open for a moment after it was written. */
fun <T> retryWhileLocked(action: () -> T): T {
    repeat(20) {
        try {
            return action()
        } catch (_: FileSystemException) {
            Thread.sleep(50)
        }
    }
    return action()
}

fun writeFile(path: Path, data: ByteArray, mtimeNs: Long = T0_NS) {
    Files.createDirectories(path.parent)
    retryWhileLocked {
        Files.write(path, data)
        Files.setLastModifiedTime(path, FileTime.from(mtimeNs, TimeUnit.NANOSECONDS))
    }
}

fun writeFile(path: Path, text: String, mtimeNs: Long = T0_NS) = writeFile(path, text.toByteArray(), mtimeNs)

fun readFile(path: Path): String = String(Files.readAllBytes(path), Charsets.UTF_8)

fun fileNames(dir: Path): List<String> = dir.toFile().list()!!.sorted()

/** Relative path to content for every regular file below [root]. */
fun treeOf(root: Path): Map<String, List<Byte>> = Files.walk(root).use { paths ->
    paths.filter { Files.isRegularFile(it) }.iterator().asSequence()
        .associate { root.relativize(it).joinToString("/") to Files.readAllBytes(it).asList() }
}

fun jobRecord(id: String, status: JobStatus = JobStatus.PLANNING, createdAt: String = "2027-01-01T00:00:00+00:00") = JobRecord(
    jobId = id,
    jobType = JobType.UPLOAD,
    status = status,
    backupId = "WA_$id",
    providerType = "local",
    providerConfigJson = "{}",
    remoteMasterPath = "master",
    remoteBackupPath = "master/WA_$id",
    localPath = "src",
    sourceDevice = "Phone",
    totalFiles = 0,
    totalBytes = 0,
    totalShards = 0,
    createdAt = createdAt,
    updatedAt = createdAt,
)

/** Behaves like a cloud backend (no direct path) on top of a folder, with hooks for fault injection. */
class FakeCloudProvider(private val folder: LocalStorageProvider) : StorageProvider by folder {
    override val providerType: String = "fake_cloud"

    val uploads = CopyOnWriteArrayList<String>()
    val downloads = CopyOnWriteArrayList<String>()
    val metadataWrites = CopyOnWriteArrayList<String>()

    @Volatile var beforeUpload: suspend (String) -> Unit = {}

    @Volatile var beforeDownload: suspend (String) -> Unit = {}

    @Volatile var beforeVerify: (shardsDir: Path) -> Unit = {}

    override fun directLocalPath(remotePath: String): Path? = null

    override suspend fun uploadFile(
        localPath: Path,
        remotePath: String,
        expectedMd5: String,
        resumeKey: String,
        sink: TransferSink,
    ) {
        check(expectedMd5.isNotEmpty() && resumeKey.isNotEmpty())
        beforeUpload(remotePath)
        folder.uploadFile(localPath, remotePath, expectedMd5, resumeKey, sink)
        uploads += Paths.get(remotePath).fileName.toString()
    }

    override suspend fun downloadFile(remotePath: String, localPath: Path, sink: TransferSink) {
        beforeDownload(remotePath)
        folder.downloadFile(remotePath, localPath, sink)
        downloads += Paths.get(remotePath).fileName.toString()
    }

    override suspend fun writeBytes(remotePath: String, data: ByteArray) {
        folder.writeBytes(remotePath, data)
        metadataWrites += Paths.get(remotePath).fileName.toString()
    }

    override suspend fun verifyRemoteShards(shardsDir: String, shards: List<ShardInfo>): List<ShardIssue> {
        beforeVerify(Paths.get(shardsDir))
        return folder.verifyRemoteShards(shardsDir, shards)
    }
}

/** Runs snippets against the real CLI in `cli/wa_backup`. */
object PythonCli {
    private val repoRoot: File = File(System.getProperty("wabackup.repoRoot"))

    private val interpreter: String? by lazy {
        listOfNotNull(System.getenv("WA_BACKUP_PYTHON"), "python", "python3").firstOrNull { command ->
            try {
                val probe = ProcessBuilder(command, "-c", "import sys; sys.exit(sys.version_info < (3, 9))").start()
                probe.waitFor(30, TimeUnit.SECONDS) && probe.exitValue() == 0
            } catch (_: java.io.IOException) {
                false
            }
        }
    }

    fun start(script: String, vararg args: Any): Process {
        if (System.getenv("CI") != null) check(interpreter != null) { "Python 3.9+ is required in CI" }
        assumeTrue(interpreter != null, "Python 3.9+ not found; set WA_BACKUP_PYTHON")
        // From a file, because Windows drops the double quotes of a `-c` argument.
        val file = File.createTempFile("wa_backup_test", ".py").apply { deleteOnExit() }
        file.writeText(script.trimIndent())
        return ProcessBuilder(listOf(interpreter!!, file.path) + args.map(Any::toString))
            .redirectErrorStream(true)
            .apply {
                environment()["PYTHONPATH"] = repoRoot.resolve("cli").path
                environment()["PYTHONUTF8"] = "1"
                environment()["PYTHONDONTWRITEBYTECODE"] = "1"
            }
            .start()
    }

    /** Returns stdout (merged with stderr) and fails the test if the script fails. */
    fun run(script: String, vararg args: Any): String {
        val process = start(script, *args)
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
        return output.replace("\r\n", "\n")
    }
}
