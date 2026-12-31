package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.scan.AdbFallback
import io.github.smartm13.wabackup.engine.scan.WhatsAppScanner
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AdbFallbackTest {
    @TempDir
    lateinit var dir: Path

    private val isWindows = System.getProperty("os.name").startsWith("Windows")
    private val dest = WhatsAppScanner.DEFAULT_WHATSAPP_BUSINESS_DEST

    /** Each would run a command, or break the quoting, if any shell on the way expanded it. */
    private val hostilePaths = listOf(
        "/sdcard/WA Staging/WhatsApp",
        "/sdcard/\$(echo pwned)/`echo pwned`/\${HOME}/\$env:PATH/%PATH%",
        "/sdcard/a; echo pwned && echo pwned | echo pwned & (x) {y} [z] * ? ~ ! # <b> \\ end",
        "/sdcard/it's here",
        "/sdcard/'; echo pwned; '\$(echo pwned)",
        // PowerShell accepts all of these as single quotes.
        "/sdcard/\u2019; echo pwned; \u2018\u201A\u201B \$(echo pwned)",
        "/sdcard/\u092B\u093C\u094B\u0928 \uD83D\uDE00",
    )

    private fun script(staging: String, final: String = dest) =
        AdbFallback.generateAdbMoveScript(staging, final, 12, "20270101_000000")

    /** The command under heading 3, for the shell that [label] names if the script distinguishes them. */
    private fun moveCommand(script: String, label: String): String {
        val candidates = script.lines().dropWhile { !it.startsWith("# 3.") }.drop(1).takeWhile { it.isNotEmpty() }
        return candidates.singleOrNull() ?: candidates.single { it.startsWith("# $label:") }.substringAfter(':').trim()
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue(), output)
        return output
    }

    @Test
    fun `a usual script has one literal command per step`() {
        val script = script("/sdcard/Download/WA Staging/WhatsApp", WhatsAppScanner.DEFAULT_WHATSAPP_DEST)
        assertEquals(
            listOf(
                "adb shell 'mkdir -p /sdcard/Android/media/com.whatsapp'",
                "adb shell 'if [ -d /sdcard/Android/media/com.whatsapp/WhatsApp ]; then mv /sdcard/Android/media/com.whatsapp/WhatsApp " +
                    "/sdcard/Download/WhatsApp.old_20270101_000000; fi'",
                "adb shell 'mv /sdcard/Download/WA\\ Staging/WhatsApp /sdcard/Android/media/com.whatsapp/WhatsApp'",
                "adb shell 'ls -la /sdcard/Android/media/com.whatsapp/WhatsApp && du -sh /sdcard/Android/media/com.whatsapp/WhatsApp " +
                    "&& find /sdcard/Android/media/com.whatsapp/WhatsApp -type f | wc -l'",
                "adb shell 'ls -lh /sdcard/Android/media/com.whatsapp/WhatsApp/Databases/'",
            ),
            script.lines().filter { it.isNotEmpty() && !it.startsWith("#") },
        )
        assertTrue("#    Expected file count: 12" in script)

        val saved = readFile(AdbFallback.saveAdbMoveScript(dir.resolve("new/move.sh"), "/a", "/b"))
        assertFalse("\r" in saved || "adb shell \"" in saved)
    }

    @Test
    fun `quote characters are escaped for each shell and nothing runs unasked`() {
        for (path in hostilePaths) {
            val script = script(path)
            assertFalse("adb shell \"" in script, path)
            if (path.none { it in "'\u2018\u2019\u201A\u201B" }) continue
            assertTrue(script.lines().all { it.isEmpty() || it.startsWith("#") }, "only comments, or the wrong shell could run it: $path")
            assertTrue("# Bash/Zsh:   adb shell '" in script && "# PowerShell: adb shell '" in script, path)
        }
        assertEquals("'it'\\''s'", AdbFallback.posixLiteral("it's"))
        assertEquals("'it''s'", AdbFallback.powerShellLiteral("it's"))
        assertEquals("'\u2019\u2019\u2018\u2018'", AdbFallback.powerShellLiteral("\u2019\u2018"))
    }

    @Test
    fun `Bash passes hostile paths to mv unchanged`() {
        val bash = if (isWindows) "C:\\Program Files\\Git\\bin\\bash.exe" else "bash"
        assumeTrue(!isWindows || File(bash).exists(), "Git Bash not found")
        val lines = mutableListOf("adb() { bash -c \"mv() { printf '%s\\n' \\\"\\\$@\\\"; }; \$2\"; }")
        hostilePaths.mapTo(lines) { moveCommand(script(it), "Bash/Zsh") }
        val file = Files.write(dir.resolve("run.sh"), lines.joinToString("\n", postfix = "\n").toByteArray())

        assertEquals(hostilePaths.flatMap { listOf(it, dest) }, run(bash, file.toString().replace('\\', '/')).trimEnd().lines())
    }

    @Test
    fun `PowerShell passes hostile paths to adb unchanged`() {
        assumeTrue(isWindows, "needs Windows PowerShell")
        val lines = mutableListOf(
            "[Console]::OutputEncoding = [Text.UTF8Encoding]::new(\$false)",
            "function adb { [Console]::Out.WriteLine(\$args[1]) }",
        )
        hostilePaths.mapTo(lines) { moveCommand(script(it), "PowerShell") }
        // Windows PowerShell reads a file as UTF-8 only with a byte order mark.
        val file = Files.write(dir.resolve("run.ps1"), ("\uFEFF" + lines.joinToString("\r\n")).toByteArray())

        val output = run("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", file.toString())
        val expected = hostilePaths.map { "mv ${AdbFallback.deviceQuote(it)} ${AdbFallback.deviceQuote(dest)}" }
        assertEquals(expected, output.trimEnd().lines().map { it.trimEnd('\r') })
    }

    @Test
    fun `paths that no quoting can carry are rejected without echoing them`() {
        for (bad in listOf("", "/a\nreboot", "/a\rb", "/a\u0000", "/a\u001B[2J", "/a\u0085b", "/a\u2028b", "/a\"b", "/a\\", "-rf")) {
            for ((staging, final) in listOf(bad to "/ok", "/ok" to bad)) {
                val error = assertThrows(IllegalArgumentException::class.java) { script(staging, final) }
                assertFalse("reboot" in error.message.orEmpty())
            }
        }
        assertThrows(IllegalArgumentException::class.java) { AdbFallback.generateAdbMoveScript("/a", "/b", 0, "x; reboot") }
        assertThrows(IllegalArgumentException::class.java) { AdbFallback.saveAdbMoveScript(dir.resolve("s/x.sh"), "/a\n", "/b") }
        assertFalse(Files.exists(dir.resolve("s")))
    }
}
