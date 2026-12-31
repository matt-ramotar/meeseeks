package dev.mattramotar.meeseeks.runtime.internal

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.mattramotar.meeseeks.runtime.AppContext
import dev.mattramotar.meeseeks.runtime.BGTaskManager
import dev.mattramotar.meeseeks.runtime.BGTaskManagerConfig
import dev.mattramotar.meeseeks.runtime.ConfigurationScope
import dev.mattramotar.meeseeks.runtime.RuntimeContext
import dev.mattramotar.meeseeks.runtime.TaskId
import dev.mattramotar.meeseeks.runtime.TaskPayload
import dev.mattramotar.meeseeks.runtime.TaskRequest
import dev.mattramotar.meeseeks.runtime.TaskResult
import dev.mattramotar.meeseeks.runtime.TaskSchedule
import dev.mattramotar.meeseeks.runtime.TaskStatus
import dev.mattramotar.meeseeks.runtime.Worker
import dev.mattramotar.meeseeks.runtime.WorkerFactory
import dev.mattramotar.meeseeks.runtime.db.MeeseeksDatabase
import dev.mattramotar.meeseeks.runtime.internal.db.MAX_ATTEMPT_LOGS_PER_TASK
import dev.mattramotar.meeseeks.runtime.internal.db.adapters.taskLogEntityAdapter
import dev.mattramotar.meeseeks.runtime.internal.db.deleteOldFinishedTasks
import dev.mattramotar.meeseeks.runtime.internal.db.insertAttemptLog
import dev.mattramotar.meeseeks.runtime.replayTerminalEvents
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.quartz.JobKey
import org.quartz.Scheduler
import org.quartz.SchedulerException
import org.quartz.TriggerKey
import org.quartz.impl.StdSchedulerFactory
import org.quartz.impl.matchers.GroupMatcher
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Finished tasks, their events and their Quartz jobs do not accumulate. */
@OptIn(ExperimentalSerializationApi::class)
class TaskRetentionJvmTest {

    @Serializable
    private data class TestPayload(val value: String) : TaskPayload

    private object TestAppContext : AppContext()

    private val json = Json
    private val directory: Path = Files.createTempDirectory("meeseeks-retention-test")
    private val database = MeeseeksDatabase(
        JdbcSqliteDriver("jdbc:sqlite:${directory.resolve("meeseeks.db")}", schema = MeeseeksDatabase.Schema),
        taskLogEntityAdapter(json),
    )
    private val scheduler: Scheduler = StdSchedulerFactory(
        Properties().apply {
            put("org.quartz.scheduler.instanceName", "meeseeks-retention-test-${UUID.randomUUID()}")
            put("org.quartz.threadPool.class", "org.quartz.simpl.SimpleThreadPool")
            put("org.quartz.threadPool.threadCount", "2")
            put("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore")
        }
    ).scheduler
    private val managers = mutableListOf<RealBGTaskManager>()

    @AfterTest
    fun tearDown() {
        managers.forEach { it.cancel() }
        scheduler.shutdown(true)
        directory.toFile().deleteRecursively()
    }

    @Test
    fun oldestFinishedTasksAreDeletedWithTheirEventsAndJobs() {
        val manager = createManager(maxFinishedTasks = 3)

        val taskIds = (1..10).map { number ->
            manager.schedule(TaskRequest(TestPayload("$number"))).also { manager.awaitFinished(it) }
        }

        val kept = taskIds.takeLast(3)
        awaitUntil { manager.listTasks().size == 3 && jobCount() == 0 }
        assertEquals(kept.toSet(), manager.listTasks().map { it.id }.toSet())
        assertEquals(kept, manager.replayTerminalEvents().map { it.taskId })
        assertNull(manager.getTaskStatus(taskIds.first()))
    }

    @Test
    fun cancelledTasksAreDeletedToo() {
        val manager = createManager(maxFinishedTasks = 3)
        fun scheduleTen() = (1..10).map { manager.schedule(oneTimeIn(1.hours)) }

        scheduleTen().forEach(manager::cancel)
        assertEquals(3, manager.listTasks().size)

        scheduleTen()
        manager.cancelAll()
        awaitUntil { manager.listTasks().size == 3 }
        assertEquals(3, manager.replayTerminalEvents().size)
        assertEquals(0, jobCount())
    }

