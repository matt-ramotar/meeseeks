package dev.mattramotar.meeseeks.runtime.internal

import dev.mattramotar.meeseeks.runtime.BGTaskManagerConfig
import dev.mattramotar.meeseeks.runtime.TaskPayload
import dev.mattramotar.meeseeks.runtime.TaskRequest
import dev.mattramotar.meeseeks.runtime.TaskSchedule
import org.quartz.Scheduler
import org.quartz.impl.StdSchedulerFactory
import java.util.Properties
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

/**
 * The startup rescheduler, `schedule()`, `cancel()` and `cancelAll()` can change
 * the same Quartz job at the same time.
 */
class ConcurrentCancellationJvmTest {

    private object TestPayload : TaskPayload

    private val scheduler: Scheduler = StdSchedulerFactory(
        Properties().apply {
            put("org.quartz.scheduler.instanceName", "meeseeks-test-${UUID.randomUUID()}")
            put("org.quartz.threadPool.class", "org.quartz.simpl.SimpleThreadPool")
            put("org.quartz.threadPool.threadCount", "1")
            put("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore")
        }
    ).scheduler
    private val taskScheduler = TaskScheduler(scheduler)
    private val request = TaskRequest(TestPayload, schedule = TaskSchedule.OneTime(1.hours))
    private val executor = Executors.newFixedThreadPool(2)

    @AfterTest
    fun tearDown() {
        executor.shutdownNow()
        scheduler.shutdown(true)
    }

    @Test
    fun cancellingATaskTwiceDoesNotThrow() = race({ cancel(it) }, { cancel(it) })

    @Test
    fun cancellingATaskThatIsBeingReplacedDoesNotThrow() = race({ schedule(it) }, { cancel(it) })

    @Test
    fun replacingATaskTwiceDoesNotThrow() = race({ schedule(it) }, { schedule(it) })

    private fun race(first: (taskId: String) -> Unit, second: (taskId: String) -> Unit) {
        val failures = (1..ROUNDS).flatMap { round ->
            val taskId = "task-$round"
            schedule(taskId)
            val barrier = CyclicBarrier(2)
            listOf(first, second)
                .map { action ->
                    executor.submit(
                        Callable {
                            barrier.await()
                            runCatching { action(taskId) }.exceptionOrNull()
                        }
                    )
                }
                .mapNotNull { it.get(10, TimeUnit.SECONDS) }
        }

        assertEquals(emptyList(), failures.map { it.message })
    }

    private fun schedule(taskId: String) {
        val workRequest = WorkRequestFactory().createWorkRequest(taskId, request, BGTaskManagerConfig())
        taskScheduler.scheduleTask(taskId, request, workRequest, ExistingWorkPolicy.REPLACE)
    }

    private fun cancel(taskId: String) {
        taskScheduler.cancelUniqueWork(
            WorkRequestFactory.uniqueWorkNameFor(taskId, request.schedule),
            request.schedule,
        )
    }

    private companion object {
        const val ROUNDS = 2_000
    }
}
