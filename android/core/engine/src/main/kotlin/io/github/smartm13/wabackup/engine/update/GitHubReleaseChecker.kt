package io.github.smartm13.wabackup.engine.update

import io.github.smartm13.wabackup.engine.io.deleteQuietly
import io.github.smartm13.wabackup.engine.io.ensureDirectory
import io.github.smartm13.wabackup.engine.io.moveReplacing
import io.github.smartm13.wabackup.engine.io.toHexString
import io.github.smartm13.wabackup.engine.oauth.executeCancellable
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** A published release that is newer than the installed app and has an APK to install. */
data class ReleaseUpdateInfo(
    /** As tagged, e.g. `v0.2.0`. */
    val tagName: String,
    /** [tagName] without the leading `v`. */
    val versionName: String,
    val releaseName: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkAssetName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    /** `null` if the release has no checksum file, in which case the APK cannot be verified. */
    val checksumUrl: String?,
)

/**
 * Compares two versions such as `0.1.0` and `v0.2.0-rc.1`. A pre-release comes before its release, and
 * build metadata (`+…`) is ignored. Missing or unreadable numbers count as 0.
 *
 * @return negative if [candidate] is newer than [current], 0 if they are equal, positive if it is older.
 */
fun compareSemver(current: String, candidate: String): Int = SemVer.parse(current).compareTo(SemVer.parse(candidate))

fun isNewerVersion(current: String, candidate: String): Boolean = compareSemver(current, candidate) < 0

/** Finds new versions on GitHub Releases and downloads their APK. Installing it is up to the app. */
class GitHubReleaseChecker(
    apiBaseUrl: String = "https://api.github.com",
) {
    private val latestReleaseUrl = "${apiBaseUrl.trimEnd('/')}/repos/$REPOSITORY/releases/latest"

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followSslRedirects(false) // Asset downloads redirect, but never from https to http.
        .build()

    /** Like [checkLatestReleaseOrThrow], but a failed check also returns `null`. For checks nobody asked for. */
    suspend fun checkLatestRelease(currentVersion: String): ReleaseUpdateInfo? = try {
        checkLatestReleaseOrThrow(currentVersion)
    } catch (_: IOException) {
        null
    }

    /**
     * @return the latest release if it is newer than [currentVersion] and has an APK; `null` if the app is
     *   up to date or nothing has been released yet.
     * @throws IOException if GitHub cannot be reached or gives an unexpected answer.
     */
    suspend fun checkLatestReleaseOrThrow(currentVersion: String): ReleaseUpdateInfo? {
        val request = Request.Builder()
            .url(latestReleaseUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        val body = http.executeCancellable(request) { response ->
            when {
                response.code == 404 -> null // No release has been published yet.
                !response.isSuccessful -> throw checkFailed(response)
                else -> response.readTextLimited(MAX_RELEASE_JSON_BYTES)
            }
        } ?: return null
        val release = try {
            RELEASE_JSON.decodeFromString<ReleaseDto>(body)
        } catch (e: SerializationException) {
            throw IOException("GitHub sent an unexpected answer", e)
        }
        return release.takeUnless { it.draft || it.prerelease }
            ?.takeIf { isNewerVersion(currentVersion, it.tagName) }
            ?.toUpdateInfo()
    }

    /**
     * Downloads the APK of [release] next to [destFile] and moves it there only once it is complete and, if
     * the release has checksums, its SHA-256 matches. On any failure the partial file is deleted.
     *
     * @param onProgress called on an I/O thread after every chunk, so it must be fast.
     * @throws IOException if the download fails or the file is not the one that was published.
     */
    suspend fun downloadAndVerifyApk(
        release: ReleaseUpdateInfo,
        destFile: Path,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Path {
        // First, so that a release that cannot be verified costs no download.
        val expectedSha256 = release.checksumUrl?.let { fetchExpectedSha256(it, release.apkAssetName) }

        val partFile = destFile.resolveSibling("${destFile.fileName}.part")
        destFile.toAbsolutePath().parent?.let(::ensureDirectory)
        try {
            val actualSha256 = http.executeCancellable(downloadRequest(release.apkDownloadUrl)) { response ->
                if (!response.isSuccessful) throw IOException("The APK could not be downloaded (HTTP ${response.code})")
                response.saveTo(partFile, release.apkSizeBytes, onProgress)
            }
            if (expectedSha256 != null && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
                throw IOException("APK SHA-256 checksum mismatch")
            }
            moveReplacing(partFile, destFile)
        } catch (t: Throwable) {
            deleteQuietly(partFile)
            throw t
        }
        return destFile
    }

    private suspend fun fetchExpectedSha256(checksumUrl: String, apkAssetName: String): String {
        val text = http.executeCancellable(downloadRequest(checksumUrl)) { response ->
            if (!response.isSuccessful) throw IOException("The checksum file could not be downloaded (HTTP ${response.code})")
            response.readTextLimited(MAX_CHECKSUM_FILE_BYTES)
        }
        return parseSha256(text, apkAssetName) ?: throw IOException("The checksum file has no SHA-256 for $apkAssetName")
    }

    private fun downloadRequest(url: String): Request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()

    private fun checkFailed(response: Response): IOException {
        val rateLimited = response.code == 429 || (response.code == 403 && response.header("X-RateLimit-Remaining") == "0")
        return IOException(
            if (rateLimited) "GitHub limits how often this network can check. Try again later." else "GitHub answered with HTTP ${response.code}",
        )
    }

    private companion object {
        const val REPOSITORY = "smartm13/wa-backup-tool"
        const val USER_AGENT = "wa-backup-tool-android"
        const val MAX_RELEASE_JSON_BYTES = 4L * 1024 * 1024
        const val MAX_CHECKSUM_FILE_BYTES = 1024L * 1024

        val RELEASE_JSON = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true // GitHub sends null for an empty name or body.
        }
    }
}

private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024

/** Streams the body to [file] and returns its SHA-256. */
private fun Response.saveTo(file: Path, expectedBytes: Long, onProgress: (Long, Long) -> Unit): String {
    val source = body ?: throw IOException("The download is empty")
    val totalBytes = source.contentLength().takeIf { it > 0 } ?: expectedBytes
    val digest = MessageDigest.getInstance("SHA-256")
    var downloadedBytes = 0L
    FileOutputStream(file.toFile()).use { out ->
        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
        val input = source.byteStream()
        onProgress(0, totalBytes)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            downloadedBytes += read
            onProgress(downloadedBytes, totalBytes)
        }
        out.fd.sync()
    }
    return digest.digest().toHexString()
}

