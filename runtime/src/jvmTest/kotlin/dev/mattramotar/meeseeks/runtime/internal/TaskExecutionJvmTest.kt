package dev.mattramotar.meeseeks.runtime.internal

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.mattramotar.meeseeks.runtime.AppContext
import dev.mattramotar.meeseeks.runtime.BGTaskManager
import dev.mattramotar.meeseeks.runtime.BGTaskManagerConfig
import dev.mattramotar.meeseeks.runtime.RuntimeContext
import dev.mattramotar.meeseeks.runtime.TaskId
import dev.mattramotar.meeseeks.runtime.TaskPayload
import dev.mattramotar.meeseeks.runtime.TaskRequest
import dev.mattramotar.meeseeks.runtime.TaskResult
import dev.mattramotar.meeseeks.runtime.TaskRetryPolicy
import dev.mattramotar.meeseeks.runtime.TaskSchedule
import dev.mattramotar.meeseeks.runtime.TaskStatus
import dev.mattramotar.meeseeks.runtime.Worker
import dev.mattramotar.meeseeks.runtime.WorkerFactory
import dev.mattramotar.meeseeks.runtime.db.MeeseeksDatabase
import dev.mattramotar.meeseeks.runtime.internal.db.adapters.taskLogEntityAdapter
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.quartz.SchedulerException
import org.quartz.impl.SchedulerRepository
import org.quartz.impl.matchers.GroupMatcher
import org.quartz.listeners.SchedulerListenerSupport
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Runs scheduled work end to end on the bundled Quartz configuration: a real
 * persistent job store, real triggers, and a file database, as in a stock JVM
 * consumer. Nothing here calls [TaskExecutor] directly.
 */
@OptIn(ExperimentalSerializationApi::class)
class TaskExecutionJvmTest {

    @Serializable
    private data class TestPayload(val value: String) : TaskPayload

    private object TestAppContext : AppContext()

    private val json = Json
    private val config = BGTaskManagerConfig(
        maxParallelTasks = 5,
        minBackoff = 50.milliseconds,
        orphanedTaskWatchdogInterval = Duration.ZERO,
    )
    private val managers = mutableListOf<BGTaskManager>()
    private val schedulerErrors = ConcurrentLinkedQueue<String>()
    private lateinit var directory: Path

    @BeforeTest
    fun setUp() {
        deleteQuartzDatabase()
        directory = Files.createTempDirectory("meeseeks-execution-test")
    }

    @AfterTest
    fun tearDown() {
        stopManagers()
        deleteQuartzDatabase()
        directory.toFile().deleteRecursively()
    }

    @Test
    fun oneTimeTaskRunsOnTheBundledConfiguration() {
        val runs = AtomicInteger()
        val manager = createManager(createDatabase()) {
            runs.incrementAndGet()
            TaskResult.Success
        }

        val taskId = manager.schedule(TaskRequest(TestPayload("one-time")))

        assertEquals(TaskStatus.Finished.Completed, manager.awaitFinished(taskId))
        assertEquals(1, runs.get())
    }

    /** Otherwise the orphaned task watchdog could store a second activation. */
    @Test
    fun runningTaskCountsAsScheduled() {
        val scheduledWhileRunning = CompletableFuture<Boolean>()
        val database = createDatabase()
        val manager = createManager(database) {
            val taskId = database.taskSpecQueries.selectAllTasks().executeAsOne().id
            scheduledWhileRunning.complete(
                TaskScheduler(checkNotNull(scheduler())).isScheduled(taskId, TaskSchedule.OneTime())
            )
            TaskResult.Success
        }

        manager.schedule(TaskRequest(TestPayload("running")))

        assertTrue(scheduledWhileRunning.get(TIMEOUT.inWholeSeconds, TimeUnit.SECONDS))
    }

    @Test
    fun retriedTaskRunsAgain() {
        val runs = AtomicInteger()
        val manager = createManager(createDatabase()) {
            if (runs.incrementAndGet() == 1) TaskResult.Retry else TaskResult.Success
        }

        val taskId = manager.schedule(
            TaskRequest(
                payload = TestPayload("retry"),
                retryPolicy = TaskRetryPolicy.FixedInterval(retryInterval = 50.milliseconds, maxRetries = 3),
            )
        )

        assertEquals(TaskStatus.Finished.Completed, manager.awaitFinished(taskId))
        assertEquals(2, runs.get())
    }

    @Test
    fun periodicTaskKeepsRunning() {
        val runs = AtomicInteger()
        val manager = createManager(createDatabase()) {
            runs.incrementAndGet()
            TaskResult.Success
        }

        manager.schedule(
            TaskRequest(
                payload = TestPayload("periodic"),
                schedule = TaskSchedule.Periodic(interval = 100.milliseconds),
            )
        )

        awaitUntil { runs.get() >= 3 }
    }