    @Test
    fun pendingTasksDoNotCountAndAreKept() {
        val manager = createManager(maxFinishedTasks = 1)
        val pending = (1..5).map { manager.schedule(oneTimeIn(1.hours)) }

        repeat(3) { manager.awaitFinished(manager.schedule(TaskRequest(TestPayload("$it")))) }

        awaitUntil { manager.listTasks().size == 6 }
        pending.forEach { assertEquals(TaskStatus.Pending, manager.getTaskStatus(it)) }
    }

    /** An app that updates can start with any number of finished tasks. */
    @Test
    fun startupDeletesTasksThatAnEarlierVersionKept() {
        createManager(maxFinishedTasks = 700).let { manager ->
            repeat(600) { manager.schedule(oneTimeIn(1.hours)) }
            manager.cancelAll()
            assertEquals(600, manager.listTasks().size)
            manager.cancel()
        }

        val manager = createManager(maxFinishedTasks = 5)

        awaitUntil { manager.listTasks().size == 5 }
        assertEquals(5, manager.replayTerminalEvents().size)
    }

    @Test
    fun startupDeletesJobsOfFinishedTasksAndKeepsJobsOfActiveOnes() {
        val request = oneTimeIn(1.hours)
        val taskScheduler = TaskScheduler(scheduler)
        listOf("finished", "active").forEach { taskId ->
            val workRequest = WorkRequestFactory().createWorkRequest(taskId, request, BGTaskManagerConfig())
            // Meeseeks 1.1.2 stored durable jobs, which outlive their trigger.
            val durable = workRequest.jobDetail.jobBuilder.storeDurably(true).build()
            scheduler.scheduleJob(durable, workRequest.triggers.toSet(), true)
        }
        scheduler.unscheduleJob(TriggerKey("meeseeks_work_finished", WorkRequestFactory.JOB_GROUP))
        assertEquals(2, jobCount())

        taskScheduler.deleteFinishedJobs { setOf("active") }

        assertEquals(1, jobCount())
        assertTrue(taskScheduler.isScheduled("active", request.schedule))
    }

    @Test
    fun aPeriodicTaskKeepsOnlyItsNewestAttemptLogs() {
        val manager = createManager(maxFinishedTasks = 3)
        val taskId = manager.schedule(oneTimeIn(1.hours)).value
        val total = MAX_ATTEMPT_LOGS_PER_TASK + 5

        for (attempt in 1..total) {
            database.taskLogQueries.insertAttemptLog(
                taskId, attempt, TaskResult.Type.SuccessAndScheduledNext, attempt, "Success"
            )
        }
        manager.cancel(TaskId(taskId))

        val logs = database.taskLogQueries.selectLogsForTask(taskId).executeAsList()
        assertEquals(
            (6..total).toList(),
            logs.filter { it.result == TaskResult.Type.SuccessAndScheduledNext }.map { it.attempt },
        )
        assertEquals(1, logs.count { it.result == TaskResult.Type.Cancelled })
    }

    @Test
    fun aPeriodicTaskThatRunsOftenKeepsABoundedNumberOfLogs() {
        val runs = AtomicInteger()
        val manager = createManager(maxFinishedTasks = 3) { runs.incrementAndGet() }
        val taskId = manager.schedule(
            TaskRequest(TestPayload("periodic"), schedule = TaskSchedule.Periodic(interval = 1.milliseconds))
        )

        awaitUntil { runs.get() > MAX_ATTEMPT_LOGS_PER_TASK * 2 }

        val logs = database.taskLogQueries.selectLogsForTask(taskId.value).executeAsList()
        assertTrue(logs.size <= MAX_ATTEMPT_LOGS_PER_TASK, "There are ${logs.size} logs.")
    }

    /** Otherwise one task that fails to schedule stops the rest, with an uncaught exception. */
    @Test
    fun startupContinuesWhenOneTaskCannotBeScheduled() {
        val (first, second) = createManager().let { manager ->
            val ids = manager.schedule(oneTimeIn(1.hours)) to manager.schedule(oneTimeIn(2.hours))
            manager.cancel()
            ids
        }
        scheduler.clear()
        val failingScheduler = schedulerWithHook { method, arguments ->
            if (method == "getTriggersOfJob" && (arguments[0] as JobKey).name.endsWith(first.value)) {
                throw SchedulerException("Injected failure.")
            }
        }

        createManager(scheduler = failingScheduler)

        awaitUntil { TaskScheduler(scheduler).isScheduled(second.value, TaskSchedule.OneTime()) }
    }

