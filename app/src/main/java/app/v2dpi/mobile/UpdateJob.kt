package app.v2dpi.mobile

import android.Manifest
import android.app.*
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.*

internal const val OPEN_UPDATES = "app.v2dpi.mobile.UPDATES"
private const val JOB_ID = 1201
private const val NOTICE_ID = 1202
internal const val UPDATE_CHANNEL = "updates"

internal fun scheduleCheck(context: Context, enabled: Boolean) {
    if (enabled) context.getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(UPDATE_CHANNEL, "Обновления", NotificationManager.IMPORTANCE_DEFAULT))
    val scheduler = context.getSystemService(JobScheduler::class.java)
    if (!enabled) {
        scheduler.cancel(JOB_ID)
        clearUpdateNotice(context)
    } else if (scheduler.getPendingJob(JOB_ID) == null) {
        scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(DAY_MS)
            .setPersisted(true)
            .build())
    }
}

class UpdateJob : JobService() {
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        val updates = (application as MobileApplication).updates
        if (!updates.state.value.automatic) return false
        running = CoroutineScope(Dispatchers.Main).launch {
            try {
                updates.check(scheduled = true, network = params.network)
            } finally {
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        running = null
        return false
    }

    override fun onDestroy() {
        running?.cancel()
        super.onDestroy()
    }
}

internal fun clearUpdateNotice(app: Context) {
    app.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
}

internal fun showUpdateNotice(app: Context, version: String, ready: Boolean): Boolean {
    val nm = app.getSystemService(NotificationManager::class.java)
    if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ||
        !nm.areNotificationsEnabled()) return false
    if (nm.getNotificationChannel(UPDATE_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
    val intent = Intent(app, MainActivity::class.java).setAction(OPEN_UPDATES)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val open = PendingIntent.getActivity(app, NOTICE_ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    nm.notify(NOTICE_ID, Notification.Builder(app, UPDATE_CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Доступна версия $version")
        .setContentText(if (ready) "Обновление готово к установке" else "Открыть обновление")
        .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build())
    return true
}
