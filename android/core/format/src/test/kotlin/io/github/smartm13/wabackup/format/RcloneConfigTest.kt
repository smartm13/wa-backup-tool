package io.github.smartm13.wabackup.format

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RcloneConfigTest {
    private val token =
        """{"access_token":"ya29.SECRET%2F=","token_type":"Bearer","refresh_token":"1//0gSECRET","expiry":"2026-12-31T21:15:00.123456789+05:30"}"""

    @Test
    fun `parses comments, percent signs, JSON tokens and repeated sections in order`() {
        val text = "# comment\r\n; comment\r\norphan = ignored\r\n[ zeta ]\r\ntype = drive\r\n" +
            "client_id = 100%20%(x)s = y\r\ntoken = $token\r\nempty =\r\nno separator\r\n\r\n" +
            "[alpha]\ntype=local\n[]\nstill = alpha\n[zeta]\nscope = drive.file"
        val parsed = RcloneConfig.parseRcloneConf(text)

        assertEquals(listOf("zeta", "alpha"), parsed.keys.toList())
        assertEquals(
            listOf("type" to "drive", "client_id" to "100%20%(x)s = y", "token" to token, "empty" to "", "scope" to "drive.file"),
            parsed.getValue("zeta").toList(),
        )
        assertEquals(mapOf("type" to "local", "still" to "alpha"), parsed["alpha"])
    }

    @Test
    fun `formats and reparses losslessly`() {
        val remotes = linkedMapOf(
            "b" to linkedMapOf("type" to "drive", "token" to token),
            "a" to linkedMapOf("type" to "local"),
        )
        val text = RcloneConfig.formatRcloneConf(remotes)
        assertEquals("[b]\ntype = drive\ntoken = $token\n\n[a]\ntype = local\n", text)
        assertEquals(remotes, RcloneConfig.parseRcloneConf(text))
        assertEquals("", RcloneConfig.formatRcloneConf(emptyMap()))
    }

    @Test
    fun `DriveCredentials keeps unknown keys and token fields`() {
        val section = linkedMapOf(
            "type" to "drive",
            "client_id" to "id%",
            "client_secret" to "secret",
            "scope" to "drive.file",
            "token" to token.dropLast(1) + ""","expires_in":3599}""",
            "root_folder_id" to "root",
            "team_drive" to "team",
            "chunk_size" to "64M",
            "acknowledge_abuse" to "true",
        )
        val credentials = DriveCredentials.fromRcloneSection("gdrive", section)

        assertEquals("ya29.SECRET%2F=", credentials.accessToken)
        assertEquals("1//0gSECRET", credentials.refreshToken)
        assertEquals("2026-12-31T21:15:00.123456789+05:30", credentials.expiryIso)
        assertEquals(mapOf("chunk_size" to "64M", "acknowledge_abuse" to "true"), credentials.extraKeys)
        assertEquals(section, credentials.toRcloneSection())
        assertEquals(credentials, DriveCredentials.fromRcloneSection("gdrive", credentials.toRcloneSection()))
        assertFalse("SECRET" in credentials.toString())
    }

    @Test
    fun `DriveCredentials without a token omits it`() {
        val section = mapOf("type" to "drive", "service_account_file" to "/sa.json")
        assertEquals(section, DriveCredentials.fromRcloneSection("sa", section).toRcloneSection())
    }

    @Test
    fun `DriveCredentials rejects other remotes and malformed tokens without leaking them`() {
        assertThrows(IllegalArgumentException::class.java) {
            DriveCredentials.fromRcloneSection("sd", mapOf("type" to "local"))
        }
        val error = assertThrows(IllegalArgumentException::class.java) {
            DriveCredentials.fromRcloneSection("g", mapOf("type" to "drive", "token" to """{"access_token":"SECRET" oops"""))
        }
        assertFalse("SECRET" in error.stackTraceToString())
    }
}
