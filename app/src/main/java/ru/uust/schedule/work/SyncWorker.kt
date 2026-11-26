package ru.uust.schedule.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import ru.uust.schedule.data.prefs.SettingsStore
import ru.uust.schedule.data.repo.ScheduleRepository
import ru.uust.schedule.widget.WidgetUpdater
import java.util.concurrent.TimeUnit

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val store = SettingsStore.get(applicationContext)
        val repo = ScheduleRepository.get(applicationContext)
        val settings = store.current()

        if (settings.groupId == 0) return Result.success()

        try {
            repo.syncWeeks(settings.groupId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            WidgetUpdater.updateAllNow(applicationContext)
            return Result.retry()
        }

        WidgetUpdater.updateAllNow(applicationContext)

        if (settings.notificationsEnabled) {
            LessonNotifier.rescheduleToday(applicationContext)
        }
        // Страховка к ежедневному будильнику: если он не сработал или задание
        // появилось уже после часа напоминания — сообщим при ближайшем запуске.
        runCatching { HomeworkReminder.notifyDue(applicationContext) }
        return Result.success()
    }

}

object SyncScheduler {

    private const val WORK_NAME = "uust_schedule_sync"

    /** Запускается при старте приложения, выборе группы и добавлении виджета. */
    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }
}
