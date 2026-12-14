package demo

import com.fasterxml.jackson.databind.ObjectMapper
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class Clock @Inject constructor() {
    fun now(): Long = 0
}

class Greeter @Inject constructor(private val clock: Clock) {
    var prefix = ""

    // Not reported: Dagger calls an injected method.
    @Inject
    fun configure() {
        prefix = ">"
    }

    fun greet(): String = "$prefix ${clock.now()}"
}

// Reported: Dagger writes a factory for it, but nothing asks for one.
@Singleton
class Cache @Inject constructor() {
    fun size(): Int = 0
}

// Not reported: Jackson reads the constructor property by reflection.
class Page(val title: String)

fun main() {
    println(Greeter(Clock()).greet())
    println(ObjectMapper().writeValueAsString(Page("home")))
}