    /** The startup rescheduler reads the pending tasks once and can reach a task after it finished. */
    @Test
    fun aTaskThatFinishedMeanwhileIsNotRescheduled() {
        val manager = createManager()
        val taskId = manager.schedule(oneTimeIn(1.hours))
        val outdated = database.taskSpecQueries.selectTaskById(taskId.value).executeAsOne()
        manager.cancel(taskId)

        val rescheduled = rescheduler(TaskScheduler(scheduler), BGTaskManagerConfig(), registry {}).rescheduleTask(outdated)

        assertEquals(false, rescheduled)
        assertEquals(0, jobCount())
    }

    /** One call must not block its caller, or other writers, for the whole backlog. */
    @Test
    fun oneCallDeletesABoundedNumberOfTasks() {
        val manager = createManager(maxFinishedTasks = 1_000)
        repeat(150) { manager.schedule(oneTimeIn(1.hours)) }
        manager.cancelAll()

        assertTrue(database.deleteOldFinishedTasks(keep = 10))
        assertEquals(50, manager.listTasks().size)
        assertFalse(database.deleteOldFinishedTasks(keep = 10))
        assertEquals(10, manager.listTasks().size)
    }

    /** `reschedule()` can make a finished task pending after it was selected for deletion. */
    @Test
    fun theDeletionLeavesPendingTasksAlone() {
        val manager = createManager()
        val taskId = manager.schedule(oneTimeIn(1.hours)).value
        database.taskLogQueries.insertAttemptLog(taskId, 1, TaskResult.Type.Retry, 1, "Retry")

        database.taskLogQueries.deleteLogsOfFinishedTask(taskId)
        database.taskCheckpointQueries.deleteCheckpointsOfFinishedTask(taskId)
        database.taskSpecQueries.deleteFinishedById(taskId)

        assertEquals(TaskStatus.Pending, manager.getTaskStatus(TaskId(taskId)))
        assertEquals(1, database.taskLogQueries.selectLogsForTask(taskId).executeAsList().size)
    }

    @Test
    fun theNewestTaskStaysWhenTheClockWasSetBack() {
        val manager = createManager(maxFinishedTasks = 3)
        repeat(3) { manager.cancel(manager.schedule(oneTimeIn(1.hours))) }
        val anHourLater = Timestamp.now() + 1.hours.inWholeMilliseconds
        manager.listTasks().forEach { database.taskSpecQueries.updateState("CANCELLED", anHourLater, it.id.value) }

        val newest = manager.schedule(oneTimeIn(1.hours))
        manager.cancel(newest)

        assertEquals(TaskStatus.Finished.Cancelled, manager.getTaskStatus(newest))
        assertEquals(3, manager.listTasks().size)
    }

    /** Otherwise the caller gets an ID for work that never runs. */
    @Test
    fun rescheduleThrowsWhenTheTaskIsDeletedMeanwhile() {
        lateinit var deleteTask: () -> Unit
        var reschedulingStarted = false
        val manager = createManager(
            maxFinishedTasks = 1,
            scheduler = schedulerWithHook { method, _ ->
                if (method == "deleteJobs" && reschedulingStarted) {
                    reschedulingStarted = false
                    deleteTask()
                }
            },
        )
        val finished = manager.schedule(oneTimeIn(1.hours)).also(manager::cancel)
        val other = manager.schedule(oneTimeIn(1.hours))
        deleteTask = { manager.cancel(other) }
        reschedulingStarted = true

        assertFailsWith<IllegalStateException> { manager.reschedule(finished, oneTimeIn(2.hours)) }
        assertEquals(0, jobCount())
    }

    /** The startup rescheduler reads a task and stores its job while the app changes the task. */
    @Test
    fun rescheduleWinsAgainstTheStartupRescheduler() {
        val taskId = createManager().let { manager ->
            manager.schedule(oneTimeIn(1.hours)).also {
                // Its startup rescheduler could store the job again after clear().
                runBlocking { manager.coroutineContext.job.cancelAndJoin() }
            }
        }
        scheduler.clear()
        val testThread = Thread.currentThread()
        val storing = CountDownLatch(1)
        val manager = createManager(
            scheduler = schedulerWithHook { method, _ ->
                if (method == "checkExists" && Thread.currentThread() !== testThread && storing.count > 0) {
                    storing.countDown()
                    Thread.sleep(500)
                }
            },
        )
        assertTrue(storing.await(TIMEOUT.inWholeSeconds, TimeUnit.SECONDS))

        // Later than the end of the sleep. Otherwise the task runs before the old job could replace it.
        manager.reschedule(taskId, oneTimeIn(1.seconds))

        manager.awaitFinished(taskId)
    }

