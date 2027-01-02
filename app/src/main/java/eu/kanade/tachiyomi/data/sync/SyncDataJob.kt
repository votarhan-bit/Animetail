package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkQuery
import androidx.work.WorkerParameters
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.library.LibraryJobProgress
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit

class SyncDataJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val graph: AppGraph = context.metroGraph()

    @Inject private lateinit var syncManager: SyncManager

    @Inject private lateinit var notifier: SyncNotifier

    @Inject private lateinit var libraryJobProgress: LibraryJobProgress

    @Suppress("TooGenericExceptionCaught")
    override suspend fun doWork(): Result {
        graph.inject(this)

        if (tags.contains(TAG_AUTO) && context.workManager.isRunning(TAG_MANUAL)) {
            return Result.retry()
        }

        if (tags.contains(TAG_MANUAL) && context.workManager.isRunning(TAG_AUTO)) {
            return Result.retry()
        }

        libraryJobProgress.setSyncing(true)
        return try {
            syncManager.syncData()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            notifier.showSyncError(e.message)
            // A failure would cancel the rest of a chain, and the library update shouldn't depend on the sync server.
            if (tags.contains(TAG_CHAINED)) Result.success() else Result.failure()
        } finally {
            context.cancelNotification(Notifications.ID_RESTORE_PROGRESS)
            libraryJobProgress.setSyncing(false)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            Notifications.ID_RESTORE_PROGRESS,
            notifier.showSyncProgress().build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    companion object {
        private const val TAG_JOB = "SyncDataJob"
        private const val TAG_AUTO = "$TAG_JOB:auto"
        const val TAG_MANUAL = "$TAG_JOB:manual"
        private const val TAG_CHAINED = "$TAG_JOB:chained"

        private val networkConstraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** A sync to chain before or after another job, such as a manual library update. */
        fun chainedRequest(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<SyncDataJob>()
            .setConstraints(networkConstraints)
            .addTag(TAG_JOB)
            .addTag(TAG_MANUAL)
            .addTag(TAG_CHAINED)
            .build()

        fun isRunning(context: Context): Boolean {
            return context.workManager.isRunning(TAG_JOB)
        }

        @Suppress("MagicNumber")
        fun setupTask(context: Context, prefInterval: Int? = null) {
            val syncPreferences = context.appGraph.syncPreferences
            val interval = prefInterval ?: syncPreferences.syncInterval().get()

            if (interval > 0) {
                val request = PeriodicWorkRequestBuilder<SyncDataJob>(
                    interval.toLong(),
                    TimeUnit.MINUTES,
                    10,
                    TimeUnit.MINUTES,
                )
                    .setConstraints(networkConstraints)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                    .addTag(TAG_JOB)
                    .addTag(TAG_AUTO)
                    .build()

                context.workManager.enqueueUniquePeriodicWork(TAG_AUTO, ExistingPeriodicWorkPolicy.UPDATE, request)
            } else {
                context.workManager.cancelUniqueWork(TAG_AUTO)
            }
        }

        @Suppress("MagicNumber")
        fun startNow(context: Context) {
            val wm = context.workManager
            val hasEnqueuedManual = wm.getWorkInfosForUniqueWork(TAG_MANUAL)
                .get()
                .any { it.state == WorkInfo.State.ENQUEUED }
            if (hasEnqueuedManual) {
                return
            }

            val request = OneTimeWorkRequestBuilder<SyncDataJob>()
                .setConstraints(networkConstraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .addTag(TAG_JOB)
                .addTag(TAG_MANUAL)
                .build()
            wm.enqueueUniqueWork(TAG_MANUAL, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        fun stop(context: Context) {
            val wm = context.workManager
            val workQuery = WorkQuery.Builder.fromTags(listOf(TAG_JOB, TAG_AUTO, TAG_MANUAL))
                .addStates(listOf(WorkInfo.State.RUNNING))
                .build()
            wm.getWorkInfos(workQuery).get()
                // Should only return one work but just in case
                .forEach {
                    wm.cancelWorkById(it.id)

                    // Re-enqueue cancelled scheduled work
                    if (it.tags.contains(TAG_AUTO)) {
                        setupTask(context)
                    }
                }
        }
    }
}