    @Test
    fun concurrentlyScheduledTasksAllRun() {
        val runs = AtomicInteger()
        val manager = createManager(createDatabase()) {
            runs.incrementAndGet()
            TaskResult.Success
        }

        val taskIds = (1..40).map { manager.schedule(TaskRequest(TestPayload("task-$it"))) }

        taskIds.forEach { assertEquals(TaskStatus.Finished.Completed, manager.awaitFinished(it)) }
        assertEquals(taskIds.size, runs.get())
        assertEquals(emptyList(), schedulerErrors.toList())
    }

    @Test
    fun scheduledTaskRunsAfterRestart() {
        val database = createDatabase()
        val runs = AtomicInteger()
        val work: () -> TaskResult = {
            runs.incrementAndGet()
            TaskResult.Success
        }
        val taskId = createManager(database, work).schedule(oneTimeIn(2.seconds))

        stopManagers()
        val restarted = createManager(database, work)

        assertEquals(TaskStatus.Finished.Completed, restarted.awaitFinished(taskId))
        assertEquals(1, runs.get())
    }

    /**
     * Meeseeks 1.1.1 stored triggers with generated names but never fired them,
     * so an upgraded install starts with overdue triggers in the job store.
     */
    @Test
    fun overdueTaskStoredByAnEarlierVersionRunsAfterRestart() {
        val database = createDatabase()
        val runs = AtomicInteger()
        val work: () -> TaskResult = {
            runs.incrementAndGet()
            TaskResult.Success
        }
        val taskId = createManager(database, work).schedule(oneTimeIn(1.hours))
        stopManagers()
        val oneHourAgo = Timestamp.now() - 1.hours.inWholeMilliseconds
        executeQuartzUpdate("UPDATE QRTZ_SIMPLE_TRIGGERS SET TRIGGER_NAME = 'generated', TRIGGER_GROUP = 'DEFAULT'")
        executeQuartzUpdate(
            "UPDATE QRTZ_TRIGGERS SET TRIGGER_NAME = 'generated', TRIGGER_GROUP = 'DEFAULT', " +
                "START_TIME = $oneHourAgo, NEXT_FIRE_TIME = $oneHourAgo"
        )
        makeOverdue(database, taskId)

        val restarted = createManager(database, work)

        assertEquals(TaskStatus.Finished.Completed, restarted.awaitFinished(taskId))
        assertEquals(1, runs.get())
    }

    /** Recovery resets RUNNING tasks, and must not reset an attempt that just started. */
    @Test
    fun slowStartupRecoveryDoesNotDiscardAnAttempt() {
        val runs = AtomicInteger()
        val work: () -> TaskResult = {
            runs.incrementAndGet()
            Thread.sleep(600)
            TaskResult.Success
        }
        val taskId = createManager(createDatabase(), work).schedule(oneTimeIn(1.seconds))
        stopManagers()
        Thread.sleep(1_000)

        val slowRecovery = createDriver().let { SlowRecoveryDriver(it, delay = 300.milliseconds) }
        val restarted = createManager(createDatabase(slowRecovery), work)

        assertTrue(slowRecovery.delayed)
        assertEquals(TaskStatus.Finished.Completed, restarted.awaitFinished(taskId))
        assertEquals(1, runs.get())
    }

    /** Quartz moves a trigger to ERROR when it cannot load the job. */
    @Test
    fun taskWithAnErroredTriggerRunsAfterRestart() {
        val database = createDatabase()
        val work: () -> TaskResult = { TaskResult.Success }
        val taskId = createManager(database, work).schedule(oneTimeIn(1.hours))
        stopManagers()
        executeQuartzUpdate("UPDATE QRTZ_TRIGGERS SET TRIGGER_STATE = 'ERROR'")
        makeOverdue(database, taskId)

        val restarted = createManager(database, work)

        assertEquals(TaskStatus.Finished.Completed, restarted.awaitFinished(taskId))
    }

    /**
     * A process that dies during an attempt leaves the trigger in the COMPLETE
     * state. Quartz deletes it at startup, and rescheduling must wait for that.
     * The two raced before, so the test restarts several times.
     */
    @Test
    fun taskInterruptedByProcessDeathRunsAfterRestart() {
        val database = createDatabase()
        val work: () -> TaskResult = { TaskResult.Success }

        repeat(8) {
            val taskId = createManager(database, work).schedule(oneTimeIn(1.hours))
            stopManagers()
            executeQuartzUpdate("UPDATE QRTZ_TRIGGERS SET TRIGGER_STATE = 'COMPLETE'")
            makeOverdue(database, taskId)

            val restarted = createManager(database, work)

            assertEquals(TaskStatus.Finished.Completed, restarted.awaitFinished(taskId))
            stopManagers()
        }
    }

    /** Quartz can also delete the leftover trigger before the process dies again. */
    @Test
    fun taskLeftWithoutATriggerRunsAfterRestart() {
        val database = createDatabase()
        val work: () -> TaskResult = { TaskResult.Success }
        val taskId = createManager(database, work).schedule(oneTimeIn(1.hours))
        stopManagers()
        executeQuartzUpdate("DELETE FROM QRTZ_SIMPLE_TRIGGERS")
        executeQuartzUpdate("DELETE FROM QRTZ_TRIGGERS")
        makeOverdue(database, taskId)

        val restarted = createManager(database, work)

        assertEquals(TaskStatus.Finished.Completed, restarted.awaitFinished(taskId))
    }

