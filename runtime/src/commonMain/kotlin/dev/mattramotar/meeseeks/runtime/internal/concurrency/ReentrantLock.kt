package dev.mattramotar.meeseeks.runtime.internal.concurrency

internal expect class ReentrantLock() {
    fun lock()
    fun unlock()
}

internal inline fun <T> ReentrantLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}
