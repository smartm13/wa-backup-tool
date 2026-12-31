package io.github.smartm13.wabackup.format

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Executes the real CLI in `cli/wa_backup` against the Kotlin implementation, in both directions. */
class PythonInteropTest {
    @TempDir
    lateinit var work: Path

    @Serializable
    private data class Packed(val shard: ShardInfo, val files: List<FileEntry>)

    @Serializable
    private data class Planned(val shards: List<ShardInfo>, val files: List<FileEntry>)

    private val passphrase = "pässwörd नमस्ते 🔑"
    private val rcloneConf = """
        [gdrive]
        type = drive
        client_id = 123%20abc.apps.googleusercontent.com
        client_secret = GOCSPX-%(not)s_interpolated
        scope = drive.file
        token = {"access_token":"ya29.a0%2FAf=","token_type":"Bearer","refresh_token":"1//0g","expiry":"2026-12-31T21:15:00.123456789+05:30"}
        team_drive =

        [sd card]
        type = local
        nounc = true
    """.trimIndent() + "\n"

    @Test
    fun `config bundles round trip Python to Kotlin to Python`() {
        val settings = ToolSettings("gdrive", "gdrive", "WhatsApp Backups/फ़ोन", 200, 1)
        val remotes = RcloneConfig.parseRcloneConf(rcloneConf)
        Files.createDirectories(work.resolve("state"))
        write("state/config.json", FormatJson.encodeToString(ToolSettings.serializer(), settings))
        write("rclone.conf", rcloneConf)

        // Python encrypts, Kotlin decrypts.
        val exported = python("export_config", buildJsonObject { put("passphrase", JsonPrimitive(passphrase)) })
        val decrypted = listOf("py_encrypted.wacfg", "py_code.txt", "py_plain.wacfg").map { name ->
            val bundle = ConfigBundle.parseBundleInput(read(name))
            assertEquals(name != "py_plain.wacfg", ConfigBundle.isEncrypted(bundle), name)
            ConfigBundle.unpackConfigBundle(bundle, passphrase).also {
                assertEquals(settings, it.toolSettings, name)
                assertEquals(remotes, it.rcloneRemotes, name)
            }
        }
        assertEquals(exported["exported_at"]!!.jsonPrimitive.content, decrypted.first().exportedAt)

        // Kotlin re-encrypts what it decrypted, Python decrypts and applies it.
        val source = decrypted.first()
        val (_, bundle) = ConfigBundle.exportConfigToFile(
            work.resolve("kt_encrypted.wacfg"), source.toolSettings, source.rcloneRemotes, passphrase,
        )
        write("kt_code.txt", ConfigBundle.encodeCompactTransferCode(bundle))
        ConfigBundle.exportConfigToFile(work.resolve("kt_plain.wacfg"), source.toolSettings, source.rcloneRemotes)

        val inputs = listOf("kt_encrypted.wacfg", "kt_code.txt", "kt_plain.wacfg")
        val imported = python(
            "import_config",
            buildJsonObject {
                put("passphrase", JsonPrimitive(passphrase))
                put("inputs", JsonArray(inputs.map(::JsonPrimitive)))
            },
        )
        val payloads = imported["payloads"]!!.jsonArray
        assertEquals(inputs.size, payloads.size)
        for (payload in payloads) {
            assertEquals(exported["tool_settings"], payload.jsonObject["tool_settings"])
            assertEquals(exported["rclone_remotes"], payload.jsonObject["rclone_remotes"])
        }
        assertTrue("Wrong passphrase" in imported["wrong_passphrase_error"]!!.jsonPrimitive.content)
        assertEquals(remotes, RcloneConfig.parseRcloneConf(read("imported_rclone.conf")))
        assertEquals(RcloneConfig.formatRcloneConf(remotes), read("imported_rclone.conf").replace("\r\n", "\n"))
        assertEquals(
            settings,
            FormatJson.decodeFromString(ToolSettings.serializer(), read("imported_state/config.json")),
        )
    }

