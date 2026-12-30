package com.dataproxy.network

import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class SnapshotTest {
    /** With toList() in place of snapshot() this throws NoSuchElementException. */
    @Test
    fun `a set emptied by another thread is copied without a crash`() {
        val set = ConcurrentHashMap.newKeySet<Int>()
        val running = AtomicBoolean(true)
        val churn = thread {
            while (running.get()) {
                set.add(1)
                set.remove(1)
            }
        }
        try {
            repeat(2_000_000) { set.snapshot() }
        } finally {
            running.set(false)
            churn.join()
        }
    }
}
