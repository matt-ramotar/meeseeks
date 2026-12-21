package dev.mattramotar.meeseeks.runtime.internal

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.mattramotar.meeseeks.runtime.AppContext
import dev.mattramotar.meeseeks.runtime.BGTaskManagerConfig
import dev.mattramotar.meeseeks.runtime.RuntimeContext
import dev.mattramotar.meeseeks.runtime.TaskPayload
import dev.mattramotar.meeseeks.runtime.TaskRequest
import dev.mattramotar.meeseeks.runtime.TaskResult
import dev.mattramotar.meeseeks.runtime.TaskSchedule
import dev.mattramotar.meeseeks.runtime.TaskStatus
import dev.mattramotar.meeseeks.runtime.Worker
import dev.mattramotar.meeseeks.runtime.WorkerFactory
import dev.mattramotar.meeseeks.runtime.db.MeeseeksDatabase
import dev.mattramotar.meeseeks.runtime.internal.db.adapters.taskLogEntityAdapter
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.quartz.Scheduler
import org.quartz.impl.StdSchedulerFactory
import java.util.Properties
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * An app update can remove a worker whose tasks are still in the database.
 * Those rows cannot be decoded, and they must not break the tasks that can.
 */
@OptIn(ExperimentalSerializationApi::class)
class UndecodablePayloadJvmTest {

    @Serializable
    private data class CurrentPayload(val value: String) : TaskPayload

    @Serializable
    private data class RemovedPayload(val value: String) : TaskPayload

    private object TestAppContext : AppContext()

    private val schedulers = mutableListOf<Scheduler>()
    private val config = BGTaskManagerConfig(orphanedTaskWatchdogInterval = Duration.ZERO)
    private val json = Json

    private val currentWorker = registration<CurrentPayload>(CurrentPayload.serializer())
    private val removedWorker = registration<RemovedPayload>(RemovedPayload.serializer())
    private val oldRegistry = WorkerRegistry(
        mapOf(CurrentPayload::class to currentWorker, RemovedPayload::class to removedWorker),
        json,
    )
    private val newRegistry = WorkerRegistry(mapOf(CurrentPayload::class to currentWorker), json)

    @AfterTest
    fun tearDown() {
        schedulers.forEach { it.shutdown(true) }
        schedulers.clear()
    }

    @Test
    fun listTasksSkipsTasksWithAnUnregisteredPayloadType() = runTest {
        val database = createDatabase()
        val before = createManager(database, oldRegistry)
        val removed = before.schedule(TaskRequest(RemovedPayload("removed"), schedule = inOneHour))
        val current = before.schedule(TaskRequest(CurrentPayload("current"), schedule = inOneHour))

        val after = createManager(database, newRegistry)

        assertEquals(listOf(current), after.listTasks().map { it.id })
        assertEquals(TaskStatus.Pending, after.getTaskStatus(removed))
    }

    @Test
    fun startupReschedulesTheRemainingTasks() = runTest {
        val database = createDatabase()
        val before = createManager(database, oldRegistry)
        // The rescheduler visits the earliest task first.
        val removed = before.schedule(TaskRequest(RemovedPayload("removed")))
        val current = before.schedule(TaskRequest(CurrentPayload("current"), schedule = inOneHour))

        createManager(database, newRegistry)

        val scheduler = TaskScheduler(schedulers.last())
        assertTrue(scheduler.isScheduled(current.value, inOneHour))
        assertFalse(scheduler.isScheduled(removed.value, TaskSchedule.OneTime()))
    }

    @Test
    fun reschedulePendingTasksSkipsTheUndecodableTask() = runTest {
        val database = createDatabase()
        val before = createManager(database, oldRegistry)
        val removed = before.schedule(TaskRequest(RemovedPayload("removed")))
        val current = before.schedule(TaskRequest(CurrentPayload("current"), schedule = inOneHour))
        val after = createManager(database, newRegistry)
        TaskScheduler(schedulers.last()).cancelAllWorkByTag(WorkRequestFactory.WORK_REQUEST_TAG)
        listOf(removed, current).forEach {
            database.taskSpecQueries.updatePlatformId(null, Timestamp.now(), it.value)
        }

        after.reschedulePendingTasks()

        assertTrue(TaskScheduler(schedulers.last()).isScheduled(current.value, inOneHour))
    }

