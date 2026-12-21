package dev.mattramotar.meeseeks.runtime


import dev.mattramotar.meeseeks.runtime.db.TaskSpec
import dev.mattramotar.meeseeks.runtime.internal.MeeseeksDependencies
import dev.mattramotar.meeseeks.runtime.internal.NativeTaskScheduler
import dev.mattramotar.meeseeks.runtime.internal.SubmitRequestResult
import dev.mattramotar.meeseeks.runtime.internal.TaskExecutor
import dev.mattramotar.meeseeks.runtime.internal.Timestamp
import dev.mattramotar.meeseeks.runtime.internal.coroutines.MeeseeksDispatchers
import dev.mattramotar.meeseeks.runtime.internal.db.TaskMapper
import dev.mattramotar.meeseeks.runtime.internal.db.model.TaskState
import dev.mattramotar.meeseeks.runtime.internal.db.model.toDbValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGProcessingTaskRequest
import platform.BackgroundTasks.BGTaskRequest
import platform.Foundation.NSDate
import platform.Foundation.dateWithTimeIntervalSinceNow
import kotlin.time.Duration
import kotlin.time.DurationUnit


internal class BGTaskRunner(
    dependencies: MeeseeksDependencies,
    private val nativeTaskScheduler: NativeTaskScheduler
) : CoroutineScope by CoroutineScope(MeeseeksDispatchers.IO) {

    private val database = dependencies.database
    private val registry = dependencies.registry
    private val appContext = dependencies.appContext
    private val config = dependencies.config

    fun run(
        id: String,
        completionCallback: (Boolean) -> Unit
    ) {
        launch {
            try {
                val succeeded = runTask(id)
                completionCallback(succeeded)
            } catch (_: Throwable) {
                completionCallback(false)
            }
        }
    }

    /** Returns `false` when the stored request cannot be decoded by this app version. */
    internal fun canRun(taskSpec: TaskSpec): Boolean {
        return TaskMapper.mapToTaskRequestOrNull(taskSpec, registry) != null
    }

    internal suspend fun runTask(id: String): Boolean {
        // Use the centralized TaskExecutor for consistent state management
        val executionResult = TaskExecutor.execute(
            taskId = id,
            database = database,
            registry = registry,
            appContext = appContext,
            config = config,
            attemptCount = 0 // Native platform doesn't track attempts
        )

        // Handle the execution result for native platform
        return when (executionResult) {
            is TaskExecutor.ExecutionResult.ScheduleNextActivation -> {
                // This now handles both retries AND periodic tasks.
                resubmitTask(
                    executionResult.taskId,
                    executionResult.request,
                    executionResult.delay
                )
                true
            }

            TaskExecutor.ExecutionResult.Terminal.Failure,
            TaskExecutor.ExecutionResult.Terminal.Success -> true // Meeseeks is the single SOT for scheduling
        }
    }


    @OptIn(ExperimentalForeignApi::class)
    private fun resubmitTask(
        taskId: String,
        request: TaskRequest,
        delay: Duration
    ) {
        val identifier = if (request.preconditions.requiresNetwork || request.preconditions.requiresCharging) {
            BGTaskIdentifiers.PROCESSING
        } else {
            BGTaskIdentifiers.REFRESH
        }

        val attemptCount = database.taskSpecQueries.selectTaskById(taskId).executeAsOne().run_attempt_count.toInt()

        val bgTaskRequest = createNextBGTaskRequest(identifier, request, delay)
        val result = nativeTaskScheduler.submitRequest(bgTaskRequest)

        val now = Timestamp.now()

        when (result) {
            is SubmitRequestResult.Success -> {
                database.taskSpecQueries.updatePlatformId(identifier, now, taskId)
                // Guarded so a cancellation that landed after the attempt
                // finished is not flipped back to ENQUEUED.
                database.taskSpecQueries.updateStateIfEnqueued(TaskState.ENQUEUED.toDbValue(), now, taskId)

                database.taskLogQueries.insertLog(
                    taskId = taskId,
                    created = now,
                    result = TaskResult.Type.SuccessAndScheduledNext,
                    attempt = attemptCount.toLong(),
                    message = "Periodic task resubmitted by BGTaskRunner."
                )
            }

            is SubmitRequestResult.Failure.Retriable -> {
                // This is a transient failure
                // Keep task in current state for retry on the next execution window
                database.taskLogQueries.insertLog(
                    taskId = taskId,
                    created = now,
                    result = TaskResult.Type.TransientFailure,
                    attempt = attemptCount.toLong(),
                    message = "Failed to resubmit task (retriable, code ${result.errorCode}): ${result.errorDescription}"
                )
            }

            is SubmitRequestResult.Failure.NonRetriable -> {
                // This is a permanent failure. Mark the task as failed and log
                // the terminal event only if it is still enqueued; a concurrent
                // cancellation keeps its Cancelled outcome and event.
                database.transaction {
                    database.taskSpecQueries.updateStateIfEnqueued(TaskState.FAILED.toDbValue(), now, taskId)
                    val failed = database.taskSpecQueries.selectChanges().executeAsOne() > 0L
                    if (failed) {
                        database.taskLogQueries.insertLog(
                            taskId = taskId,
                            created = now,
                            result = TaskResult.Type.PermanentFailure,
                            attempt = attemptCount.toLong(),
                            message = "Failed to resubmit task (non-retriable, code ${result.errorCode}): ${result.errorDescription}"
                        )
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun createNextBGTaskRequest(
        identifier: String,
        request: TaskRequest,
        delay: Duration
    ): BGTaskRequest {
        val requiresNetwork = request.preconditions.requiresNetwork
        val requiresCharging = request.preconditions.requiresCharging

        val bgTaskRequest: BGTaskRequest = if (requiresNetwork || requiresCharging) {
            BGProcessingTaskRequest(identifier).apply {
                requiresNetworkConnectivity = requiresNetwork
                requiresExternalPower = requiresCharging
            }
        } else {
            BGAppRefreshTaskRequest(identifier)
        }

        val earliestSeconds = delay.toDouble(DurationUnit.SECONDS)
        if (earliestSeconds > 0.0) {
            bgTaskRequest.earliestBeginDate = NSDate.dateWithTimeIntervalSinceNow(earliestSeconds)
        }

        return bgTaskRequest
    }
}
