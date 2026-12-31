package dev.mattramotar.meeseeks.runtime.internal

import dev.mattramotar.meeseeks.runtime.BGTaskManagerConfig
import dev.mattramotar.meeseeks.runtime.TaskRequest
import dev.mattramotar.meeseeks.runtime.TaskResult
import dev.mattramotar.meeseeks.runtime.TaskSchedule
import dev.mattramotar.meeseeks.runtime.db.MeeseeksDatabase
import dev.mattramotar.meeseeks.runtime.db.TaskSpec
import dev.mattramotar.meeseeks.runtime.internal.concurrency.ReentrantLock
import dev.mattramotar.meeseeks.runtime.internal.concurrency.withLock
import dev.mattramotar.meeseeks.runtime.internal.db.TaskMapper
import dev.mattramotar.meeseeks.runtime.internal.db.insertAttemptLog
import dev.mattramotar.meeseeks.runtime.internal.db.model.TaskState
import kotlin.time.Duration.Companion.milliseconds


internal interface TaskRescheduler {
    fun rescheduleTasks()

    /**
     * Returns `false`, and leaves the task as it is, when it is no longer pending
     * or when its stored request cannot be decoded.
     */
    fun rescheduleTask(taskSpec: TaskSpec): Boolean

    /** Runs [block] while no task is being rescheduled. */
    fun <T> withoutRescheduling(block: () -> T): T

    companion object {
        operator fun invoke(
            database: MeeseeksDatabase,
            taskScheduler: TaskScheduler,
            workRequestFactory: WorkRequestFactory,
            config: BGTaskManagerConfig,
            registry: WorkerRegistry
        ): TaskRescheduler {
            return RealTaskRescheduler(database, taskScheduler, workRequestFactory, config, registry)
        }
    }
}

private class RealTaskRescheduler(
    private val database: MeeseeksDatabase,
    private val taskScheduler: TaskScheduler,
    private val workRequestFactory: WorkRequestFactory,
    private val config: BGTaskManagerConfig,
    private val registry: WorkerRegistry
) : TaskRescheduler {

    private val lock = ReentrantLock()

    override fun rescheduleTasks() {
        val taskSpecs = database.taskSpecQueries.selectAllPending().executeAsList()
        for (taskSpec in taskSpecs) {
            try {
                if (!taskScheduler.isScheduled(taskSpec.id, TaskMapper.mapToTaskSchedule(taskSpec))) {
                    rescheduleTask(taskSpec)
                }
            } catch (_: Exception) {
                // Continue with the remaining tasks. The orphaned task watchdog,
                // if it is enabled, tries this one again when it is due.
            }
        }
    }

    override fun rescheduleTask(taskSpec: TaskSpec): Boolean {
        return withoutRescheduling {
            // The caller read the task earlier. It can have changed or finished since.
            val current = database.taskSpecQueries.selectTaskById(taskSpec.id).executeAsOneOrNull()
            current != null &&
                TaskState.fromDbValue(current.state) == TaskState.ENQUEUED &&
                rescheduleCurrentTask(current)
        }
    }

    override fun <T> withoutRescheduling(block: () -> T): T = lock.withLock(block)

    private fun rescheduleCurrentTask(taskSpec: TaskSpec): Boolean {
        val now = Timestamp.now()
        val taskRequest = rescheduleRequest(taskSpec, registry, now) ?: return false
        val workRequest = workRequestFactory.createWorkRequest(taskSpec.id, taskRequest, config)

        taskScheduler.scheduleTask(taskSpec.id, taskRequest, workRequest, ExistingWorkPolicy.REPLACE)

        database.transaction {
            database.taskSpecQueries.updatePlatformId(
                platform_id = workRequest.id,
                updated_at_ms = now,
                id = taskSpec.id
            )
            // The task can be cancelled and deleted meanwhile. Nothing would delete its log entry.
            if (database.taskSpecQueries.selectChanges().executeAsOne() == 0L) return@transaction

            database.taskLogQueries.insertAttemptLog(
                taskId = taskSpec.id,
                created = now,
                result = TaskResult.Retry.type,
                attempt = taskSpec.run_attempt_count,
                message = "Task resurrected by TaskRescheduler."
            )
        }
        return true
    }
}

internal fun rescheduleRequest(
    taskSpec: TaskSpec,
    registry: WorkerRegistry,
    nowMs: Long
): TaskRequest? {
    val taskRequest = TaskMapper.mapToTaskRequestOrNull(taskSpec, registry) ?: return null
    val delayMs = (taskSpec.next_run_time_ms - nowMs).coerceAtLeast(0L)
    return taskRequest.withInitialDelay(delayMs)
}

private fun TaskRequest.withInitialDelay(delayMs: Long): TaskRequest {
    val updatedSchedule = when (val schedule = schedule) {
        is TaskSchedule.OneTime -> schedule.copy(initialDelay = delayMs.milliseconds)
        is TaskSchedule.Periodic -> schedule.copy(initialDelay = delayMs.milliseconds)
    }
    return copy(schedule = updatedSchedule)
}
