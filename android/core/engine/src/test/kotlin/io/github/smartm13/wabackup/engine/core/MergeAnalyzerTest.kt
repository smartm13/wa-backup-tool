package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.api.MergeBucket
import io.github.smartm13.wabackup.engine.api.MergeSampleItem
import io.github.smartm13.wabackup.engine.api.MergeStrategy.OVERRIDE_DATE
import io.github.smartm13.wabackup.engine.api.MergeStrategy.OVERRIDE_NAME
import io.github.smartm13.wabackup.engine.api.MergeStrategyReport
import io.github.smartm13.wabackup.engine.merge.MergeAnalyzer
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.Manifest
import io.github.smartm13.wabackup.format.ShardInfo
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MergeAnalyzerTest {
    private fun manifest(vararg files: FileEntry) = Manifest(
        files = files.toList(),
        shards = files.map { it.shardIndex }.distinct().map { ShardInfo(it, "shard_$it.tar", 1, 1) },
    )

    // The scenario of the CLI's test_analyze_merge_impact_both_strategies.
    private val backup = manifest(
        FileEntry("Databases/msgstore.db.crypt14", 500, T0_NS, 0),
        FileEntry("Media/old_on_phone.jpg", 400, T0_NS + 10 * SECOND_NS, 0),
        FileEntry("Media/same_file.jpg", 300, T0_NS, 1),
        FileEntry("Media/same_date_corrupt.jpg", 350, T0_NS, 1),
        FileEntry("Media/only_in_backup.jpg", 600, T0_NS, 2),
    )
    private val existing = mapOf(
        "Databases/msgstore.db.crypt14" to (520L to T0_NS + 60 * SECOND_NS),
        "Media/old_on_phone.jpg" to (400L to T0_NS),
        "Media/same_file.jpg" to (300L to T0_NS + SECOND_NS / 2),
        "Media/same_date_corrupt.jpg" to (100L to T0_NS),
        "Media/only_on_device.jpg" to (999L to T0_NS),
    )

    @Test
    fun `both strategies are computed exactly`() {
        val preview = MergeAnalyzer.analyzeMergePreview(existing, backup)
        assertEquals(
            MergeStrategyReport(
                OVERRIDE_NAME, addedCount = 1, addedBytes = 600, overriddenCount = 4, overriddenBytes = 1550,
                untouchedCount = 1, untouchedBytes = 999, netExtraBytes = 850, shardsToDownload = 3, totalShards = 3,
            ),
            preview.nameReport,
        )
        assertEquals(
            MergeStrategyReport(
                OVERRIDE_DATE, addedCount = 1, addedBytes = 600, overriddenCount = 2, overriddenBytes = 750,
                skippedCount = 2, skippedBytes = 800, skippedNewerCount = 1, skippedIdenticalCount = 1,
                untouchedCount = 1, untouchedBytes = 999, skippedDbFiles = listOf("Databases/msgstore.db.crypt14"),
                netExtraBytes = 850, shardsToDownload = 3, totalShards = 3,
            ),
            preview.dateReport,
        )
        assertEquals(setOf("Databases/msgstore.db.crypt14", "Media/same_file.jpg"), preview.skipRelPaths(OVERRIDE_DATE))
        assertTrue(preview.skipRelPaths(OVERRIDE_NAME).isEmpty())
    }

    @Test
    fun `the two second tolerance is inclusive`() {
        fun dateBucket(offsetNs: Long, size: Long): MergeBucket {
            val preview = MergeAnalyzer.analyzeMergePreview(
                mapOf("f" to (size to T0_NS + offsetNs)), manifest(FileEntry("f", 10, T0_NS, 0)),
            )
            return MergeBucket.entries.single { preview.dateReport.count(it) == 1 }
        }
        val limit = 2 * SECOND_NS
        for (offset in listOf(-limit, 0, limit)) {
            assertEquals(MergeBucket.SKIPPED, dateBucket(offset, 10), "same size, offset $offset")
            assertEquals(MergeBucket.OVERRIDDEN, dateBucket(offset, 11), "other size, offset $offset")
        }
        assertEquals(MergeBucket.SKIPPED, dateBucket(limit + 1, 11), "newer on the device")
        assertEquals(MergeBucket.OVERRIDDEN, dateBucket(-limit - 1, 10), "older on the device")
    }

    @Test
    fun `only newer files under Databases and Backups raise the warning`() {
        val newer = 5L to T0_NS + 60 * SECOND_NS
        val paths = listOf("Databases/a", "Backups/b", "DatabasesOld/c", "Media/Databases/d")
        val files = paths.map { FileEntry(it, 5, T0_NS, 0) } + FileEntry("Databases/identical", 5, T0_NS, 0)
        val preview = MergeAnalyzer.analyzeMergePreview(
            paths.associateWith { newer } + ("Databases/identical" to (5L to T0_NS)), manifest(*files.toTypedArray()),
        )
        assertEquals(listOf("Backups/b", "Databases/a"), preview.dateReport.skippedDbFiles)
        assertEquals(0, preview.dateReport.shardsToDownload)
        assertEquals(1, preview.nameReport.shardsToDownload)
    }

    @Test
    fun `samples are paged in path order`() {
        val files = (0 until 25).map { FileEntry("Media/%02d.jpg".format(it), 1, T0_NS, 0) }
        val preview = MergeAnalyzer.analyzeMergePreview(emptyMap(), manifest(*files.shuffled().toTypedArray()))
        fun page(offset: Int, limit: Int) = preview.samples(OVERRIDE_DATE, MergeBucket.ADDED, offset, limit).map { it.relPath }

        assertEquals(files.take(10).map { it.relPath }, page(0, 10))
        assertEquals(files.drop(20).map { it.relPath }, page(20, 10))
        assertTrue(page(25, 10).isEmpty() && page(1000, 10).isEmpty() && page(0, 0).isEmpty())
        assertEquals(25, page(0, Int.MAX_VALUE).size)
        assertEquals(24, page(1, Int.MAX_VALUE).size)

        val mixed = MergeAnalyzer.analyzeMergePreview(existing, backup)
        assertEquals(
            listOf(MergeSampleItem("Media/only_on_device.jpg", null, null, 999, T0_NS)),
            mixed.samples(OVERRIDE_NAME, MergeBucket.UNTOUCHED, 0, 5),
        )
        assertEquals(
            MergeSampleItem("Databases/msgstore.db.crypt14", 500, T0_NS, 520, T0_NS + 60 * SECOND_NS),
            mixed.samples(OVERRIDE_DATE, MergeBucket.SKIPPED, 0, 1).single(),
        )
    }

    @Test
    fun `the tree scan reads metadata and ignores restore leftovers`(@TempDir dir: Path) {
        writeFile(dir.resolve("Media/Sent/\uD83D\uDE00.jpg"), "abc", T0_NS)
        writeFile(dir.resolve("Media/.wa_tmp_12_deadbeef"), "junk")
        writeFile(dir.resolve("root.txt"), "", T0_NS + SECOND_NS)
        assertEquals(
            mapOf("Media/Sent/\uD83D\uDE00.jpg" to (3L to T0_NS), "root.txt" to (0L to T0_NS + SECOND_NS)),
            MergeAnalyzer.scanExistingTreeMetadata(dir),
        )
        assertTrue(MergeAnalyzer.scanExistingTreeMetadata(dir.resolve("absent")).isEmpty())
    }
}
