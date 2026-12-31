package io.github.smartm13.wabackup.engine.merge

import io.github.smartm13.wabackup.engine.api.MergeBucket
import io.github.smartm13.wabackup.engine.api.MergePreview
import io.github.smartm13.wabackup.engine.api.MergeSampleItem
import io.github.smartm13.wabackup.engine.api.MergeStrategy
import io.github.smartm13.wabackup.engine.api.MergeStrategyReport
import io.github.smartm13.wabackup.engine.io.RESTORE_TEMP_PREFIX
import io.github.smartm13.wabackup.format.Manifest
import io.github.smartm13.wabackup.format.Utf8PathComparator
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Dry-run comparison of a destination tree with a backup manifest. */
object MergeAnalyzer {
    /** Covers the timestamp granularity of Android's FUSE layer, FAT32 and TAR headers. */
    const val MTIME_TOLERANCE_NS: Long = 2_000_000_000L

    /** Metadata-only walk: `/`-separated relative path to size and mtime in ns. Empty if there is no such folder. */
    fun scanExistingTreeMetadata(destRoot: Path): Map<String, Pair<Long, Long>> {
        val existing = HashMap<String, Pair<Long, Long>>()
        if (!Files.isDirectory(destRoot)) return existing
        val root = destRoot.toRealPath() // walkFileTree does not descend into a symlinked root
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!file.fileName.toString().startsWith(RESTORE_TEMP_PREFIX)) {
                    existing[root.relativize(file).joinToString("/")] =
                        attrs.size() to attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, exc: IOException?) = FileVisitResult.CONTINUE
        })
        return existing
    }

    /** Computes the reports of both strategies in one pass over [manifest]. */
    fun analyzeMergePreview(existingMap: Map<String, Pair<Long, Long>>, manifest: Manifest): MergePreview {
        val added = ArrayList<MergeSampleItem>()
        val name = Tally(MergeStrategy.OVERRIDE_NAME)
        val date = Tally(MergeStrategy.OVERRIDE_DATE)
        val backupPaths = HashSet<String>(manifest.files.size * 2)

        for (entry in manifest.files.sortedWith(compareBy(Utf8PathComparator) { it.relPath })) {
            backupPaths.add(entry.relPath)
            val current = existingMap[entry.relPath]
            val item = MergeSampleItem(entry.relPath, entry.size, entry.mtimeNs, current?.first, current?.second)
            if (current == null) {
                added += item
                name.neededShards += entry.shardIndex
                date.neededShards += entry.shardIndex
                continue
            }
            name.override(item, entry.shardIndex)

            val (currentSize, currentMtimeNs) = current
            val newerByNs = currentMtimeNs - entry.mtimeNs
            when {
                newerByNs > MTIME_TOLERANCE_NS -> {
                    date.skipped += item
                    date.skippedNewer++
                    if (entry.relPath.startsWith("Databases/") || entry.relPath.startsWith("Backups/")) {
                        date.skippedDbFiles += entry.relPath
                    }
                }
                abs(newerByNs) <= MTIME_TOLERANCE_NS && currentSize == entry.size -> date.skipped += item
                else -> date.override(item, entry.shardIndex)
            }
        }
        val untouched = existingMap.entries
            .filter { it.key !in backupPaths }
            .map { (path, meta) -> MergeSampleItem(path, null, null, meta.first, meta.second) }
            .sortedWith(compareBy(Utf8PathComparator) { it.relPath })

        return Preview(added, untouched, name, date, manifest.shards.size)
    }

    private class Tally(val strategy: MergeStrategy) {
        val overridden = ArrayList<MergeSampleItem>()
        val skipped = ArrayList<MergeSampleItem>()
        val skippedDbFiles = ArrayList<String>()
        val neededShards = HashSet<Int>()
        var skippedNewer = 0
        var growthBytes = 0L

        fun override(item: MergeSampleItem, shardIndex: Int) {
            overridden += item
            growthBytes += maxOf(0, item.backupSize!! - item.existingSize!!)
            neededShards += shardIndex
        }
    }

    private class Preview(
        private val added: List<MergeSampleItem>,
        private val untouched: List<MergeSampleItem>,
        private val name: Tally,
        private val date: Tally,
        private val totalShards: Int,
    ) : MergePreview {
        override val nameReport: MergeStrategyReport = report(name)
        override val dateReport: MergeStrategyReport = report(date)

        override fun samples(strategy: MergeStrategy, bucket: MergeBucket, offset: Int, limit: Int): List<MergeSampleItem> {
            require(offset >= 0 && limit >= 0) { "offset and limit must not be negative" }
            val items = when (bucket) {
                MergeBucket.ADDED -> added
                MergeBucket.OVERRIDDEN -> tally(strategy).overridden
                MergeBucket.SKIPPED -> tally(strategy).skipped
                MergeBucket.UNTOUCHED -> untouched
            }
            val from = minOf(offset, items.size)
            return items.subList(from, from + minOf(limit, items.size - from)).toList()
        }

        override fun skipRelPaths(strategy: MergeStrategy): Set<String> =
            tally(strategy).skipped.mapTo(LinkedHashSet()) { it.relPath }

        private fun tally(strategy: MergeStrategy): Tally = when (strategy) {
            MergeStrategy.OVERRIDE_NAME -> name
            MergeStrategy.OVERRIDE_DATE -> date
        }

        private fun report(tally: Tally): MergeStrategyReport {
            val addedBytes = added.sumOf { it.backupSize!! }
            return MergeStrategyReport(
                strategy = tally.strategy,
                addedCount = added.size,
                addedBytes = addedBytes,
                overriddenCount = tally.overridden.size,
                overriddenBytes = tally.overridden.sumOf { it.backupSize!! },
                skippedCount = tally.skipped.size,
                skippedBytes = tally.skipped.sumOf { it.backupSize!! },
                skippedNewerCount = tally.skippedNewer,
                skippedIdenticalCount = tally.skipped.size - tally.skippedNewer,
                untouchedCount = untouched.size,
                untouchedBytes = untouched.sumOf { it.existingSize!! },
                skippedDbFiles = tally.skippedDbFiles,
                netExtraBytes = addedBytes + tally.growthBytes,
                shardsToDownload = tally.neededShards.size,
                totalShards = totalShards,
            )
        }
    }
}
