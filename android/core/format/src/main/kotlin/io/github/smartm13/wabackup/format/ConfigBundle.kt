package io.github.smartm13.wabackup.format

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Bad input, wrong passphrase, or failed authentication. Messages never contain secrets. */
class ConfigBundleException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Decrypted and validated contents of a config bundle. */
data class ConfigPayload(
    val exportedAt: String,
    val sourceHost: String,
    /** Only the settings present in the bundle; see [applySettingsTo]. */
    val rawToolSettings: JsonObject,
    val rcloneRemotes: Map<String, Map<String, String>>,
) {
    /** The bundled settings, with defaults for anything the bundle omitted. */
    val toolSettings: ToolSettings get() = applySettingsTo(ToolSettings())

    /** Overlays the bundled settings on [current], leaving absent or mistyped keys unchanged. */
    fun applySettingsTo(current: ToolSettings): ToolSettings {
        fun text(key: String, fallback: String) =
            (rawToolSettings[key] as? JsonPrimitive)?.contentOrNull ?: fallback

        fun int(key: String, fallback: Int) =
            (rawToolSettings[key] as? JsonPrimitive)?.intOrNull ?: fallback

        return ToolSettings(
            defaultProvider = text("default_provider", current.defaultProvider),
            defaultRcloneRemote = text("default_rclone_remote", current.defaultRcloneRemote),
            defaultMasterDir = text("default_master_dir", current.defaultMasterDir),
            defaultShardMib = int("default_shard_mib", current.defaultShardMib),
            maxParallelJobs = int("max_parallel_jobs", current.maxParallelJobs),
        )
    }

    /** Redacted: remotes contain OAuth tokens. */
    override fun toString(): String =
        "ConfigPayload(exportedAt=$exportedAt, sourceHost=$sourceHost, " +
            "remotes=${rcloneRemotes.keys}, secrets=<redacted>)"
}

/**
 * Portable config export/import, interoperable with the CLI's `config_bundle.py`.
 *
 * Encrypted form: zlib -> XOR with a SHA-256 counter keystream -> HMAC-SHA256 over
 * `"v1" || salt || nonce || ciphertext`, both keys derived with PBKDF2-HMAC-SHA256. The MAC is
 * always checked before the ciphertext is decrypted or decompressed.
 */
object ConfigBundle {
    const val BUNDLE_FORMAT: String = "wa-backup-config"
    const val BUNDLE_VERSION: Int = 1
    const val COMPACT_PREFIX: String = "WABCFG1:"
    const val PBKDF2_ITERATIONS: Int = 200_000

    /** Limits on untrusted input: decompression bombs and CPU exhaustion. */
    const val MAX_INFLATED_BYTES: Int = 4 * 1024 * 1024
    const val MAX_PBKDF2_ITERATIONS: Int = 1_000_000

    private const val KDF_NAME = "pbkdf2_hmac_sha256"
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 16
    private const val KEY_BYTES = 32
    private val MAC_CONTEXT = "v1".toByteArray(Charsets.US_ASCII)

    // ------------------------------------------------------------------ public API

    /**
     * Builds a bundle: an encrypted envelope when [passphrase] is non-empty, plain JSON otherwise.
     *
     * @param selectedRemotes remotes to include, or `null` for all of them.
     */
    fun buildConfigBundle(
        toolSettings: ToolSettings,
        rcloneRemotes: Map<String, Map<String, String>> = emptyMap(),
        passphrase: String = "",
        selectedRemotes: Collection<String>? = null,
        includeRclone: Boolean = true,
        sourceHost: String = "android",
        exportedAt: String = utcNowIso(),
    ): JsonObject {
        val remotes = when {
            !includeRclone -> emptyMap()
            selectedRemotes == null -> rcloneRemotes
            else -> selectedRemotes.filter { it in rcloneRemotes }.associateWith { rcloneRemotes.getValue(it) }
        }
        val payload = buildJsonObject {
            put("format", JsonPrimitive(BUNDLE_FORMAT))
            put("version", JsonPrimitive(BUNDLE_VERSION))
            put("exported_at", JsonPrimitive(exportedAt))
            put("source_host", JsonPrimitive(sourceHost))
            put("tool_settings", CompactJson.encodeToJsonElement(ToolSettings.serializer(), toolSettings))
            put("rclone_remotes", JsonObject(remotes.mapValues { (_, kv) -> JsonObject(kv.mapValues { JsonPrimitive(it.value) }) }))
        }
        if (passphrase.isEmpty()) return JsonObject(payload + ("encrypted" to JsonPrimitive(false)))
        return encryptPayload(compactBytes(payload), passphrase, randomBytes(SALT_BYTES), randomBytes(NONCE_BYTES))
    }

