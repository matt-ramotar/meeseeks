package dev.mattramotar.meeseeks.runtime.internal.db

import org.quartz.impl.jdbcjobstore.PostgreSQLDelegate
import org.quartz.impl.jdbcjobstore.StdJDBCDelegate
import java.util.Properties

internal object QuartzProps {
    private const val JOB_STORE_DS = "org.quartz.jobStore.dataSource"
    private const val JOB_STORE_DELEGATE = "org.quartz.jobStore.driverDelegateClass"
    private const val JOB_STORE_ACQUIRE_WITHIN_LOCK = "org.quartz.jobStore.acquireTriggersWithinLock"
    private const val JOB_STORE_DOUBLE_CHECK_MISFIRE_LOCK = "org.quartz.jobStore.doubleCheckLockMisfireHandler"
    private const val DS_PREFIX = "org.quartz.dataSource"

    fun jdbcUrlFromQuartzProps(props: Properties): String {
        val dsName = props.getProperty(JOB_STORE_DS)
            ?: error("$JOB_STORE_DS not set in quartz.properties!")
        val key = "$DS_PREFIX.$dsName.URL"
        return props.getProperty(key)
            ?: error("$key not set in quartz.properties!")
    }

    fun setJdbcUrl(props: Properties, jdbcUrl: String) {
        val dsName = props.getProperty(JOB_STORE_DS)
            ?: error("$JOB_STORE_DS not set in quartz.properties!")
        props["$DS_PREFIX.$dsName.URL"] = jdbcUrl
    }

    /**
     * Adjusts the job store for SQLite, including for host overrides copied
     * from the defaults bundled with Meeseeks 1.1.1.
     *
     * - `StdJDBCDelegate` reads job data with `ResultSet.getBlob`, which the
     *   SQLite driver does not implement, so no task ever runs with it.
     *   `PostgreSQLDelegate` differs only in using `ResultSet.getBytes`.
     * - SQLite allows one writer at a time. Both locking options make every
     *   Quartz transaction that writes take the job store's lock before it
     *   reads, instead of failing with `SQLITE_BUSY`.
     */
    fun applySqliteDefaults(props: Properties) {
        if (!jdbcUrlFromQuartzProps(props).startsWith("jdbc:sqlite:")) return
        val delegate = props.getProperty(JOB_STORE_DELEGATE)
        if (delegate == null || delegate == StdJDBCDelegate::class.java.name) {
            props[JOB_STORE_DELEGATE] = PostgreSQLDelegate::class.java.name
        }
        props.putIfAbsent(JOB_STORE_ACQUIRE_WITHIN_LOCK, "true")
        props.putIfAbsent(JOB_STORE_DOUBLE_CHECK_MISFIRE_LOCK, "false")
    }

    fun assertNoMismatchedSystemProperty(jdbcUrlFromProps: String) {
        val sysProp = System.getProperty("meeseeks.quartz.jdbc") ?: return
        require(sysProp == jdbcUrlFromProps) {
            "Mismatched JDBC URLs: meeseeks.quartz.jdbc='$sysProp' vs quartz.properties='$jdbcUrlFromProps'. " +
                "Remove the system property or make them identical."
        }
    }
}