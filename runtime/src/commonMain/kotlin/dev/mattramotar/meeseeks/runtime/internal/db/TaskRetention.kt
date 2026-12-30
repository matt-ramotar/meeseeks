package dev.mattramotar.meeseeks.runtime.internal.db

import dev.mattramotar.meeseeks.runtime.TaskResult
import dev.mattramotar.meeseeks.runtime.db.MeeseeksDatabase
import dev.mattramotar.meeseeks.runtime.db.TaskLogQueries
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/** How many log entries of attempts that did not end the task are kept for each task. */
internal const val MAX_ATTEMPT_LOGS_PER_TASK: Long = 20

private const val DELETE_BATCH_SIZE = 100

/** Lets other connections write between two batches. */
private val DELETE_BATCH_PAUSE = 20.milliseconds

/**
 * Deletes finished tasks, with their events and checkpoints, except the [keep]
 * tasks that finished last. Deletes at most [DELETE_BATCH_SIZE] tasks, because
 * the caller waits for it and other connections can't write meanwhile. Returns
 * whether more can be left.
 *
 * Every statement checks that the task is still finished, because `reschedule()`
 * can make a finished task pending again at any time.
 *
 * A failure is ignored. The next call deletes the same tasks, and the caller's
 * own work is already saved.
 */
internal fun MeeseeksDatabase.deleteOldFinishedTasks(keep: Int): Boolean {
    return try {
        val batch = taskSpecQueries
            .selectOldFinishedIds(limit = DELETE_BATCH_SIZE.toLong(), keep = keep.toLong())
            .executeAsList()
        if (batch.isNotEmpty()) {
            transaction {
                batch.forEach { taskId ->
                    taskLogQueries.deleteLogsOfFinishedTask(taskId)
                    taskCheckpointQueries.deleteCheckpointsOfFinishedTask(taskId)
                    taskSpecQueries.deleteFinishedById(taskId)
                }
            }
        }
        batch.size == DELETE_BATCH_SIZE
    } catch (_: Exception) {
        false
    }
}

/**
 * Calls [deleteOldFinishedTasks] until nothing is left to delete. An app that
 * updates from a version that never deleted finished tasks can have many.
 */
internal suspend fun MeeseeksDatabase.deleteAllOldFinishedTasks(keep: Int) {
    while (deleteOldFinishedTasks(keep)) {
        delay(DELETE_BATCH_PAUSE)
    }
}

/** Logs an attempt that did not end the task, and deletes the oldest such entries of the task. */
internal fun TaskLogQueries.insertAttemptLog(
    taskId: String,
    created: Long,
    result: TaskResult.Type,
    attempt: Long,
    message: String?,
) {
    transaction {
        insertLog(taskId = taskId, created = created, result = result, attempt = attempt, message = message)
        deleteOldAttemptLogs(
            taskId = taskId,
            success = TaskResult.Type.Success,
            permanentFailure = TaskResult.Type.PermanentFailure,
            cancelled = TaskResult.Type.Cancelled,
            keep = MAX_ATTEMPT_LOGS_PER_TASK,
        )
    }
}
