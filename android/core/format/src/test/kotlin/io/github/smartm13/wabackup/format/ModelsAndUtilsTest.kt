package io.github.smartm13.wabackup.format

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import java.util.Locale
import kotlin.math.sign
import kotlin.streams.toList
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ModelsAndUtilsTest {
    @Test
    fun `manifest reads the documented schema and ignores unknown fields`() {
        val manifest = FormatJson.decodeFromString(
            Manifest.serializer(),
            """
            {"format_version": 1, "backup_id": "WA_1", "future_field": {"x": 1}, "latest_msgstore": null,
             "total_bytes": 25769803776,
             "shards": [{"index": 0, "filename": "shard_0000.tar", "file_count": 1, "raw_bytes": 5}],
             "files": [{"rel_path": "a", "size": 5, "mtime_ns": 1798684512000000001, "shard_index": 0}]}
            """.trimIndent(),
        )
        assertNull(manifest.latestMsgstore)
        assertEquals(25769803776, manifest.totalBytes)
        assertEquals(ShardInfo(0, "shard_0000.tar", 1, 5), manifest.shards.single())
        assertEquals(1798684512000000001, manifest.files.single().mtimeNs)
        assertEquals("com.whatsapp", manifest.whatsappVariant)
    }

    @Test
    fun `tool settings contain exactly the CLI keys`() {
        val keys = CompactJson.encodeToJsonElement(ToolSettings.serializer(), ToolSettings()).jsonObject.keys
        assertEquals(
            listOf("default_provider", "default_rclone_remote", "default_master_dir", "default_shard_mib", "max_parallel_jobs"),
            keys.toList(),
        )
    }

    @Test
    fun `path comparator equals unsigned UTF-8 byte order`() {
        val samples = listOf(
            "", "a", "ab", "b", "A", "a/b", "a-b", "é", "e\u0301", "नमस्ते", "\u07FF", "\u0800",
            "\uD7FF", "\uE000", "\uFF5E", "\uFFFD", "😀", "😀a", "🎉", "a😀", "a\uFF5E", "\uDBFF\uDFFF",
        )
        for (a in samples) for (b in samples) {
            assertEquals(byteOrder(a, b).sign, Utf8PathComparator.compare(a, b).sign, "'$a' vs '$b'")
        }
    }

    private fun byteOrder(a: String, b: String): Int {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        for (i in 0 until minOf(x.size, y.size)) {
            if (x[i] != y[i]) return (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
        }
        return x.size - y.size
    }

    @Test
    fun `timestamps and ids ignore the default locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
            assertEquals("2026-12-31T20:15:00+00:00", utcNowIso(Instant.parse("2026-12-31T20:15:00.987Z")))
            val now = LocalDateTime.of(2026, 1, 2, 3, 4, 5)
            assertEquals("WA_20260102_030405_OnePlusNord", generateBackupId("OnePlus Nord", now = now))
            assertEquals("WA_20260102_030405_Device_beforetrip", generateBackupId("फ़ोन", " before trip ", now))
            assertEquals("1.50 KiB", formatBytes(1536))
            assertEquals("shard_0000.tar", TarEngine.planShards(listOf(FileEntry("a", 1, 0))).first.single().filename)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `hashes match known digests`(@TempDir dir: Path) {
        val sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val md5 = "900150983cd24fb0d6963f7d28e17f72"
        val abc = "abc".toByteArray()
        assertEquals(sha256, sha256Hex(abc))
        assertEquals(md5, md5Hex(abc))
        val file = Files.write(dir.resolve("abc"), abc)
        assertEquals(FileHashes(sha256, md5, 3), computeFileHashes(file))
    }

    /** `-Xjdk-release=11` blocks newer JDK APIs; these exist in JDK 11 but not on Android API 30. */
    @Test
    fun `core modules avoid APIs missing on Android 11`() {
        val banned = Regex(
            """HexFormat|ProcessHandle|\.readAllBytes\(|\.readNBytes\(|\.transferTo\(|\.readString\(|\.writeString\(|""" +
                """\.removeFirst\(|\.removeLast\(|java\.net\.http|Path\.of\(""",
        )
        val coreDir = Path.of(System.getProperty("wabackup.repoRoot"), "android", "core")
        val sources = Files.walk(coreDir).use { paths ->
            paths.filter { it.toString().replace('\\', '/').contains("/src/main/") && it.toString().endsWith(".kt") }.toList()
        }
        assertTrue(sources.size >= 7, "Unexpected source layout: $sources")
        val violations = sources.flatMap { file ->
            Files.readAllLines(file).mapIndexedNotNull { i, line ->
                banned.find(line)?.let { "${file.fileName}:${i + 1}: ${it.value}" }
            }
        }
        assertEquals(emptyList<String>(), violations)
    }
}
