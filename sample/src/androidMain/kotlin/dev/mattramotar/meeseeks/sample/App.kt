package dev.mattramotar.meeseeks.sample

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import dev.mattramotar.meeseeks.runtime.Meeseeks
import dev.mattramotar.meeseeks.runtime.MeeseeksWorkerFactory
import dev.mattramotar.meeseeks.sample.shared.RefreshPayload
import dev.mattramotar.meeseeks.sample.shared.RefreshWorker
import dev.mattramotar.meeseeks.sample.shared.SyncPayload
import dev.mattramotar.meeseeks.sample.shared.SyncWorker
import kotlin.time.Duration.Companion.seconds

class App : Application(), Configuration.Provider {

    private val bgTaskManager by lazy {
        Meeseeks.initialize(applicationContext) {
            minBackoff(20.seconds)
            maxRetryCount(3)
            maxParallelTasks(5)
            allowExpedited()
            register<SyncPayload> { SyncWorker(applicationContext) }
            register<RefreshPayload> { RefreshWorker(applicationContext) }
        }
    }

    // Also remove the default WorkManager initializer. See docs/platforms/android.md.
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(
                object : androidx.work.WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker? =
                        MeeseeksWorkerFactory(bgTaskManager)
                            .createWorker(appContext, workerClassName, workerParameters)
                },
            )
            .build()
}