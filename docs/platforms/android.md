# Android Integration

## Requirements

- AndroidX WorkManager available in your app
- Application-level `WorkManager` configuration using `MeeseeksWorkerFactory`
- The default WorkManager initializer removed from the app manifest

## Initialize in `Application`

```kotlin
class App : Application(), Configuration.Provider {
    private val bgTaskManager by lazy {
        Meeseeks.initialize(applicationContext) {
            minBackoff(20.seconds)
            maxRetryCount(3)
            maxParallelTasks(5)
            allowExpedited()

            register<SyncPayload> { SyncWorker(applicationContext) }
            register<RefreshPayload> { RefreshWorker(applicationContext) }
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(
                object : androidx.work.WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker? =
                        MeeseeksWorkerFactory(bgTaskManager)
                            .createWorker(appContext, workerClassName, workerParameters)
                },
            )
            .build()
}
```

`Meeseeks.initialize` calls `WorkManager.getInstance`, which reads `workManagerConfiguration` if
WorkManager isn't initialized yet. Don't read `bgTaskManager` while you build that configuration,
because the two calls then repeat until the stack overflows. The worker factory above reads
`bgTaskManager` only when WorkManager creates a worker.

If your app has its own worker factory, add it and the factory above to a `DelegatingWorkerFactory`.
Don't add `MeeseeksWorkerFactory(bgTaskManager)` directly, because that reads `bgTaskManager` too early.

## Remove the default WorkManager initializer

If the default initializer runs, WorkManager ignores `workManagerConfiguration` and creates the
Meeseeks worker without its dependencies. The worker then retries and never runs your task.

In `AndroidManifest.xml`, put this entry inside `<application>`, and declare
`xmlns:tools="http://schemas.android.com/tools"` on `<manifest>`:

```xml
<provider
    android:name="androidx.startup.InitializationProvider"
    android:authorities="${applicationId}.androidx-startup"
    tools:node="merge">
    <meta-data
        android:name="androidx.work.WorkManagerInitializer"
        tools:node="remove" />
</provider>
```

## Common pitfalls

- `WorkManager is not initialized`:
  - ensure your `Application` implements `Configuration.Provider` as shown above
  - don't enable the default WorkManager initializer, which the exception also suggests, because Meeseeks tasks then never run
- `StackOverflowError` in `Meeseeks.initialize`:
  - read `bgTaskManager` inside `createWorker`, not while you build `workManagerConfiguration`
- `Worker attempting to run before Meeseeks initialization` in the log, and tasks never run:
  - remove the default WorkManager initializer from the manifest
  - if your app has its own worker factory, ensure that `workManagerConfiguration` also includes the Meeseeks factory shown above
- Unexpected retries:
  - Meeseeks owns retry policy; WorkManager internal retries are intentionally avoided by worker completion behavior

## Constraint behavior

Android supports all preconditions:

- `requiresNetwork`
- `requiresCharging`
- `requiresBatteryNotLow`

See `docs/capabilities.md` for the full cross-platform matrix.
