package io.github.smartm13.wabackup.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.github.smartm13.wabackup.app.MainActivity
import io.github.smartm13.wabackup.app.R
import io.github.smartm13.wabackup.app.ui.formatBytePair
import io.github.smartm13.wabackup.app.ui.formatEta
import io.github.smartm13.wabackup.app.ui.formatSpeed
import io.github.smartm13.wabackup.app.ui.label
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.OrchestratorSnapshot

internal class TransferNotifications(private val context: Context) {
    private val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))

    init {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    CHANNEL_TRANSFERS,
                    context.getString(R.string.channel_transfers),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.channel_transfers_description)
                    setShowBadge(false)
                },
                NotificationChannel(
                    CHANNEL_RESULTS,
                    context.getString(R.string.channel_results),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = context.getString(R.string.channel_results_description) },
            ),
        )
    }

    fun ongoing(snapshot: OrchestratorSnapshot?, jobId: String?, pausing: Boolean): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_TRANSFERS)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setColor(context.getColor(R.color.brand_teal))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openJob(snapshot?.activeJobId ?: jobId, REQUEST_OPEN_ACTIVE))
        if (snapshot == null || !snapshot.isRunning) {
            return builder
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(context.getString(R.string.notification_preparing))
                .setProgress(0, 0, true)
                .build()
        }

        val operation = if (snapshot.jobType == JobType.DOWNLOAD) "Restore" else "Backup"
        val rate = listOfNotNull(
            formatSpeed(snapshot.speedBps),
            snapshot.etaSeconds?.let { "${formatEta(it)} left" },
        ).joinToString(" · ")
        val progress = "${formatBytePair(snapshot.completedBytes, snapshot.totalBytes)} · " +
            "${snapshot.completedShards} / ${snapshot.totalShards} shards verified"
        builder
            .setContentTitle("$operation · ${if (pausing) "Pausing…" else snapshot.phase.label}")
            .setContentText(progress)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(if (rate.isEmpty()) progress else "$progress\n$rate"),
            )
            .setProgress(PROGRESS_STEPS, (snapshot.progressFraction * PROGRESS_STEPS).toInt(), snapshot.totalBytes <= 0)
        if (snapshot.queuedCount > 0) builder.setSubText("${snapshot.queuedCount} queued")
        if (!pausing) {
            val pause = PendingIntent.getService(
                context,
                REQUEST_PAUSE,
                MigrationForegroundService.pauseIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, context.getString(R.string.action_pause), pause)
        }
        return builder.build()
    }

    fun updateOngoing(notification: Notification) = manager.notify(NOTIFICATION_ONGOING, notification)

    fun showResult(jobId: String, title: String, text: String) {
        val notification = NotificationCompat.Builder(context, CHANNEL_RESULTS)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setColor(context.getColor(R.color.brand_teal))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openJob(jobId, jobId.hashCode()))
            .build()
        manager.notify(jobId, NOTIFICATION_RESULT, notification)
    }

    fun clearResult(jobId: String) = manager.cancel(jobId, NOTIFICATION_RESULT)

    private fun openJob(jobId: String?, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (jobId != null) {
            intent.putExtra(MainActivity.EXTRA_JOB_ID, jobId)
        } else {
            intent.putExtra(MainActivity.EXTRA_OPEN_ROUTE, "jobs")
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val NOTIFICATION_ONGOING = 1001
        private const val NOTIFICATION_RESULT = 1002
        private const val CHANNEL_TRANSFERS = "transfers"
        private const val CHANNEL_RESULTS = "results"
        private const val REQUEST_OPEN_ACTIVE = 1
        private const val REQUEST_PAUSE = 2
        private const val PROGRESS_STEPS = 1000
    }
}
