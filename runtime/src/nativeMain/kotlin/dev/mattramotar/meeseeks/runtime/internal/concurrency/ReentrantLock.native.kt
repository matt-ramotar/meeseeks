package dev.mattramotar.meeseeks.runtime.internal.concurrency

import platform.Foundation.NSRecursiveLock

internal actual class ReentrantLock {
    private val delegate = NSRecursiveLock()

    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}