    @Test
    fun reschedulingATaskThatIsDeletedMeanwhileLeavesNoLogEntry() {
        val manager = createManager(maxFinishedTasks = 1)
        val taskId = manager.schedule(oneTimeIn(1.hours))
        val taskSpec = database.taskSpecQueries.selectTaskById(taskId.value).executeAsOne()
        val hookedScheduler = schedulerWithHook { method, _ ->
            if (method == "deleteJobs") {
                manager.cancel(taskId)
                manager.cancel(manager.schedule(oneTimeIn(1.hours)))
            }
        }

        rescheduler(TaskScheduler(hookedScheduler), BGTaskManagerConfig(), registry {}).rescheduleTask(taskSpec)

        assertNull(manager.getTaskStatus(taskId))
        assertEquals(emptyList(), database.taskLogQueries.selectLogsForTask(taskId.value).executeAsList())
    }

    @Test
    fun theLimitMustBePositive() {
        assertFailsWith<IllegalArgumentException> { ConfigurationScope(TestAppContext).maxFinishedTasks(0) }
    }

    /** The other options copy the config, and a copy does not contain the limit. */
    @Test
    fun theLimitStaysWhenOtherOptionsAreSetLater() {
        val config = ConfigurationScope(TestAppContext).maxFinishedTasks(5).maxRetryCount(4).buildConfig()

        assertEquals(5, config.maxFinishedTasks)
        assertEquals(4, config.maxRetryCount)
    }

    private fun schedulerWithHook(before: (method: String, arguments: List<Any?>) -> Unit): Scheduler =
        Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(Scheduler::class.java),
        ) { _, method, arguments ->
            before(method.name, arguments.orEmpty().toList())
            try {
                method.invoke(scheduler, *arguments.orEmpty())
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Scheduler

    private fun jobCount() =
        scheduler.getJobKeys(GroupMatcher.jobGroupEquals(WorkRequestFactory.JOB_GROUP)).size

    private fun oneTimeIn(delay: Duration) =
        TaskRequest(TestPayload("delayed"), schedule = TaskSchedule.OneTime(delay))

    private fun BGTaskManager.awaitFinished(taskId: TaskId) {
        val status = runBlocking {
            withTimeoutOrNull(TIMEOUT) { observeStatus(taskId).first { it is TaskStatus.Finished } }
        }
        assertEquals(TaskStatus.Finished.Completed, status)
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT.inWholeNanoseconds
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition not met within $TIMEOUT." }
            Thread.sleep(10)
        }
    }

    private fun createManager(
        maxFinishedTasks: Int = 100,
        scheduler: Scheduler = this.scheduler,
        work: () -> Unit = {},
    ): RealBGTaskManager {
        val config = BGTaskManagerConfig(
            orphanedTaskWatchdogInterval = Duration.ZERO,
        ).also { it.maxFinishedTasks = maxFinishedTasks }
        val registry = registry(work)
        val taskScheduler = TaskScheduler(scheduler)
        scheduler.context[BGTaskQuartzJob.CTX_MEESEEKS_DEPS] =
            MeeseeksDependencies(database, registry, config, TestAppContext)
        return RealBGTaskManager(
            database = database,
            workRequestFactory = WorkRequestFactory(),
            taskScheduler = taskScheduler,
            taskRescheduler = rescheduler(taskScheduler, config, registry),
            config = config,
            registry = registry,
            constraintCapabilities = ConstraintCapabilities.JVM,
            appContext = TestAppContext,
            startPlatformScheduler = scheduler::start,
        ).also { managers += it }
    }

    private fun rescheduler(taskScheduler: TaskScheduler, config: BGTaskManagerConfig, registry: WorkerRegistry) =
        TaskRescheduler(database, taskScheduler, WorkRequestFactory(), config, registry)

    private fun registry(work: () -> Unit): WorkerRegistry {
        val serializer = TestPayload.serializer()
        val registration = WorkerRegistration(
            type = TestPayload::class,
            typeId = serializer.descriptor.serialName,
            serializer = serializer,
            factory = WorkerFactory<TestPayload> { appContext ->
                object : Worker<TestPayload>(appContext) {
                    override suspend fun run(payload: TestPayload, context: RuntimeContext): TaskResult {
                        work()
                        return TaskResult.Success
                    }
                }
            },
        )
        return WorkerRegistry(mapOf(TestPayload::class to registration), json)
    }

    private companion object {
        val TIMEOUT = 15.seconds
    }
}