    /** Meeseeks 1.1.2 stored durable jobs, which Quartz keeps after their task finishes. */
    @Test
    fun jobsOfFinishedTasksAreDeleted() {
        val database = createDatabase()
        val manager = createManager(database) { TaskResult.Success }
        val leftover = manager.schedule(oneTimeIn(1.hours))
        executeQuartzUpdate("UPDATE QRTZ_JOB_DETAILS SET IS_DURABLE = 1")
        database.taskSpecQueries.updateState("SUCCEEDED", Timestamp.now(), leftover.value)
        val pending = manager.schedule(oneTimeIn(1.hours))
        manager.awaitFinished(manager.schedule(TaskRequest(TestPayload("finished"))))
        awaitUntil { jobNames().size == 2 }
        stopManagers()

        createManager(database) { TaskResult.Success }

        assertEquals(listOf("meeseeks_work_${pending.value}"), jobNames())
    }

    private fun jobNames(): List<String> =
        checkNotNull(scheduler()).getJobKeys(GroupMatcher.anyJobGroup()).map { it.name }

    private fun oneTimeIn(delay: Duration) =
        TaskRequest(TestPayload("delayed"), schedule = TaskSchedule.OneTime(delay))

    private fun makeOverdue(database: MeeseeksDatabase, taskId: TaskId) {
        val now = Timestamp.now()
        database.taskSpecQueries.updateStateAndNextRunTimeIfEnqueued(
            state = "ENQUEUED",
            updated_at_ms = now,
            next_run_time_ms = now,
            id = taskId.value,
        )
    }

    private fun BGTaskManager.awaitFinished(taskId: TaskId): TaskStatus? = runBlocking {
        withTimeoutOrNull(TIMEOUT) {
            observeStatus(taskId).first { it is TaskStatus.Finished }
        } ?: getTaskStatus(taskId)
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT.inWholeNanoseconds
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition not met within $TIMEOUT." }
            Thread.sleep(20)
        }
    }

    private fun createDatabase(driver: SqlDriver = createDriver()): MeeseeksDatabase =
        MeeseeksDatabase(driver, taskLogEntityAdapter(json))

    private fun createDriver(): SqlDriver = JdbcSqliteDriver(
        "jdbc:sqlite:${directory.resolve("meeseeks.db")}",
        schema = MeeseeksDatabase.Schema,
    )

    private fun createManager(database: MeeseeksDatabase, work: () -> TaskResult): BGTaskManager {
        val serializer = TestPayload.serializer()
        val registration = WorkerRegistration(
            type = TestPayload::class,
            typeId = serializer.descriptor.serialName,
            serializer = serializer,
            factory = WorkerFactory<TestPayload> { appContext ->
                object : Worker<TestPayload>(appContext) {
                    override suspend fun run(payload: TestPayload, context: RuntimeContext): TaskResult = work()
                }
            },
        )
        return BGTaskManagerFactory().create(
            context = TestAppContext,
            database = database,
            registry = WorkerRegistry(mapOf(TestPayload::class to registration), json),
            json = json,
            config = config,
        ).also { manager ->
            managers += manager
            scheduler()?.listenerManager?.addSchedulerListener(
                object : SchedulerListenerSupport() {
                    override fun schedulerError(msg: String, cause: SchedulerException) {
                        schedulerErrors += "$msg: ${cause.stackTraceToString()}"
                    }
                }
            )
        }
    }

    private fun stopManagers() {
        managers.forEach { (it as RealBGTaskManager).cancel() }
        managers.clear()
        scheduler()?.shutdown(true)
    }

    private fun scheduler() = SchedulerRepository.getInstance().lookup(BUNDLED_SCHEDULER_NAME)

    private fun executeQuartzUpdate(sql: String) {
        DriverManager.getConnection("jdbc:sqlite:$QUARTZ_DATABASE").use { connection ->
            val updated = connection.createStatement().use { it.executeUpdate(sql) }
            assertEquals(1, updated)
        }
    }

    private fun deleteQuartzDatabase() {
        listOf("", "-wal", "-shm").forEach { Files.deleteIfExists(Paths.get(QUARTZ_DATABASE + it)) }
    }

    /** Delays the statement that resets RUNNING tasks when a manager is created. */
    private class SlowRecoveryDriver(
        private val delegate: SqlDriver,
        private val delay: Duration,
    ) : SqlDriver by delegate {
        var delayed = false
            private set

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            if (sql.trimEnd().endsWith("WHERE state = 'RUNNING'")) {
                Thread.sleep(delay.inWholeMilliseconds)
                delayed = true
            }
            return delegate.execute(identifier, sql, parameters, binders)
        }
    }

    private companion object {
        const val BUNDLED_SCHEDULER_NAME = "MeeseeksScheduler"
        const val QUARTZ_DATABASE = "quartz-scheduler.db"
        val TIMEOUT = 15.seconds
    }
}