private fun Response.readTextLimited(maxBytes: Long): String {
    val source = body?.source() ?: return ""
    if (source.request(maxBytes + 1)) throw IOException("The answer from GitHub is too large")
    return source.buffer.readUtf8()
}

private val SHA256_HEX = Regex("[0-9a-fA-F]{64}")
private val WHITESPACE = Regex("\\s+")

/**
 * Reads `sha256sum` output (`<hex>  <file>`, or `<hex> *<file>` for binary mode). A file that consists of one
 * bare hash applies to whatever it was published with.
 */
internal fun parseSha256(text: String, fileName: String): String? {
    val lines = text.removePrefix("\uFEFF").lines().map { it.trim() }.filter { it.isNotEmpty() }
    for (line in lines) {
        val parts = line.split(WHITESPACE, limit = 2)
        if (parts.size < 2 || !SHA256_HEX.matches(parts[0])) continue
        if (parts[1].removePrefix("*").substringAfterLast('/') == fileName) return parts[0]
    }
    return lines.singleOrNull()?.takeIf { SHA256_HEX.matches(it) }
}

private class SemVer(private val numbers: List<Int>, private val preRelease: List<String>) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        for (i in 0 until NUMBER_COUNT) {
            val order = numbers[i].compareTo(other.numbers[i])
            if (order != 0) return order
        }
        if (preRelease.isEmpty() || other.preRelease.isEmpty()) {
            return preRelease.isEmpty().compareTo(other.preRelease.isEmpty())
        }
        for ((mine, theirs) in preRelease.zip(other.preRelease)) {
            val order = compareIdentifiers(mine, theirs)
            if (order != 0) return order
        }
        return preRelease.size.compareTo(other.preRelease.size)
    }

    /** Numbers compare by value and come before words. */
    private fun compareIdentifiers(a: String, b: String): Int {
        val numberA = a.toLongOrNull()
        val numberB = b.toLongOrNull()
        return when {
            numberA != null && numberB != null -> numberA.compareTo(numberB)
            numberA != null -> -1
            numberB != null -> 1
            else -> a.compareTo(b)
        }
    }

    companion object {
        private const val NUMBER_COUNT = 3

        fun parse(version: String): SemVer {
            val plain = version.trim().removePrefix("v").removePrefix("V").substringBefore('+')
            val numbers = plain.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val preRelease = plain.substringAfter('-', "")
            return SemVer(
                numbers = List(NUMBER_COUNT) { numbers.getOrElse(it) { 0 } },
                preRelease = if (preRelease.isEmpty()) emptyList() else preRelease.split('.'),
            )
        }
    }
}

@Serializable
private class ReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    @SerialName("name") val name: String = "",
    @SerialName("body") val body: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    @SerialName("draft") val draft: Boolean = false,
    @SerialName("prerelease") val prerelease: Boolean = false,
    @SerialName("assets") val assets: List<AssetDto> = emptyList(),
) {
    /** `null` if there is no APK, for example while the release is still being uploaded. */
    fun toUpdateInfo(): ReleaseUpdateInfo? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) && it.downloadUrl.isNotEmpty() }
        val apk = apks.firstOrNull { "android" in it.name.lowercase() }
            ?: apks.firstOrNull { it.name.startsWith("wa-backup", ignoreCase = true) }
            ?: apks.firstOrNull()
            ?: return null
        val checksums = assets.firstOrNull { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }
            ?: assets.firstOrNull { it.name.equals("${apk.name}.sha256", ignoreCase = true) }
            ?: assets.firstOrNull { it.name.endsWith(".sha256", ignoreCase = true) }
        return ReleaseUpdateInfo(
            tagName = tagName,
            versionName = tagName.removePrefix("v").removePrefix("V"),
            releaseName = name.ifBlank { tagName },
            releaseNotes = body.trim(),
            htmlUrl = htmlUrl,
            apkAssetName = apk.name,
            apkDownloadUrl = apk.downloadUrl,
            apkSizeBytes = apk.size,
            checksumUrl = checksums?.downloadUrl?.takeIf { it.isNotEmpty() },
        )
    }
}

@Serializable
private class AssetDto(
    @SerialName("name") val name: String = "",
    @SerialName("size") val size: Long = 0,
    @SerialName("browser_download_url") val downloadUrl: String = "",
)
