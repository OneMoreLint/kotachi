package demo.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class CommonTest {
    @Test
    fun internals() {
        assertEquals(2, internalTestedOnly())
    }
}
