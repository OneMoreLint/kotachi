package demo

import kotlin.test.Test
import kotlin.test.assertEquals

class ConfigTest {
    @Test
    fun defaults() {
        assertEquals(3, loadConfig().retries)
    }
}
