package dev.mattramotar.meeseeks.runtime.internal.concurrency

/** JS runs on a single thread, so there is nothing to lock. */
internal actual class ReentrantLock {
    actual fun lock() = Unit
    actual fun unlock() = Unit
}
