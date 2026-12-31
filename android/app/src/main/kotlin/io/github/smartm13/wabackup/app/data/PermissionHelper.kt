package io.github.smartm13.wabackup.app.data

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import io.github.smartm13.wabackup.format.DEFAULT_WHATSAPP_VARIANT

const val WHATSAPP_BUSINESS_PACKAGE: String = "com.whatsapp.w4b"

/** The installed package for a backup's variant, which the CLI may write as `com.whatsapp (legacy)`. */
fun whatsAppPackageFor(variant: String): String =
    if ("w4b" in variant.lowercase()) WHATSAPP_BUSINESS_PACKAGE else DEFAULT_WHATSAPP_VARIANT

data class StorageVolumeInfo(val label: String, val path: String)

class PermissionHelper(private val context: Context) {

    fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()

    fun needsNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    fun isInstalled(packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** Opens this app's own switch, or the list of apps on devices without the direct page. */
    fun openAllFilesAccessSettings(): Boolean =
        launch(allFilesAccessIntent()) || launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))

    fun openAirplaneModeSettings(): Boolean =
        launch(airplaneModeIntent()) || launch(Intent(Settings.ACTION_WIRELESS_SETTINGS))

    fun openWhatsAppAppInfo(packageName: String): Boolean = launch(appInfoIntent(packageName))

    fun allFilesAccessIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri(context.packageName))

    fun airplaneModeIntent(): Intent = Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)

    fun appInfoIntent(packageName: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(packageName))

    /** Mounted volumes: internal storage as `/sdcard` (the CLI's spelling), then microSD and USB. */
    fun storageVolumes(): List<StorageVolumeInfo> =
        checkNotNull(context.getSystemService(StorageManager::class.java)).storageVolumes.mapNotNull { volume ->
            val directory = volume.directory ?: return@mapNotNull null
            StorageVolumeInfo(
                label = volume.getDescription(context),
                path = if (volume.isPrimary) PRIMARY_STORAGE else directory.path,
            )
        }

    private fun packageUri(packageName: String): Uri = Uri.fromParts("package", packageName, null)

    private fun launch(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    companion object {
        const val PRIMARY_STORAGE: String = "/sdcard"
    }
}