    @Test
    fun `shard packed by Python extracts in Kotlin`() {
        val (shard, files) = createSourceTree()
        val result = python("write_shard", packedJson(Packed(shard, files)))
        val packed = CompactJson.decodeFromJsonElement(Packed.serializer(), result)

        val dest = work.resolve("kt_dest")
        val (count, bytes) = TarEngine.extractShardTar(
            tarPath = work.resolve(packed.shard.filename),
            destRoot = dest,
            pid = 4242,
            expectedSha256 = packed.shard.sha256,
            expectedFileHashes = packed.files.associate { it.relPath to it.sha256 },
        )

        assertEquals(files.size, count)
        assertEquals(files.sumOf { it.size }, bytes)
        assertEquals(packed.shard.tarBytes, Files.size(work.resolve(packed.shard.filename)))
        for (file in packed.files) {
            val extracted = dest.resolve(file.relPath)
            assertEquals(file.sha256, computeFileHashes(extracted).sha256, file.relPath)
            assertMtimeClose(file.mtimeNs, Files.getLastModifiedTime(extracted).to(TimeUnit.NANOSECONDS), file.relPath)
        }
    }

    @Test
    fun `shard packed by Kotlin extracts in Python`() {
        val (shard, files) = createSourceTree()
        val (packedShard, packedFiles) =
            TarEngine.writeShardTar(work.resolve("src"), shard, files, work.resolve(shard.filename))

        val result = python("extract_shard", packedJson(Packed(packedShard, packedFiles)))

        assertEquals(files.size.toLong(), result["count"]!!.jsonPrimitive.long)
        assertEquals(files.sumOf { it.size }, result["bytes"]!!.jsonPrimitive.long)
        val extracted = CompactJson
            .decodeFromJsonElement(ListSerializer(FileEntry.serializer()), result["files"]!!)
            .associateBy { it.relPath }
        assertEquals(packedFiles.map { it.relPath }.toSet(), extracted.keys)
        for (file in packedFiles) {
            val actual = extracted.getValue(file.relPath)
            assertEquals(file.sha256, actual.sha256, file.relPath)
            assertEquals(file.size, actual.size, file.relPath)
            assertMtimeClose(file.mtimeNs, actual.mtimeNs, file.relPath)
        }
    }

    @Test
    fun `planShards matches Python`() {
        val paths = listOf(
            "Databases/msgstore.db.crypt14",
            "Databases/msgstore-2026-12-30.1.db.crypt14",
            "Backups/wa.db.crypt14",
            "Backups/chatsettingsbackup.db.crypt1",
            "DatabasesOld/not-priority.db",
            "Databases",
            "Backups2/x",
            "Media/a.jpg",
            "Media/Z.jpg",
            "Media/नमस्ते.pdf",
            "Media/é.jpg",
            "Media/e\u0301.jpg",
            "Media/\uFF5E fullwidth.jpg", // U+FF5E sorts before emoji by code point, after it by UTF-16
            "Media/😀.jpg",
            "Media/😀/nested.jpg",
            "Media/\uE000 private use.jpg",
            "Media/中文.opus",
            "Media/a b.jpg",
            "Media/a-b.jpg",
            "Media/a/b.jpg",
            ".Shared/hidden",
            "\uD83D\uDCC1 root/file",
        )
        val sizes = listOf(40L, 60L, 0L, 99L, 100L, 101L, 250L, 1L, 33L)
        val entries = (0 until 3).flatMap { round ->
            paths.mapIndexed { i, path ->
                FileEntry(if (round == 0) path else "$path.$round", sizes[(i * 7 + round) % sizes.size], 1_700_000_000_000_000_000L + i)
            }
        }.reversed()

        for (target in listOf(1L, 100L, 101L, 1000L, DEFAULT_SHARD_BYTES)) {
            val expected = CompactJson.decodeFromJsonElement(
                Planned.serializer(),
                python(
                    "plan",
                    buildJsonObject {
                        put("target", JsonPrimitive(target))
                        put("files", CompactJson.encodeToJsonElement(ListSerializer(FileEntry.serializer()), entries))
                    },
                ),
            )
            val (shards, files) = TarEngine.planShards(entries, target)
            assertEquals(expected.shards, shards, "target=$target")
            assertEquals(expected.files, files, "target=$target")
        }
    }

