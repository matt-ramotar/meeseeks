package dev.mattramotar.meeseeks.runtime

import dev.mattramotar.meeseeks.runtime.telemetry.Telemetry
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import dev.mattramotar.meeseeks.runtime.internal.TaskExecutor

/**
 * Configuration for [BGTaskManager].
 *
 * @property orphanedTaskWatchdogInterval Interval for the orphaned task watchdog to check for tasks that are enqueued in the database
 *      but not scheduled with the platform. This can happen if the process dies after [TaskExecutor] updates the DB but before the
 *      platform worker schedules the next execution. Set to [Duration.ZERO] to disable the watchdog.
 * @property maxFinishedTasks How many finished tasks stay in the database. See [ConfigurationScope.maxFinishedTasks].
 * @property payloadCipher Optional cipher used to encrypt/decrypt task payloads stored in the database.
 */
public data class BGTaskManagerConfig(
    public val maxParallelTasks: Int = 2,
    public val allowExpedited: Boolean = false,
    public val maxRetryCount: Int = 3,
    public val minBackoff: Duration = 10.seconds,
    public val telemetry: Telemetry? = null,
    public val payloadCipher: PayloadCipher? = null,
    public val orphanedTaskWatchdogInterval: Duration = 5.minutes,
    public val maxFinishedTasks: Int = DEFAULT_MAX_FINISHED_TASKS,
) {
    init {
        require(maxFinishedTasks > 0) { "maxFinishedTasks must be positive, but was $maxFinishedTasks." }
    }
}

internal const val DEFAULT_MAX_FINISHED_TASKS: Int = 1_000
