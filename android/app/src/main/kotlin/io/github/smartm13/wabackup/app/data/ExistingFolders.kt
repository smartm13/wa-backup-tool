package io.github.smartm13.wabackup.app.data

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val WHATSAPP_DESTINATION: String = "/sdcard/Android/media/com.whatsapp/WhatsApp"
const val WHATSAPP_BUSINESS_DESTINATION: String = "/sdcard/Android/media/com.whatsapp.w4b/WhatsApp Business"
private const val DOWNLOAD_DIR = "/sdcard/Download"
private const val STAGING_ROOT = "$DOWNLOAD_DIR/wa-backup-staging"

fun whatsAppDestinationFor(variant: String): String =
    if ("w4b" in variant.lowercase(Locale.ROOT)) WHATSAPP_BUSINESS_DESTINATION else WHATSAPP_DESTINATION

/** `WhatsApp` or `WhatsApp Business`. */
fun whatsAppFolderName(variant: String): String = whatsAppDestinationFor(variant).substringAfterLast('/')

/** Always inside [STAGING_ROOT], although [backupId] comes from a file that anyone may have written. */
fun stagingDestination(backupId: String, variant: String): String {
    val stagingBase = Paths.get(STAGING_ROOT).normalize()
    val resolved = stagingBase.resolve(safeFolderName(backupId)).resolve(whatsAppFolderName(variant)).normalize()
    check(resolved.startsWith(stagingBase) && resolved.nameCount == stagingBase.nameCount + 2) {
        "The staging folder would be outside $STAGING_ROOT"
    }
    return resolved.toString()
}

/** Keeps only `[A-Za-z0-9._-]`, so the result is a single path segment that never means "here" or "up". */
internal fun safeFolderName(backupId: String): String {
    val kept = backupId.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._-" }
    return if (kept.all { it == '.' }) "backup" else kept // all {} is also true for an empty name.
}

data class FolderContents(val fileCount: Int, val bytes: Long)

/** What [ExistingFolders] did to a folder. Failures are results, so that callers cannot overlook partial ones. */
sealed interface FolderChange {
    data class Moved(val backupPath: String) : FolderChange

    data object Deleted : FolderChange

    /** [mutated] is true if something was changed before it failed. */
    data class Failed(val message: String, val mutated: Boolean) : FolderChange
}

/** Inspecting, moving and deleting the folder that a restore would write into. */
object ExistingFolders {
    private val WHATSAPP_FOLDERS = setOf("WhatsApp", "WhatsApp Business")
    private const val DELETING_MARK = ".deleting_"
    private val STAMP = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss", Locale.ROOT)

