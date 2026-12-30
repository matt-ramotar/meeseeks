package dev.mattramotar.meeseeks.runtime.internal

import dev.mattramotar.meeseeks.runtime.AppContext
import dev.mattramotar.meeseeks.runtime.BGTaskManager
import dev.mattramotar.meeseeks.runtime.BGTaskManagerConfig
import dev.mattramotar.meeseeks.runtime.db.MeeseeksDatabase
import dev.mattramotar.meeseeks.runtime.internal.db.QuartzConfigLoader
import dev.mattramotar.meeseeks.runtime.internal.db.QuartzDatabaseInitializer
import dev.mattramotar.meeseeks.runtime.internal.db.QuartzProps
import kotlinx.serialization.json.Json
import org.quartz.impl.StdSchedulerFactory
import java.nio.file.Paths

internal actual class BGTaskManagerFactory {
    actual fun create(
        context: AppContext,
        database: MeeseeksDatabase,
        registry: WorkerRegistry,
        json: Json,
        config: BGTaskManagerConfig
    ): BGTaskManager {
        val props = QuartzConfigLoader.load()

        val jdbcUrl = normalizeSqliteUrl(QuartzProps.jdbcUrlFromQuartzProps(props))

        QuartzProps.setJdbcUrl(props, jdbcUrl)
        QuartzProps.applySqliteDefaults(props)
        QuartzProps.assertNoMismatchedSystemProperty(jdbcUrl)
        QuartzDatabaseInitializer.initialize(jdbcUrl)

        val scheduler = StdSchedulerFactory(props).scheduler

        val dependencies = MeeseeksDependencies(database, registry, config, context)
        scheduler.context[BGTaskQuartzJob.CTX_MEESEEKS_DEPS] = dependencies

        val workRequestFactory = WorkRequestFactory()
        val taskScheduler = TaskScheduler(scheduler)
        val taskRescheduler = TaskRescheduler(database, taskScheduler, workRequestFactory, config, registry)

        return RealBGTaskManager(
            database = database,
            workRequestFactory = workRequestFactory,
            taskScheduler = taskScheduler,
            taskRescheduler = taskRescheduler,
            registry = registry,
            config = config,
            constraintCapabilities = ConstraintCapabilities.JVM,
            appContext = context,
            telemetry = config.telemetry,
            startPlatformScheduler = {
                taskScheduler.deleteFinishedJobs {
                    database.taskSpecQueries.selectActiveIds().executeAsList().toSet()
                }
                scheduler.start()
            },
        )
    }

    private fun normalizeSqliteUrl(url: String): String {
        val prefix = "jdbc:sqlite:"
        if (!url.startsWith(prefix)) return url
        val pathPart = url.removePrefix(prefix)
        if (pathPart == ":memory:") return url
        val questionMarkIndex = pathPart.indexOf('?')
        val (path, queryParams) = if (questionMarkIndex != -1) {
            pathPart.take(questionMarkIndex) to pathPart.substring(questionMarkIndex)
        } else {
            pathPart to ""
        }
        if (Paths.get(path).isAbsolute) return url
        val absolutePath = Paths.get(path).toAbsolutePath().toString()
        return prefix + absolutePath + queryParams
    }
}