    @Test
    fun `manifest and status JSON are byte-identical to Python output`() {
        val manifest = Manifest(
            backupId = "WA_20261231_201500_OnePlusNord",
            createdAt = "2026-12-31T20:15:00+00:00",
            sourceDevice = "OnePlus \"Nord\" \\ 5G",
            sourcePath = "/sdcard/Android/media/com.whatsapp/WhatsApp",
            latestMsgstore = MsgstoreInfo("Databases/msgstore.db.crypt14", 128450560, "2026-12-31T02:35:12+00:00", 1798684512.0),
            totalFiles = 1,
            totalDirs = 2,
            totalBytes = 25769803776,
            emptyDirs = listOf("Media/WhatsApp Animated Gifs/Sent", "Media/खाली 📁"),
            shards = listOf(ShardInfo(0, "shard_0000.tar", 1, 5, 10240, "ab", "cd")),
            files = listOf(FileEntry("Media/tab\there\u0001 é😀.jpg", 5, 1798684512123456789, 0, "ef")),
        )
        write("full.json", FormatJson.encodeToString(Manifest.serializer(), manifest))
        write("empty.json", FormatJson.encodeToString(Manifest.serializer(), Manifest()))
        write(
            "fractional.json",
            FormatJson.encodeToString(MsgstoreInfo.serializer(), MsgstoreInfo("x", 1, "", 1798684512.1234567)),
        )
        write("status.json", FormatJson.encodeToString(BackupStatus.serializer(), BackupStatus(state = "COMPLETE")))

        val names = listOf("full.json", "empty.json", "fractional.json", "status.json")
        python("reserialize", buildJsonObject { put("inputs", JsonArray(names.map(::JsonPrimitive))) })

        for (name in names) {
            assertEquals(read("py_$name"), read(name), name)
            assertArrayEquals(Files.readAllBytes(work.resolve("py_$name")), Files.readAllBytes(work.resolve(name)), name)
        }
    }

    @Test
    fun `formatting helpers and default settings match Python`() {
        val sizes = listOf(0L, 1023, 1024, 1152, 1280, 1536, 10_000, 1_048_575, 1_048_576, 25_769_803_776, 1L shl 50, -2048)
        val names = listOf("OnePlus Nord", "फ़ोन", "SM-G998B/DS (5G) with a very long name", "")
        val result = python(
            "helpers",
            buildJsonObject {
                put("sizes", JsonArray(sizes.map { JsonPrimitive(it) }))
                put("names", JsonArray(names.map(::JsonPrimitive)))
            },
        )
        assertEquals(result["format_bytes"]!!.jsonArray.map { it.jsonPrimitive.content }, sizes.map(::formatBytes))
        assertEquals(result["slugs"]!!.jsonArray.map { it.jsonPrimitive.content }, names.map(::slugifyDevice))
        assertEquals(
            result["default_settings"],
            CompactJson.encodeToJsonElement(ToolSettings.serializer(), ToolSettings()),
        )
    }

    // ------------------------------------------------------------------ fixtures