    /** Returns `null` if the folder is missing or contains no files. */
    suspend fun inspect(directory: String): FolderContents? = withContext(Dispatchers.IO) {
        val root = Paths.get(directory)
        if (!Files.isDirectory(root)) return@withContext null
        var count = 0
        var bytes = 0L
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    count++
                    bytes += attrs.size()
                    return FileVisitResult.CONTINUE
                }
            },
        )
        if (count == 0) null else FolderContents(count, bytes)
    }

    /**
     * Where [moveAside] would put [directory]. Outside WhatsApp's package folder when possible,
     * because Android removes that folder together with the app.
     */
    fun moveAsideTarget(directory: String, now: LocalDateTime = LocalDateTime.now()): String =
        asideTarget(directory, ".bak_", now)

    private fun asideTarget(directory: String, mark: String, now: LocalDateTime): String {
        val source = File(directory)
        val name = source.name + mark + STAMP.format(now)
        val volume = volumeRoot(canonical(directory))
        val parent = when {
            volume == null -> source.absoluteFile.parent
            volume == canonical(PermissionHelper.PRIMARY_STORAGE) -> DOWNLOAD_DIR
            else -> volume
        }
        return "$parent/$name"
    }

    /** An atomic rename within one volume; changes nothing if that is impossible. */
    suspend fun moveAside(directory: String, target: String): FolderChange = withContext(Dispatchers.IO) {
        val source = Paths.get(directory)
        try {
            requireWhatsAppFolder(directory)
            val destination = Paths.get(target)
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw IOException("$target already exists")
            destination.parent?.let { Files.createDirectories(it) }
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE)
            FolderChange.Moved(target)
        } catch (_: AtomicMoveNotSupportedException) {
            FolderChange.Failed("This phone cannot move the folder to $target in one step. Nothing was changed.", mutated = false)
        } catch (e: IOException) {
            moveFailed(source, e)
        } catch (e: SecurityException) {
            moveFailed(source, e)
        }
    }

    private fun moveFailed(source: Path, cause: Exception): FolderChange.Failed {
        val mutated = !Files.exists(source, LinkOption.NOFOLLOW_LINKS)
        return FolderChange.Failed("The existing folder could not be moved: ${describe(cause)}", mutated)
    }

    /**
     * First half of deleting [directory]: an instant, reversible rename. Pass the resulting path to
     * [deleteSetAside] once nothing can stop the restore any more.
     */
    suspend fun setAsideForDeletion(directory: String): FolderChange {
        val target = withContext(Dispatchers.IO) { asideTarget(directory, DELETING_MARK, LocalDateTime.now()) }
        return moveAside(directory, target)
    }

    /** Deletes a folder that [setAsideForDeletion] renamed, and refuses any other. */
    suspend fun deleteSetAside(directory: String): FolderChange = withContext(Dispatchers.IO) {
        var deleted = 0
        try {
            val name = File(directory).name
            val isSetAside = WHATSAPP_FOLDERS.any { name.startsWith(it + DELETING_MARK) }
            if (!isSetAside || !File(directory).isDirectory) throw IOException("it is not a folder that was set aside")
            Files.walkFileTree(
                Paths.get(directory),
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.delete(file)
                        deleted++
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null) throw exc
                        Files.delete(dir)
                        deleted++
                        return FileVisitResult.CONTINUE
                    }
                },
            )
            FolderChange.Deleted
        } catch (e: IOException) {
            deleteFailed(directory, deleted, e)
        } catch (e: SecurityException) {
            deleteFailed(directory, deleted, e)
        }
    }

    private fun deleteFailed(directory: String, deleted: Int, cause: Exception): FolderChange.Failed {
        val extent = if (deleted == 0) "could not be deleted" else "was only partly deleted"
        return FolderChange.Failed("$directory $extent: ${describe(cause)}", mutated = deleted > 0)
    }

    /** File system exceptions often carry only the path as their message. */
    private fun describe(cause: Exception): String =
        listOfNotNull(cause.javaClass.simpleName.takeIf { cause is FileSystemException }, cause.message)
            .joinToString(": ").ifEmpty { cause.javaClass.simpleName }

    /** True if one path is the other or lies inside it, seeing through `/sdcard` style aliases. */
    fun overlaps(first: String, second: String): Boolean = isInside(first, second) || isInside(second, first)

    fun isInside(path: String, ancestor: String): Boolean {
        val parent = canonical(ancestor).trimEnd('/')
        val child = canonical(path)
        // Shared storage is case-insensitive.
        return child.equals(parent, ignoreCase = true) || child.startsWith("$parent/", ignoreCase = true)
    }

    fun sameVolume(first: String, second: String): Boolean = volumeRoot(canonical(first)) == volumeRoot(canonical(second))

    private fun canonical(path: String): String = try {
        File(path).canonicalPath
    } catch (_: IOException) {
        File(path).absolutePath
    }

    private fun volumeRoot(canonicalPath: String): String? {
        val parts = canonicalPath.split('/').filter { it.isNotEmpty() }
        return when {
            parts.size > 3 && parts[0] == "storage" && parts[1] == "emulated" -> "/storage/emulated/${parts[2]}"
            parts.size > 2 && parts[0] == "storage" -> "/storage/${parts[1]}"
            else -> null
        }
    }

    /** The last line of defence before a destructive operation. */
    private fun requireWhatsAppFolder(directory: String) {
        val folder = File(directory)
        if (folder.name !in WHATSAPP_FOLDERS || !folder.isDirectory) throw IOException("$directory is not a WhatsApp folder")
    }
}
