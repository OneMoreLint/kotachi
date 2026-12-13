package demo

import kotlin.test.Test
import kotlin.test.assertEquals

class GreetingTest {
    @Test
    fun greets() {
        assertEquals("hello, you", greet("you"))
        assertEquals("  ab", Formatter().pad("ab", 4))
    }
}
