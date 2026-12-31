# Changelog

All notable changes to Meeseeks are documented in this file.

This project follows semantic versioning.

## [Unreleased]

## [1.2.0] - 2026-12-31

### Added

- `maxFinishedTasks(count)` in `Meeseeks.initialize { }` sets how many finished tasks stay in the database. The default is 1,000 (#86).

### Changed

- `TaskHandle.await()` throws `IllegalStateException` if Meeseeks already deleted the finished task. Before, no finished task was ever deleted (#86).

### Fixed

- The database grew without limit, because Meeseeks kept every finished task and its events. It now deletes the tasks that finished first once more than `maxFinishedTasks` tasks are finished. A periodic task also added one log entry for every run. Meeseeks now keeps the newest 20 of these entries for each task (#86).
- JVM: the Quartz database grew without limit too, because Quartz kept the job of every finished task. Quartz now deletes a job when its task finishes, and `Meeseeks.initialize` deletes the jobs that earlier versions left behind (#86).
- JVM: `cancel()` and `reschedule()` could throw `SchedulerException: Unable to unschedule trigger` when another thread changed the same Quartz job. Meeseeks itself does this in the background after `Meeseeks.initialize`, when it reschedules pending tasks. That background work could throw the same exception, uncaught (#86, [MobileNativeFoundation/Store#891](https://github.com/MobileNativeFoundation/Store/issues/891)).
- `reschedule()` right after `Meeseeks.initialize` could lose the new schedule, because Meeseeks stored the previous one again in the background (#86).
- One pending task that can't be rescheduled at startup no longer stops the rescheduling of the others (#86).
- Android: the setup in `docs/platforms/android.md` and the sample app didn't work. With the default WorkManager initializer, tasks never ran. Without it, `Meeseeks.initialize` overflowed the stack. This fix changes only the documentation and the sample app (#85).

### Migration notes

- The first start after the update deletes, in the background, all finished tasks except the 1,000 that finished last. After that, `getTaskStatus()` returns `null` for a deleted task, `listTasks()` and `replayTerminalEvents()` leave it out, and `reschedule()` throws `IllegalStateException`. If more than 1,000 tasks can finish between two replays in your app, set a larger `maxFinishedTasks`.
- `observeStatus()` emits `null` for a deleted task. `TaskHandle.observe()` emits nothing for it, so code that waits there for the finished status waits forever. `TaskHandle.await()` throws instead.
- JVM: the first `Meeseeks.initialize` after the update also deletes the Quartz jobs of finished tasks before it returns. In tests, the whole call took at most 0.6 seconds with 10,000 jobs, and from 2 to 5 seconds with 100,000.
- Android: if your app uses the earlier setup, copy the new worker factory from `docs/platforms/android.md` and remove the default WorkManager initializer.

## [1.1.2] - 2026-12-21

### Fixed

- JVM: scheduled tasks never ran on the default configuration. Quartz read job data with `ResultSet.getBlob`, which the SQLite driver doesn't implement, so every trigger failed before its worker started. Once a task was more than 60 seconds overdue, the next `Meeseeks.initialize` threw `SchedulerConfigException`. Meeseeks now uses a Quartz delegate that works with SQLite. It also makes Quartz take one lock for every write, which prevents `SQLITE_BUSY` errors when several tasks run at once (#83).
- JVM: startup had three defects that affected apps with a custom Quartz configuration, where tasks could run (#83):
  - A task whose process died during an attempt stayed pending forever, because Meeseeks treated the leftover Quartz job as scheduled work. Meeseeks now schedules the task again.
  - A task that ran during startup could lose its result and then stay pending forever. Meeseeks now finishes recovering interrupted tasks before Quartz starts.
  - A task scheduled during startup could get two triggers, and a periodic task could then run twice per interval. Each task now has at most one trigger.
- One task with a payload that can't be decoded no longer breaks the others. This happens when an app update removes a worker that still has tasks in the database. `listTasks()` threw `IllegalArgumentException`, and startup rescheduling failed with an uncaught exception before it reached the remaining tasks (#83).
- `cancel()` and `reschedule()` now work for a task with a payload that can't be decoded. Cancelling one doesn't send `TelemetryEvent.TaskCancelled`, because that event includes the payload (#83).

### Migration notes

- `listTasks()` skips tasks with a payload that can't be decoded. They stay in the database, `getTaskStatus()` still reports them, and they can run once the app registers their worker again. To remove one, call `cancel()` with its ID.
- JVM: tasks that 1.1.1 accepted but never ran start after the upgrade. Cancel any that you no longer want.
- JVM: if your app has its own `quartz.properties` for SQLite that names `StdJDBCDelegate`, Meeseeks replaces that delegate, because it can't read job data from SQLite.

## [1.1.1] - 2026-08-17

### Fixed

- JVM: `Meeseeks.initialize` threw a deterministic `NullPointerException` in `BGTaskManagerFactory.create`. The Quartz config lookup resolved `javaClass.classLoader` against the `Properties().apply { }` receiver — `java.util.Properties` is bootstrap-loaded, so its classloader is `null`. The lookup now resolves against the factory's own classloader and the thread context classloader (issue #80, #81).
- JVM: the default `quartz.properties` never shipped in the runtime jar — it lived in `src/main/resources`, which is not a Kotlin Multiplatform source set. The defaults are now packaged under `dev/mattramotar/meeseeks/runtime/internal/quartz/quartz.properties`, so `Meeseeks.initialize` completes on a stock classpath. A host application can still override the defaults by placing `quartz.properties` at the root of its classpath (issue #80, #81).
- `cancel()`/`cancelAll()` now win over in-flight task attempts: `cancelAll()` cancels `RUNNING` tasks (not only `ENQUEUED`), and `TaskExecutor` discards the attempt's outcome if a cancellation landed mid-run — no Success-after-Cancelled events, no resurrection after restart, and no retry or periodic re-enqueue of a cancelled task (#79).

### Migration notes

- 1.1.0 documented that cancelling mid-flight could still log a second terminal event. That race is closed: a mid-attempt cancellation is now the sole terminal outcome.

## [1.1.0] - 2026-06-11

### Added

- Durable terminal event replay API: `TaskEvent`, `TaskEventOutcome` (`Success`/`Failure`/`Cancelled`), `TaskEventReplay`, and `BGTaskManager` extensions `replayTerminalEvents(sinceEventId)`, `getTaskEvents(taskId)`, and `observeTaskEvents(taskId)`. Terminal outcomes are written as immutable facts at log time, so cursor-based replay survives process and app death. Delivery is at-least-once; handlers must be idempotent (#73).
- `TaskResult.Type.Cancelled`: cancellations are now persisted as durable terminal events. Consumers with an exhaustive `when` over `TaskResult.Type` need a new branch (source-level; binary compatible) (#73).
- Checkpoint persistence for resumable workers: `CheckpointedWorker` abstract class (extends `Worker`), `CheckpointStore` with suspend `read`/`write`/`clear`/`clearAll`, reified helpers, and `DEFAULT_KEY`, plus `CheckpointDecodeException` and `CheckpointIncompatibleException`. Checkpoints are retained across retries and transient failures and cleared on success, permanent failure, and cancellation (#76).
- DB migration 3: normalizes legacy unquoted `TaskResult.Type` rows, rewrites historical periodic successes to `SuccessAndScheduledNext`, and adds a `taskId` index on `taskLogEntity` (#73).
- DB migration 4: new `taskCheckpointEntity` table with composite primary key `(task_id, checkpoint_key)` and `ON DELETE CASCADE` to `taskSpec` (#76).
- Real SQLDelight migration verification: `schemaOutputDirectory` plus committed schema snapshots make `verifyCommonMainMeeseeksDatabaseMigration` test migrations against the previous schema instead of passing trivially (#73).
- Documentation: `docs/completion-replay.md` (startup cursor replay, task-scoped replay, outcome handling, platform caveats) (#74); `docs/checkpoint-api-contract.md` (checkpoint lifecycle, persistence identity, cleanup, serialization, SQL shape, edge cases) (#75); `docs/checkpoint-verification.md` (kill/resume verification model, platform limits, idempotent checkpoint placement) (#77).
- Sample: `SyncTaskManager.replayMissedCompletions` copyable startup replay helper (#74).

### Changed

- `cancel()`/`cancelAll()` now use a guarded `cancelTaskIfActive` UPDATE: cancelling an already-terminal task is a no-op — no duplicate `Cancelled` events, and a completed task keeps its terminal outcome instead of flipping to cancelled (#73).
- Periodic per-run successes are now logged as `SuccessAndScheduledNext`, never `Success`; only one-time successes log terminal `Success`. Migration 3 rewrites historical rows the same way, so pre-upgrade data cannot surface phantom terminal events (#73).

### Fixed

- JVM Quartz `TaskScheduler` check-then-act race: `KEEP` keeps the existing job instead of throwing `ObjectAlreadyExistsException` when the startup rescheduler races `schedule()`, and `REPLACE` stores atomically (#73).

### Migration notes

- Migrations 3 and 4 run automatically on first database open after upgrade. Migration 3 rewrites existing `taskLogEntity` rows and is one-way; downgrading after upgrade is not supported.
- Code that relied on `cancel()` overriding a finished task's status will now observe the preserved terminal outcome.
- Replay delivery is at-least-once; cancelling mid-flight cannot stop an in-progress attempt, which may still log a second terminal event.

## [1.0.2] - 2026-02-28

### Fixed

- Migrated runtime timestamping from `kotlinx.datetime.Clock` to `kotlin.time.Clock` and removed the `kotlinx-datetime` runtime dependency (`3334f22af6440bbded956fcc5b809f45eed4aadd`, #67).

## [1.0.1] - 2026-02-20

### Fixed

- Resolved iOS crash when logging task results by replacing `TaskResult.Type` serializer lookup in `TaskResultAdapter` with string-based encoding/decoding and compatibility handling for both JSON-quoted and plain stored values (issue #64).

## [1.0.0] - 2026-02-17

### Added

- Enforced KLib ABI validation in `:runtime` via `klibApiCheck`.
- Release workflow verification gate before Maven Central publish.
- Stable API surface and compatibility statement in docs.

### Changed

- `VERSION_NAME` and published coordinates moved from snapshot to `1.0.0`.
- Runtime module now uses strict explicit API mode.
- Preflight checks now validate real Android SDK component availability.
- `CHROME_BIN` preflight behavior is adaptive: warning when unset, hard failure only for invalid explicit paths.

### Fixed

- Removed internal `WorkerRegistration` leakage from public inline API signatures.
- iOS reschedule aggregation no longer forces both network and charging preconditions when only one is required.
- Removed unstable Kotlin compiler flag `-XXLanguage:+ImplicitSignedToUnsignedIntegerConversion`.
- Sample placeholder TODOs replaced with minimal working sample types.

## Release Notes Process

When preparing a release:

1. Move relevant entries from `Unreleased` into a new version section.
2. Keep entries grouped by `Added`, `Changed`, `Fixed`, `Removed`, `Security`.
3. Include concise migration notes when behavior changes are not backward compatible.
4. Link PRs/issues where possible.

Release notes template:

```markdown
## [<version>] - <yyyy-mm-dd>

### Added
- ...

### Changed
- ...

### Fixed
- ...

### Removed
- ...

### Security
- ...
```