    /** Single-line copy/paste form: `WABCFG1:` + padded URL-safe Base64 of the zlib-compressed JSON. */
    fun encodeCompactTransferCode(bundle: JsonObject): String =
        COMPACT_PREFIX + Base64.getUrlEncoder().encodeToString(zlibCompress(compactBytes(bundle)))

    /** Accepts `.wacfg` JSON text or a `WABCFG1:` transfer code, tolerating whitespace and line wraps. */
    fun parseBundleInput(rawText: String): JsonObject {
        var text = rawText.trim()
        if (text.startsWith(COMPACT_PREFIX)) {
            val code = text.substring(COMPACT_PREFIX.length).filterNot { it.isWhitespace() }
            val compressed = decodeBase64(code, "Invalid transfer code")
            text = String(zlibDecompress(compressed, "Invalid transfer code"), Charsets.UTF_8)
        }
        val bundle = parseObject(text) ?: throw ConfigBundleException("Invalid config bundle JSON.")
        requireFormat(bundle, "Not a valid wa-backup-tool configuration bundle.")
        return bundle
    }

    /** Decrypts [bundle] if needed and returns its validated contents. */
    fun unpackConfigBundle(bundle: JsonObject, passphrase: String = ""): ConfigPayload {
        requireFormat(bundle, "Not a valid wa-backup-tool configuration bundle.")
        val payload = if (isEncrypted(bundle)) {
            if (passphrase.isEmpty()) {
                throw ConfigBundleException("This config bundle is encrypted: passphrase required.")
            }
            parseObject(String(decryptPayload(bundle, passphrase), Charsets.UTF_8))
                ?: throw ConfigBundleException("Decrypted payload is invalid JSON.")
        } else {
            bundle
        }
        requireFormat(payload, "Invalid inner config payload.")

        val remotes = LinkedHashMap<String, Map<String, String>>()
        (payload["rclone_remotes"] as? JsonObject)?.forEach { (name, section) ->
            if (section is JsonObject) remotes[name] = section.mapValues { (_, value) -> scalarText(value) }
        }
        return ConfigPayload(
            exportedAt = (payload["exported_at"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            sourceHost = (payload["source_host"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            rawToolSettings = payload["tool_settings"] as? JsonObject ?: JsonObject(emptyMap()),
            rcloneRemotes = remotes,
        )
    }

    fun isEncrypted(bundle: JsonObject): Boolean = when (val flag = bundle["encrypted"]) {
        null, is JsonNull -> false
        is JsonPrimitive -> flag.content !in setOf("", "false", "0")
        else -> true
    }

    /**
     * Checks everything about [bundle] that can be checked without its passphrase.
     *
     * @throws ConfigBundleException if no passphrase could open it.
     */
    fun requireWellFormed(bundle: JsonObject) {
        requireFormat(bundle, "Not a valid wa-backup-tool configuration bundle.")
        if (isEncrypted(bundle)) parseEnvelope(bundle)
    }

    /** The exact text of a `.wacfg` file, for callers that write through a content URI. */
    fun bundleToFileText(bundle: JsonObject): String = FormatJson.encodeToString(JsonObject.serializer(), bundle)

    /** [buildConfigBundle], written atomically to [destPath] with owner-only permissions if supported. */
    fun exportConfigToFile(
        destPath: Path,
        toolSettings: ToolSettings,
        rcloneRemotes: Map<String, Map<String, String>> = emptyMap(),
        passphrase: String = "",
        selectedRemotes: Collection<String>? = null,
        includeRclone: Boolean = true,
        sourceHost: String = "android",
    ): Pair<Path, JsonObject> {
        val bundle = buildConfigBundle(
            toolSettings, rcloneRemotes, passphrase, selectedRemotes, includeRclone, sourceHost,
        )
        destPath.toAbsolutePath().parent?.let { if (!Files.isDirectory(it)) Files.createDirectories(it) }
        val tmp = destPath.resolveSibling("${destPath.fileName}.tmp")
        try {
            Files.deleteIfExists(tmp)
            if ("posix" in tmp.fileSystem.supportedFileAttributeViews()) {
                // Restrict access before any secret is written, not after.
                Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            }
            Files.write(tmp, bundleToFileText(bundle).toByteArray(Charsets.UTF_8))
            Files.move(tmp, destPath, StandardCopyOption.REPLACE_EXISTING)
        } catch (t: Throwable) {
            Files.deleteIfExists(tmp)
            throw t
        }
        return destPath to bundle
    }

    // ------------------------------------------------------------------ crypto

    internal class DerivedKeys(val encKey: ByteArray, val macKey: ByteArray)

    internal fun deriveKeys(passphrase: String, salt: ByteArray, iterations: Int): DerivedKeys {
        // PBEKeySpec takes chars; both the JDK and Android encode them as UTF-8 for this algorithm.
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_BYTES * 2 * 8)
        try {
            val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return DerivedKeys(derived.copyOfRange(0, KEY_BYTES), derived.copyOfRange(KEY_BYTES, KEY_BYTES * 2))
        } finally {
            spec.clearPassword()
        }
    }

    /** XORs [data] with `SHA-256(encKey || nonce || uint32be(counter))` blocks; its own inverse. */
    internal fun applyKeystream(data: ByteArray, encKey: ByteArray, nonce: ByteArray): ByteArray {
        val sha256 = MessageDigest.getInstance("SHA-256")
        val counterBytes = ByteBuffer.allocate(4)
        val out = ByteArray(data.size)
        var offset = 0
        var counter = 0
        while (offset < data.size) {
            sha256.update(encKey)
            sha256.update(nonce)
            counterBytes.putInt(0, counter++)
            val block = sha256.digest(counterBytes.array())
            val count = minOf(block.size, data.size - offset)
            for (i in 0 until count) {
                out[offset + i] = (data[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += count
        }
        return out
    }

    private fun computeMac(macKey: ByteArray, salt: ByteArray, nonce: ByteArray, ciphertext: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(macKey, "HmacSHA256"))
            update(MAC_CONTEXT)
            update(salt)
            update(nonce)
            doFinal(ciphertext)
        }

    internal fun encryptPayload(
        plaintext: ByteArray,
        passphrase: String,
        salt: ByteArray,
        nonce: ByteArray,
    ): JsonObject {
        val keys = deriveKeys(passphrase, salt, PBKDF2_ITERATIONS)
        val ciphertext = applyKeystream(zlibCompress(plaintext), keys.encKey, nonce)
        val mac = computeMac(keys.macKey, salt, nonce, ciphertext)
        val base64 = Base64.getEncoder()
        return buildJsonObject {
            put("format", JsonPrimitive(BUNDLE_FORMAT))
            put("version", JsonPrimitive(BUNDLE_VERSION))
            put("encrypted", JsonPrimitive(true))
            put("kdf", JsonPrimitive(KDF_NAME))
            put("iterations", JsonPrimitive(PBKDF2_ITERATIONS))
            put("salt", JsonPrimitive(base64.encodeToString(salt)))
            put("nonce", JsonPrimitive(base64.encodeToString(nonce)))
            put("mac", JsonPrimitive(base64.encodeToString(mac)))
            put("ciphertext", JsonPrimitive(base64.encodeToString(ciphertext)))
        }
    }

    private class Envelope(
        val iterations: Int,
        val salt: ByteArray,
        val nonce: ByteArray,
        val mac: ByteArray,
        val ciphertext: ByteArray,
    )

    private fun parseEnvelope(envelope: JsonObject): Envelope {
        fun bytes(key: String): ByteArray {
            val encoded = (envelope[key] as? JsonPrimitive)?.contentOrNull
                ?: throw ConfigBundleException("Malformed encrypted config bundle: missing '$key'.")
            return decodeBase64(encoded, "Malformed encrypted config bundle: '$key'")
        }

        val iterations = when (val raw = envelope["iterations"]) {
            null -> PBKDF2_ITERATIONS
            else -> (raw as? JsonPrimitive)?.intOrNull ?: 0
        }
        if (iterations !in 1..MAX_PBKDF2_ITERATIONS) {
            throw ConfigBundleException("Malformed encrypted config bundle: unsupported iteration count.")
        }
        val salt = bytes("salt")
        if (salt.isEmpty()) throw ConfigBundleException("Malformed encrypted config bundle: empty salt.")
        return Envelope(iterations, salt, bytes("nonce"), bytes("mac"), bytes("ciphertext"))
    }

    private fun decryptPayload(bundle: JsonObject, passphrase: String): ByteArray {
        val envelope = parseEnvelope(bundle)
        val keys = deriveKeys(passphrase, envelope.salt, envelope.iterations)
        val actualMac = computeMac(keys.macKey, envelope.salt, envelope.nonce, envelope.ciphertext)
        if (!MessageDigest.isEqual(envelope.mac, actualMac)) {
            throw ConfigBundleException("Wrong passphrase or corrupted config bundle.")
        }
        val compressed = applyKeystream(envelope.ciphertext, keys.encKey, envelope.nonce)
        return zlibDecompress(compressed, "Could not decompress decrypted bundle")
    }

    private fun randomBytes(count: Int): ByteArray = ByteArray(count).also { SecureRandom().nextBytes(it) }

    // ------------------------------------------------------------------ encoding helpers

    private fun compactBytes(value: JsonObject): ByteArray {
        val bytes = CompactJson.encodeToString(JsonObject.serializer(), value).toByteArray(Charsets.UTF_8)
        // Refuse to produce a bundle that our own importer would reject.
        if (bytes.size > MAX_INFLATED_BYTES) throw ConfigBundleException("Configuration is too large to export.")
        return bytes
    }

    internal fun zlibCompress(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    internal fun zlibDecompress(data: ByteArray, errorPrefix: String): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    throw ConfigBundleException("$errorPrefix: truncated or invalid data.")
                }
                if (out.size() + count > MAX_INFLATED_BYTES) {
                    throw ConfigBundleException("$errorPrefix: decompressed data is too large.")
                }
                out.write(buffer, 0, count)
            }
            return out.toByteArray()
        } catch (e: DataFormatException) {
            throw ConfigBundleException("$errorPrefix: corrupted data.", e)
        } finally {
            inflater.end()
        }
    }

    /** Accepts both Base64 alphabets, like Python's decoder. */
    private fun decodeBase64(text: String, errorPrefix: String): ByteArray = try {
        Base64.getUrlDecoder().decode(text.replace('+', '-').replace('/', '_'))
    } catch (e: IllegalArgumentException) {
        throw ConfigBundleException("$errorPrefix: invalid Base64.")
    }

    // The parser's own message quotes the input (possibly secrets), so it is dropped on purpose.
    private fun parseObject(text: String): JsonObject? = try {
        CompactJson.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    }

    private fun requireFormat(obj: JsonObject, message: String) {
        if ((obj["format"] as? JsonPrimitive)?.contentOrNull != BUNDLE_FORMAT) throw ConfigBundleException(message)
        val version = (obj["version"] as? JsonPrimitive)?.intOrNull ?: BUNDLE_VERSION
        if (version > BUNDLE_VERSION) {
            throw ConfigBundleException("This config bundle was made by a newer version of wa-backup-tool.")
        }
    }

    private fun scalarText(value: JsonElement): String = when (value) {
        is JsonPrimitive -> value.content
        else -> value.toString()
    }
}
