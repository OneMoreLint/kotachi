package demo

import kotlin.test.Test
import kotlin.test.assertEquals

class TrackerTest {
    @Test
    fun counts() {
        val tracker = Tracker()
        tracker.record("a")
        assertEquals(1, tracker.count)
    }
}
