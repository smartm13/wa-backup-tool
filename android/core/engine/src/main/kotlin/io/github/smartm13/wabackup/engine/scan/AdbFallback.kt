package io.github.smartm13.wabackup.engine.scan

import io.github.smartm13.wabackup.engine.io.ensureDirectory
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * ADB commands for moving a staged restore into place when the app may not write there itself.
 *
 * Each command passes through two shells. The phone's shell gets paths with every special character
 * escaped by a backslash. The PC's shell gets the whole command as one single-quoted literal, in
 * which neither Bash, Zsh nor PowerShell expands anything.
 */
object AdbFallback {
    const val SCRIPT_NAME: String = "move_to_whatsapp_adb.sh"

    private val TAG_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss", Locale.ROOT)
    private val SAFE_TAG = Regex("[A-Za-z0-9_-]+")

    /** ASCII characters that may mean something to the phone's shell. */
    private val DEVICE_SPECIAL = Regex("[\\x00-\\x7F&&[^A-Za-z0-9_@%+=:,./-]]")

    /** PowerShell ends a single-quoted string at any of these, not only at the ASCII quote. */
    private val POWERSHELL_QUOTES = Regex("['\u2018\u2019\u201A\u201B]")

    /** Where the orchestrator saves the script of a staging restore: next to the staged folder. */
    fun scriptPathFor(stagingDir: Path): Path = stagingDir.toAbsolutePath().resolveSibling(SCRIPT_NAME)

    /**
     * Commands for PowerShell, Bash and Zsh. CMD is not supported: it has no literal quoting.
     *
     * Bash and PowerShell escape a quote character inside a literal differently. If a path has one,
     * both forms are written as comments, so that running or pasting the whole script does nothing
     * instead of running commands meant for the other shell.
     *
     * @param timestampTag suffix for a displaced existing folder; the current local time if empty.
     * @throws IllegalArgumentException if a path cannot be passed on safely; see [requireSafePath].
     */
    fun generateAdbMoveScript(
        stagingWhatsappDir: String,
        finalWhatsappDir: String = WhatsAppScanner.DEFAULT_WHATSAPP_DEST,
        expectedFileCount: Int = 0,
        timestampTag: String = "",
    ): String {
        requireSafePath(stagingWhatsappDir)
        requireSafePath(finalWhatsappDir)
        val tag = timestampTag.ifEmpty { TAG_FORMAT.format(LocalDateTime.now()) }
        require(SAFE_TAG.matches(tag)) { "Invalid timestamp tag" }

        val src = deviceQuote(stagingWhatsappDir)
        val dst = deviceQuote(finalWhatsappDir)
        val parent = deviceQuote(parentOf(finalWhatsappDir))
        // Outside com.whatsapp, so that uninstalling WhatsApp cannot delete it.
        val displaced = "/sdcard/Download/WhatsApp.old_$tag"

        val makeParent = "mkdir -p $parent"
        val displace = "if [ -d $dst ]; then mv $dst $displaced; fi"
        val move = "mv $src $dst"
        val inspect = "ls -la $dst && du -sh $dst && find $dst -type f | wc -l"
        val listDatabases = "ls -lh $dst/Databases/"
        val shellsAgree = listOf(makeParent, displace, move, inspect, listDatabases)
            .all { posixLiteral(it) == powerShellLiteral(it) }

        fun onHost(command: String): List<String> = if (shellsAgree) {
            listOf("adb shell ${posixLiteral(command)}")
        } else {
            listOf(
                "# Bash/Zsh:   adb shell ${posixLiteral(command)}",
                "# PowerShell: adb shell ${powerShellLiteral(command)}",
            )
        }

        val lines = mutableListOf(
            "# ============================================================================",
            "# WA Backup Tool - ADB Move Commands (Fallback when direct Android/media",
            "# write is blocked on this device).",
            "#",
            "# Run these commands from your PC terminal: PowerShell, Bash, or Zsh. Not CMD.",
            "#   1. Install WhatsApp on target phone, open ONCE to language screen, close it.",
            "#   2. Enable USB Debugging and connect target phone to PC.",
            "#   3. Run: adb devices   (confirm your phone shows as 'device')",
            "# ============================================================================",
        )
        if (!shellsAgree) {
            lines += listOf(
                "#",
                "# A folder name contains a quote character, which every shell escapes differently.",
                "# Nothing below runs by itself: copy each command for YOUR shell, without its label.",
            )
        }
        lines += listOf("", "# 1. Ensure parent directory exists:")
        lines += onHost(makeParent)
        lines += listOf("", "# 2. If a WhatsApp folder already exists at destination, move it safely out of com.whatsapp:")
        lines += onHost(displace)
        lines += listOf("", "# 3. Move the verified staged WhatsApp folder into the final destination (instant rename):")
        lines += onHost(move)
        lines += listOf("", "# 4. Verify folder structure, total size, and file count:")
        lines += onHost(inspect)
        if (expectedFileCount > 0) lines += "#    Expected file count: $expectedFileCount"
        lines += listOf("", "# 5. Verify latest Databases/msgstore*.crypt* exists:")
        lines += onHost(listDatabases)
        lines += listOf("", "# 6. Now proceed with the WhatsApp Offline Restore Checklist!")
        return lines.joinToString("\n", postfix = "\n")
    }

    fun saveAdbMoveScript(
        scriptPath: Path,
        stagingWhatsappDir: String,
        finalWhatsappDir: String = WhatsAppScanner.DEFAULT_WHATSAPP_DEST,
        expectedFileCount: Int = 0,
        timestampTag: String = "",
    ): Path {
        val script = generateAdbMoveScript(stagingWhatsappDir, finalWhatsappDir, expectedFileCount, timestampTag)
        scriptPath.toAbsolutePath().parent?.let(::ensureDirectory)
        return Files.write(scriptPath, script.toByteArray(Charsets.UTF_8))
    }

    /**
     * Rejects what no quoting can carry safely: control characters and line separators, which could
     * end a command or a comment, and double quotes or a trailing backslash, which Windows PowerShell
     * 5.1 corrupts when it starts a program. Android's shared storage allows none of them in names.
     *
     * @throws IllegalArgumentException without quoting the path, which may be hostile.
     */
    internal fun requireSafePath(path: String) {
        require(path.isNotEmpty()) { "The folder path is empty" }
        require(path.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
            "The folder path contains control characters"
        }
        require('"' !in path && !path.endsWith('\\')) { "The folder path contains characters that ADB commands cannot carry" }
        require(!path.startsWith('-')) { "The folder path looks like a command option" }
    }

    /** Escapes for the phone's shell. Backslashes keep most commands free of quote characters. */
    internal fun deviceQuote(path: String): String = DEVICE_SPECIAL.replace(path) { "\\" + it.value }

    /** One literal argument for Bash and Zsh. */
    internal fun posixLiteral(text: String): String = "'" + text.replace("'", "'\\''") + "'"

    /** One literal argument for PowerShell. */
    internal fun powerShellLiteral(text: String): String =
        "'" + POWERSHELL_QUOTES.replace(text) { it.value + it.value } + "'"

    private fun parentOf(path: String): String {
        val normalized = path.replace('\\', '/').trimEnd('/')
        return when (val slash = normalized.lastIndexOf('/')) {
            -1 -> if (normalized.isEmpty()) "/" else "."
            0 -> "/"
            else -> normalized.substring(0, slash)
        }
    }
}