    private fun createSourceTree(): Pair<ShardInfo, List<FileEntry>> {
        val random = java.util.Random(7)
        val contents = linkedMapOf(
            "Databases/msgstore.db.crypt14" to ByteArray(2_500_000).also(random::nextBytes),
            "Backups/wa.db.crypt14" to ByteArray(512).also(random::nextBytes),
            "Media/WhatsApp Images/😀 party 🎉.jpg" to ByteArray(10_000).also(random::nextBytes),
            // 214 UTF-8 bytes: needs PAX, fits NAME_MAX, and stays below Python's 260-char limit on Windows.
            "Media/WhatsApp Documents/" + "नमस्ते".repeat(11) + "abcdefghijkl.pdf" to "document".toByteArray(),
            "Media/empty.nomedia" to ByteArray(0),
            "root file.txt" to "root".toByteArray(),
        )
        val mtime = Instant.parse("2026-12-31T02:35:12.123456700Z")
        val files = contents.entries.mapIndexed { i, (relPath, data) ->
            val path = work.resolve("src").resolve(relPath)
            Files.createDirectories(path.parent)
            Files.write(path, data)
            Files.setLastModifiedTime(path, FileTime.from(mtime.plusSeconds(i.toLong())))
            FileEntry(relPath, data.size.toLong(), Files.getLastModifiedTime(path).to(TimeUnit.NANOSECONDS))
        }
        val (shards, assigned) = TarEngine.planShards(files)
        return shards.single() to assigned
    }

    private fun packedJson(packed: Packed): JsonObject =
        CompactJson.encodeToJsonElement(Packed.serializer(), packed).jsonObject

    /** Python carries mtimes as doubles, which resolve only about 240 ns at current epochs. */
    private fun assertMtimeClose(expectedNs: Long, actualNs: Long, label: String) =
        assertTrue(abs(expectedNs - actualNs) <= 1_000, "$label mtime: expected $expectedNs, got $actualNs")

    private fun write(name: String, text: String) {
        Files.write(work.resolve(name), text.toByteArray(Charsets.UTF_8))
    }

    private fun read(name: String): String = String(Files.readAllBytes(work.resolve(name)), Charsets.UTF_8)

    private fun python(command: String, args: JsonElement): JsonObject {
        write("args.json", args.toString())
        Files.deleteIfExists(work.resolve("result.json"))
        val script = work.resolve("interop_driver.py")
        javaClass.getResourceAsStream("/python/interop_driver.py")!!.use { input ->
            Files.write(script, input.readBytes())
        }
        val log = work.resolve("python.log")
        val process = ProcessBuilder(python!!, script.toString(), command, work.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .apply {
                environment()["PYTHONPATH"] = repoRoot.resolve("cli").toString()
                environment()["PYTHONUTF8"] = "1"
                environment()["PYTHONDONTWRITEBYTECODE"] = "1"
                environment()["WA_BACKUP_STATE_DIR"] = work.resolve("default_state").toString()
            }
            .start()
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail<Unit>("Python '$command' timed out")
        }
        assertEquals(0, process.exitValue()) { "Python '$command' failed:\n${read("python.log")}" }
        return CompactJson.parseToJsonElement(read("result.json")).jsonObject
    }

    companion object {
        private val repoRoot: Path = Path.of(System.getProperty("wabackup.repoRoot"))
        private var python: String? = null

        @JvmStatic
        @BeforeAll
        fun findPython() {
            val candidates = listOfNotNull(System.getenv("WA_BACKUP_PYTHON"), "python", "python3")
            python = candidates.firstOrNull(::isUsablePython)
            // A skip would hide an interop regression in CI, so there a missing Python is a failure.
            if (python == null && System.getenv("CI") != null) fail<Unit>("Python 3.9+ is required in CI")
            assumeTrue(python != null, "Python 3.9+ not found; set WA_BACKUP_PYTHON")
        }

        private fun isUsablePython(command: String): Boolean = try {
            val process = ProcessBuilder(command, "-c", "import sys; sys.exit(sys.version_info < (3, 9))")
                .redirectErrorStream(true)
                .start()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        } catch (_: java.io.IOException) {
            false
        }
    }
}
