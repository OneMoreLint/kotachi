package demo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.assertj.core.api.Assertions.assertThat
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CacheTest {
    // Reported: waits for real, then asserts.
    @Test
    fun expires() {
        val cache = Cache()
        cache.put("a")
        Thread.sleep(50)
        assertNull(cache.get("a"))
    }

    // Reported: asserts on a duration read from the real clock.
    @Test
    fun putIsFast() {
        val start = System.nanoTime()
        Cache().put("a")
        assertTrue(System.nanoTime() - start < 50_000_000)
    }

    // Reported: the measured duration is wrapped in another call inside the assertion.
    @Test
    fun putIsFastInSeconds() {
        val start = System.nanoTime()
        Cache().put("a")
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1))
    }

    // Reported: the reading is the argument of a call nested in the assertion.
    @Test
    fun storedBeforeNow() {
        val stored = Instant.parse("2026-01-01T00:00:00Z")
        assertTrue(stored.isBefore(Instant.now()))
    }

    // Reported: the reading goes to a fluent AssertJ assertion.
    @Test
    fun storedLongAgo() {
        val stored = Instant.parse("2026-01-01T00:00:00Z")
        assertThat(stored).isBefore(Instant.now().minus(Duration.ofDays(1)))
    }

    // The reading goes to the code under test inside a lambda; the assertion is on the exception.
    @Test
    fun rejectsTheFuture() {
        assertFailsWith<IllegalStateException> { check(Instant.now().isBefore(Instant.EPOCH)) }
    }

    // Reported: runBlocking's delay is real time.
    @Test
    fun blockingDelay() = runBlocking {
        delay(10)
        assertEquals(1, 1)
    }

    // Virtual time: delay skips ahead.
    @Test
    fun virtualDelay() = runTest {
        delay(60_000)
        assertEquals(2, 2)
    }

    // A fixed clock passed explicitly.
    @Test
    fun fixedClock() {
        val clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)
        assertEquals(Instant.now(clock), clock.instant())
    }

    // No assertion: nothing depends on the timing.
    @Test
    fun warmUp() {
        Thread.sleep(1)
    }

    // The clock is read, but not inside an assertion.
    @Test
    fun logsTime() {
        val now = System.currentTimeMillis()
        println("started at $now")
        assertEquals(3, 3)
    }

    private suspend fun waitABit(): Int {
        delay(5)
        return 1
    }

    @Test
    fun usesSuspendHelper() = runTest {
        assertEquals(1, waitABit())
    }

    // Polls the condition itself; the sleep only paces the loop.
    @Test
    fun pollsUntilDone() {
        val done = AtomicBoolean(false)
        thread { done.set(true) }
        while (!done.get()) Thread.sleep(1)
        assertTrue(done.get())
    }

    // The delay simulates slow work in a concurrent worker; the test joins it.
    @Test
    fun slowWorker() = runTest {
        val job = launch(Dispatchers.Default) { delay(5) }
        job.join()
        assertTrue(job.isCompleted)
    }

    // The sleep is in a fake handed to the code under test.
    @Test
    fun slowFetch() {
        val loader = Loader {
            Thread.sleep(1)
            "x"
        }
        assertEquals("x", loader.load())
    }
}
