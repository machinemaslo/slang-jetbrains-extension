package slanglsp.build.engine

import com.intellij.testFramework.TestApplicationManager
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(15)
internal class CompilerQueueTest {
    @Test
    fun expiredChecksLeaveTheOwnerAndOtherWaitersAlone() {
        TestApplicationManager.getInstance()
        val queue = CompilerQueue<String>()
        val pool = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(1)
        val expire = CountDownLatch(1)
        try {
            lateinit var other: Future<String>
            val owner = queue.run(CompilerPriority.USER, null, 0, {}) {
                val timed = pool.submit<String> {
                    queue.run(CompilerPriority.LIVE, "same", 1, {
                        ready.countDown()
                        if (expire.count == 0L) throw IOException("expired")
                    }) { error("Expired work ran") }
                }
                assertTrue(ready.await(2, TimeUnit.SECONDS))
                val joined = CountDownLatch(1)
                other = pool.submit<String> {
                    queue.run(CompilerPriority.USER, "same", 1, joined::countDown) { "complete" }
                }
                assertTrue(joined.await(2, TimeUnit.SECONDS))
                expire.countDown()
                val failure = assertThrows(ExecutionException::class.java) {
                    timed.get(2, TimeUnit.SECONDS)
                }
                assertEquals("expired", failure.cause?.message)
                assertFalse(other.isDone)
                "owner"
            }
            assertEquals("owner", owner)
            assertEquals("complete", other.get(2, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sharesPendingChecksAndBoundsPriorityInversion() {
        TestApplicationManager.getInstance()
        val queue = CompilerQueue<String>()
        val order = mutableListOf<String>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newCachedThreadPool()
        try {
            val first = pool.submit<String> {
                queue.run(CompilerPriority.USER, null, 0, {}) {
                    entered.countDown()
                    release.await()
                    "first"
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fun submit(name: String, priority: CompilerPriority) = CountDownLatch(1).let { ready ->
                pool.submit<String> {
                    queue.run(priority, name, 1, ready::countDown) {
                        order.add(name)
                        name
                    }
                }.also { assertTrue(ready.await(2, TimeUnit.SECONDS)) }
            }
            val background = submit("index", CompilerPriority.BACKGROUND)
            val shared = submit("same", CompilerPriority.BACKGROUND)
            val manual = submit("manual", CompilerPriority.USER)
            val promoted = submit("same", CompilerPriority.LIVE)
            val live = List(10) { submit("live$it", CompilerPriority.LIVE) }
            assertThrows(IOException::class.java) {
                queue.run(CompilerPriority.USER, null, 129L shl 20, {}) { error("oversized") }
            }
            release.countDown()
            assertEquals("first", first.get())
            assertEquals("same", shared.get())
            assertEquals("same", promoted.get())
            assertEquals("index", background.get())
            assertEquals("manual", manual.get())
            live.forEach { it.get() }
            assertEquals("same", order.first())
            assertEquals(1, order.count { it == "same" })
            assertEquals("index", order[8])
            assertEquals("manual", order[9])
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
