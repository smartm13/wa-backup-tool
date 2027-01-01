package io.github.smartm13.wabackup.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import io.github.smartm13.wabackup.app.BuildConfig
import io.github.smartm13.wabackup.engine.update.GitHubReleaseChecker
import io.github.smartm13.wabackup.engine.update.ReleaseUpdateInfo
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface UpdateStatus {
    /** Not checked yet, or a check that nobody asked for has failed. */
    data object Idle : UpdateStatus

    data object Checking : UpdateStatus

    data object UpToDate : UpdateStatus

    /** [downloadError] tells why the last download of this release failed; it can be tried again. */
    data class Available(val info: ReleaseUpdateInfo, val downloadError: String? = null) : UpdateStatus

    data class Downloading(val info: ReleaseUpdateInfo, val downloadedBytes: Long, val totalBytes: Long) : UpdateStatus

    /** The APK at [apkPath] is complete and was verified. */
    data class ReadyToInstall(val info: ReleaseUpdateInfo, val apkPath: Path) : UpdateStatus

    /** A check that the user asked for has failed. */
    data class Failed(val message: String) : UpdateStatus
}

/** The release that [this] is about, if there is one to install. */
val UpdateStatus.release: ReleaseUpdateInfo?
    get() = when (this) {
        is UpdateStatus.Available -> info
        is UpdateStatus.Downloading -> info
        is UpdateStatus.ReadyToInstall -> info
        UpdateStatus.Idle, UpdateStatus.Checking, UpdateStatus.UpToDate, is UpdateStatus.Failed -> null
    }

/** Finds and downloads new versions of this app. Android's own installer does the rest. Call it on the main thread. */
class AppUpdater(
    private val context: Context,
    private val scope: CoroutineScope,
    private val checker: GitHubReleaseChecker = GitHubReleaseChecker(),
) {
    private val _status = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    val status: StateFlow<UpdateStatus> = _status.asStateFlow()

    private val isBusy: Boolean
        get() = _status.value.let { it is UpdateStatus.Checking || it is UpdateStatus.Downloading }

    /** For app start: being offline is not worth a message. */
    fun checkSilently() = check { UpdateStatus.Idle }

    fun checkNow() = check { UpdateStatus.Failed(it.message ?: "GitHub could not be reached.") }

    private fun check(onFailure: (IOException) -> UpdateStatus) {
        if (isBusy) return
        _status.value = UpdateStatus.Checking
        scope.launch(Dispatchers.IO) {
            _status.value = try {
                val release = checker.checkLatestReleaseOrThrow(BuildConfig.VERSION_NAME)
                if (release == null) {
                    deleteDownloads() // Usually the APK this version was installed from.
                    UpdateStatus.UpToDate
                } else {
                    // Android may stop the app when the user allows it to install apps, so look for an earlier download.
                    val apk = apkFile(release)
                    val downloaded = apk.isFile && apk.length() == release.apkSizeBytes
                    if (downloaded) UpdateStatus.ReadyToInstall(release, apk.toPath()) else UpdateStatus.Available(release)
                }
            } catch (e: IOException) {
                onFailure(e)
            }
        }
    }

    /** Downloads the available release. It only becomes [UpdateStatus.ReadyToInstall] if its checksum matches. */
    fun downloadUpdate() {
        val release = (_status.value as? UpdateStatus.Available)?.info ?: return
        _status.value = UpdateStatus.Downloading(release, 0, release.apkSizeBytes)
        scope.launch(Dispatchers.IO) {
            _status.value = try {
                deleteDownloads()
                val apk = checker.downloadAndVerifyApk(release, apkFile(release).toPath()) { downloaded, total ->
                    _status.value = UpdateStatus.Downloading(release, downloaded, total)
                }
                UpdateStatus.ReadyToInstall(release, apk)
            } catch (e: IOException) {
                UpdateStatus.Available(release, downloadError = e.message ?: "The connection was lost.")
            }
        }
    }

    private fun apkFile(release: ReleaseUpdateInfo) = File(updatesDir(), release.apkAssetName)

    /** Shared with the installer through `res/xml/file_paths.xml`. */
    private fun updatesDir() = File(context.cacheDir, "updates")

    private fun deleteDownloads() {
        updatesDir().listFiles()?.forEach { it.delete() }
    }

    companion object {
        const val RELEASES_URL: String = "https://github.com/smartm13/wa-backup-tool/releases"

        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        fun buildInstallIntent(context: Context, apkFile: File): Intent {
            val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", apkFile)
            return Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME_TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun canRequestPackageInstalls(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

        /** This app's "Install unknown apps" switch. */
        fun unknownSourcesSettingsIntent(context: Context): Intent =
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))
    }
}