    @Test
    fun undecodableTaskCanBeCancelled() = runTest {
        val database = createDatabase()
        val taskId = createManager(database, oldRegistry)
            .schedule(TaskRequest(RemovedPayload("removed"), schedule = inOneHour))
        val after = createManager(database, newRegistry)

        after.cancel(taskId)

        assertEquals(TaskStatus.Finished.Cancelled, after.getTaskStatus(taskId))
    }

    @Test
    fun undecodableTaskCanBeReplacedWithARegisteredPayload() = runTest {
        val database = createDatabase()
        val taskId = createManager(database, oldRegistry)
            .schedule(TaskRequest(RemovedPayload("removed"), schedule = inOneHour))
        val after = createManager(database, newRegistry)

        after.reschedule(taskId, TaskRequest(CurrentPayload("replacement"), schedule = inOneHour))

        assertEquals(listOf(taskId), after.listTasks().map { it.id })
    }

    /** The task stays pending, so it runs once its worker is registered again. */
    @Test
    fun platformWakeUpLeavesTheUndecodableTaskPending() = runTest {
        val database = createDatabase()
        val taskId = createManager(database, oldRegistry)
            .schedule(TaskRequest(RemovedPayload("removed"), schedule = inOneHour))

        val result = TaskExecutor.execute(taskId.value, database, newRegistry, TestAppContext, config)

        assertEquals(TaskExecutor.ExecutionResult.Terminal.Failure, result)
        val task = database.taskSpecQueries.selectTaskById(taskId.value).executeAsOne()
        assertEquals("ENQUEUED", task.state)
        assertEquals(0L, task.run_attempt_count)

        TaskExecutor.execute(taskId.value, database, oldRegistry, TestAppContext, config)
        assertEquals("SUCCEEDED", database.taskSpecQueries.selectTaskById(taskId.value).executeAsOne().state)
    }

    private val inOneHour = TaskSchedule.OneTime(1.hours)

    private inline fun <reified T : TaskPayload> registration(serializer: KSerializer<T>) = WorkerRegistration(
        type = T::class,
        typeId = serializer.descriptor.serialName,
        serializer = serializer,
        factory = WorkerFactory<T> { appContext ->
            object : Worker<T>(appContext) {
                override suspend fun run(payload: T, context: RuntimeContext): TaskResult = TaskResult.Success
            }
        },
    )

    private fun createDatabase(): MeeseeksDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, schema = MeeseeksDatabase.Schema)
        return MeeseeksDatabase(driver, taskLogEntityAdapter(json))
    }

    private suspend fun createManager(database: MeeseeksDatabase, registry: WorkerRegistry): RealBGTaskManager {
        // The scheduler is never started, so it stores triggers without firing
        // them and the tests decide when a task runs.
        val scheduler = createInMemoryScheduler().also { schedulers += it }
        val taskScheduler = TaskScheduler(scheduler)
        val workRequestFactory = WorkRequestFactory()
        val manager = RealBGTaskManager(
            database = database,
            workRequestFactory = workRequestFactory,
            taskScheduler = taskScheduler,
            taskRescheduler = TaskRescheduler(database, taskScheduler, workRequestFactory, config, registry),
            config = config,
            registry = registry,
            constraintCapabilities = ConstraintCapabilities.JVM,
            appContext = TestAppContext,
        )
        // Startup rescheduling runs on IO threads. An exception it throws is
        // uncaught, and runTest reports it as a failure.
        manager.coroutineContext.job.children.toList().joinAll()
        return manager
    }

    private fun createInMemoryScheduler(): Scheduler {
        val properties = Properties().apply {
            put("org.quartz.scheduler.instanceName", "meeseeks-undecodable-test-${UUID.randomUUID()}")
            put("org.quartz.scheduler.instanceId", "AUTO")
            put("org.quartz.threadPool.class", "org.quartz.simpl.SimpleThreadPool")
            put("org.quartz.threadPool.threadCount", "1")
            put("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore")
        }
        return StdSchedulerFactory(properties).scheduler
    }
}
