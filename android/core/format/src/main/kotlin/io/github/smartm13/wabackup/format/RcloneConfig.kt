package io.github.smartm13.wabackup.format

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Line-based `rclone.conf` reader/writer. Values are kept verbatim: no `%` interpolation. */
object RcloneConfig {
    // The same line boundaries as Python's str.splitlines().
    private val LINE_BREAK = Regex("\r\n|[\n\r\u000B\u000C\u001C\u001D\u001E\u0085\u2028\u2029]")

    /** Parses `{remote name -> {key -> value}}`, keeping file order. */
    fun parseRcloneConf(text: String): LinkedHashMap<String, LinkedHashMap<String, String>> {
        val remotes = LinkedHashMap<String, LinkedHashMap<String, String>>()
        var current: LinkedHashMap<String, String>? = null
        for (rawLine in text.split(LINE_BREAK)) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                val name = line.substring(1, line.length - 1).trim()
                if (name.isNotEmpty()) current = remotes.getOrPut(name) { LinkedHashMap() }
                continue
            }
            val separator = line.indexOf('=')
            if (separator >= 0) {
                current?.put(line.substring(0, separator).trim(), line.substring(separator + 1).trim())
            }
        }
        return remotes
    }

    fun formatRcloneConf(remotes: Map<String, Map<String, String>>): String {
        if (remotes.isEmpty()) return ""
        return remotes.entries.joinToString(separator = "\n\n", postfix = "\n") { (name, values) ->
            (listOf("[$name]") + values.map { (key, value) -> "$key = $value" }).joinToString("\n")
        }
    }
}

/**
 * Typed view of an rclone `type = drive` remote.
 *
 * Unrecognised section keys are kept in [extraKeys] and unrecognised fields inside the `token` JSON
 * in [extraTokenFields], so importing and re-exporting never drops settings. Recognised keys with an
 * empty value are omitted on output; rclone treats the two the same.
 */
data class DriveCredentials(
    val remoteName: String,
    val clientId: String = "",
    val clientSecret: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val tokenType: String = "Bearer",
    /** RFC 3339 expiry exactly as rclone stores it. */
    val expiryIso: String = "",
    val scope: String = "",
    val rootFolderId: String = "",
    val teamDrive: String = "",
    val extraKeys: Map<String, String> = emptyMap(),
    val extraTokenFields: Map<String, JsonElement> = emptyMap(),
) {
    fun toRcloneSection(): LinkedHashMap<String, String> {
        val section = LinkedHashMap<String, String>()
        fun putIfSet(key: String, value: String) {
            if (value.isNotEmpty()) section[key] = value
        }
        section[KEY_TYPE] = DRIVE_TYPE
        putIfSet(KEY_CLIENT_ID, clientId)
        putIfSet(KEY_CLIENT_SECRET, clientSecret)
        putIfSet(KEY_SCOPE, scope)
        if (accessToken.isNotEmpty() || refreshToken.isNotEmpty()) section[KEY_TOKEN] = tokenJson()
        putIfSet(KEY_ROOT_FOLDER_ID, rootFolderId)
        putIfSet(KEY_TEAM_DRIVE, teamDrive)
        for ((key, value) in extraKeys) if (key !in KNOWN_KEYS) section[key] = value
        return section
    }

    private fun tokenJson(): String {
        val token = buildJsonObject {
            put(TOKEN_ACCESS, JsonPrimitive(accessToken))
            put(TOKEN_TYPE, JsonPrimitive(tokenType))
            put(TOKEN_REFRESH, JsonPrimitive(refreshToken))
            // Go cannot parse an empty string as a time, so leave the field out instead.
            if (expiryIso.isNotEmpty()) put(TOKEN_EXPIRY, JsonPrimitive(expiryIso))
            for ((key, value) in extraTokenFields) if (key !in KNOWN_TOKEN_FIELDS) put(key, value)
        }
        return CompactJson.encodeToString(JsonObject.serializer(), token)
    }

    /** Redacted: credentials must never reach logs through string interpolation. */
    override fun toString(): String =
        "DriveCredentials(remoteName=$remoteName, scope=$scope, expiryIso=$expiryIso, " +
            "hasRefreshToken=${refreshToken.isNotEmpty()}, secrets=<redacted>)"

    companion object {
        const val DRIVE_TYPE: String = "drive"

        private const val KEY_TYPE = "type"
        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_CLIENT_SECRET = "client_secret"
        private const val KEY_SCOPE = "scope"
        private const val KEY_TOKEN = "token"
        private const val KEY_ROOT_FOLDER_ID = "root_folder_id"
        private const val KEY_TEAM_DRIVE = "team_drive"
        private val KNOWN_KEYS = setOf(
            KEY_TYPE, KEY_CLIENT_ID, KEY_CLIENT_SECRET, KEY_SCOPE, KEY_TOKEN, KEY_ROOT_FOLDER_ID, KEY_TEAM_DRIVE,
        )

        private const val TOKEN_ACCESS = "access_token"
        private const val TOKEN_TYPE = "token_type"
        private const val TOKEN_REFRESH = "refresh_token"
        private const val TOKEN_EXPIRY = "expiry"
        private val KNOWN_TOKEN_FIELDS = setOf(TOKEN_ACCESS, TOKEN_TYPE, TOKEN_REFRESH, TOKEN_EXPIRY)

        /** @throws IllegalArgumentException if this is not a Drive remote or its token is malformed. */
        fun fromRcloneSection(remoteName: String, section: Map<String, String>): DriveCredentials {
            val type = section[KEY_TYPE].orEmpty()
            require(type == DRIVE_TYPE) { "Remote '$remoteName' has type '$type', expected '$DRIVE_TYPE'" }
            val token = parseToken(remoteName, section[KEY_TOKEN].orEmpty())
            fun tokenField(name: String): String =
                (token[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content.orEmpty()

            return DriveCredentials(
                remoteName = remoteName,
                clientId = section[KEY_CLIENT_ID].orEmpty(),
                clientSecret = section[KEY_CLIENT_SECRET].orEmpty(),
                accessToken = tokenField(TOKEN_ACCESS),
                refreshToken = tokenField(TOKEN_REFRESH),
                tokenType = tokenField(TOKEN_TYPE).ifEmpty { "Bearer" },
                expiryIso = tokenField(TOKEN_EXPIRY),
                scope = section[KEY_SCOPE].orEmpty(),
                rootFolderId = section[KEY_ROOT_FOLDER_ID].orEmpty(),
                teamDrive = section[KEY_TEAM_DRIVE].orEmpty(),
                extraKeys = section.filterKeys { it !in KNOWN_KEYS },
                extraTokenFields = token.filterKeys { it !in KNOWN_TOKEN_FIELDS },
            )
        }

        private fun parseToken(remoteName: String, raw: String): Map<String, JsonElement> {
            if (raw.isEmpty()) return emptyMap()
            val parsed = try {
                CompactJson.parseToJsonElement(raw)
            } catch (_: SerializationException) {
                null // The parser's message quotes its input, which here is a secret.
            }
            return parsed as? JsonObject
                ?: throw IllegalArgumentException("Remote '$remoteName' has a malformed token")
        }
    }
}
