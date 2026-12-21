package dev.mattramotar.meeseeks.runtime.internal.db

import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QuartzPropsTest {

    @Test
    fun bundledConfigurationUsesADelegateThatSqliteSupports() {
        val props = QuartzConfigLoader.load(contextClassLoader = null)

        QuartzProps.applySqliteDefaults(props)

        assertEquals(POSTGRESQL_DELEGATE, props.getProperty(DELEGATE))
        assertEquals("true", props.getProperty(ACQUIRE_WITHIN_LOCK))
        assertEquals("false", props.getProperty(DOUBLE_CHECK_MISFIRE_LOCK))
    }

    @Test
    fun hostOverrideWithTheStandardDelegateIsCorrected() {
        val props = hostProperties(url = "jdbc:sqlite:host.db", delegate = STANDARD_DELEGATE)

        QuartzProps.applySqliteDefaults(props)

        assertEquals(POSTGRESQL_DELEGATE, props.getProperty(DELEGATE))
    }

    @Test
    fun otherHostChoicesAreKept() {
        val props = hostProperties(url = "jdbc:sqlite:host.db", delegate = "com.example.CustomDelegate")
        props[ACQUIRE_WITHIN_LOCK] = "false"
        props[DOUBLE_CHECK_MISFIRE_LOCK] = "true"

        QuartzProps.applySqliteDefaults(props)

        assertEquals("com.example.CustomDelegate", props.getProperty(DELEGATE))
        assertEquals("false", props.getProperty(ACQUIRE_WITHIN_LOCK))
        assertEquals("true", props.getProperty(DOUBLE_CHECK_MISFIRE_LOCK))
    }

    @Test
    fun otherDatabasesAreLeftAlone() {
        val props = hostProperties(url = "jdbc:h2:mem:host", delegate = STANDARD_DELEGATE)

        QuartzProps.applySqliteDefaults(props)

        assertEquals(STANDARD_DELEGATE, props.getProperty(DELEGATE))
        assertNull(props.getProperty(ACQUIRE_WITHIN_LOCK))
    }

    private fun hostProperties(url: String, delegate: String) = Properties().apply {
        put("org.quartz.jobStore.dataSource", "host")
        put("org.quartz.dataSource.host.URL", url)
        put(DELEGATE, delegate)
    }

    private companion object {
        const val DELEGATE = "org.quartz.jobStore.driverDelegateClass"
        const val ACQUIRE_WITHIN_LOCK = "org.quartz.jobStore.acquireTriggersWithinLock"
        const val DOUBLE_CHECK_MISFIRE_LOCK = "org.quartz.jobStore.doubleCheckLockMisfireHandler"
        const val STANDARD_DELEGATE = "org.quartz.impl.jdbcjobstore.StdJDBCDelegate"
        const val POSTGRESQL_DELEGATE = "org.quartz.impl.jdbcjobstore.PostgreSQLDelegate"
    }
}
