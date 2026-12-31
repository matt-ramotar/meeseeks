package dev.mattramotar.meeseeks.runtime.internal

import dev.mattramotar.meeseeks.runtime.TaskRequest
import dev.mattramotar.meeseeks.runtime.TaskSchedule
import dev.mattramotar.meeseeks.runtime.internal.WorkRequestFactory.Companion.JOB_GROUP
import org.quartz.JobKey
import org.quartz.ObjectAlreadyExistsException
import org.quartz.Scheduler
import org.quartz.Trigger.TriggerState
import org.quartz.impl.matchers.GroupMatcher

internal actual class TaskScheduler(
    private val scheduler: Scheduler
) {

    actual fun scheduleTask(
        taskId: String,
        task: TaskRequest,
        workRequest: WorkRequest,
        existingWorkPolicy: ExistingWorkPolicy
    ) {
        val jobDetail = workRequest.jobDetail
        val triggers = workRequest.triggers
        val jobKey = jobDetail.key

        val jobAlreadyExists = scheduler.checkExists(jobKey)

        when (existingWorkPolicy) {
            ExistingWorkPolicy.REPLACE -> {
                if (jobAlreadyExists) {
                    deleteJob(jobKey)
                }
                // replace = true keeps the store atomic when another path
                // stores the same unique work between deleteJob and this call.
                scheduler.scheduleJob(jobDetail, triggers.toSet(), true)
            }

            ExistingWorkPolicy.KEEP -> {
                if (!jobAlreadyExists) {
                    try {
                        scheduler.scheduleJob(jobDetail, triggers.toSet(), false)
                    } catch (_: ObjectAlreadyExistsException) {
                        // Another path (e.g. the startup rescheduler) stored the
                        // same unique work between checkExists and scheduleJob.
                        // KEEP semantics: the existing job wins.
                    }
                }
            }
        }
    }

    actual fun isScheduled(taskId: String, taskSchedule: TaskSchedule): Boolean {
        val jobKey = JobKey(
            WorkRequestFactory.uniqueWorkNameFor(taskId, taskSchedule),
            JOB_GROUP
        )
        return hasLiveTrigger(jobKey) || isExecuting(jobKey)
    }

    /**
     * A job can exist without a trigger that can still fire. For example, the
     * process can die during an attempt, and earlier versions stored durable
     * jobs. Only a trigger that can still fire means that the task is scheduled.
     */
    private fun hasLiveTrigger(jobKey: JobKey): Boolean {
        return scheduler.getTriggersOfJob(jobKey).any { trigger ->
            when (scheduler.getTriggerState(trigger.key)) {
                TriggerState.NORMAL, TriggerState.BLOCKED, TriggerState.PAUSED -> true
                TriggerState.NONE, TriggerState.COMPLETE, TriggerState.ERROR, null -> false
            }
        }
    }

    /** A running job schedules its own next activation when the attempt ends. */
    private fun isExecuting(jobKey: JobKey): Boolean {
        return scheduler.currentlyExecutingJobs.any { it.jobDetail.key == jobKey }
    }

    actual fun cancelWorkById(schedulerId: String, taskSchedule: TaskSchedule) {
        deleteJob(JobKey(schedulerId, JOB_GROUP))
    }

    actual fun cancelUniqueWork(uniqueWorkName: String, taskSchedule: TaskSchedule) {
        deleteJob(JobKey(uniqueWorkName, JOB_GROUP))
    }

    actual fun cancelAllWorkByTag(tag: String) {
        val jobKeys = scheduler.getJobKeys(GroupMatcher.jobGroupEquals(tag))
        scheduler.deleteJobs(jobKeys.toList())
    }

    /**
     * [Scheduler.deleteJob] reads the job's triggers first and then removes them
     * one by one. It throws when another thread, or Quartz itself, removes one in
     * between. [Scheduler.deleteJobs] removes everything under one lock.
     */
    private fun deleteJob(jobKey: JobKey) {
        scheduler.deleteJobs(listOf(jobKey))
    }

    /**
     * Deletes the jobs of tasks that are not in [activeTaskIds]. Earlier versions
     * stored durable jobs, which Quartz keeps after their task finishes.
     *
     * [activeTaskIds] runs after the jobs are read. A task is in the database
     * before its job is stored, so a task scheduled meanwhile keeps its job.
     */
    fun deleteFinishedJobs(activeTaskIds: () -> Set<String>) {
        val jobKeys = scheduler.getJobKeys(GroupMatcher.jobGroupEquals(JOB_GROUP))
        if (jobKeys.isEmpty()) return

        val activeJobNames = activeTaskIds().mapTo(mutableSetOf(), WorkRequestFactory::uniqueWorkNameFor)
        val finished = jobKeys.filter { it.name !in activeJobNames }
        if (finished.isNotEmpty()) {
            scheduler.deleteJobs(finished)
        }
    }
}
