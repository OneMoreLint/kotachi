package demo.core

import kotlin.test.Test
import kotlin.test.assertEquals

class CoreTest {
    @Test
    fun formats() {
        assertEquals("[test] x", formatForTest("x"))
    }
}
