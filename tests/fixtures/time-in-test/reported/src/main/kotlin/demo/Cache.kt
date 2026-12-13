package demo

import java.time.Clock
import java.time.Instant

class Cache(private val clock: Clock = Clock.systemUTC(), private val ttlMillis: Long = 10) {
    private val entries = LinkedHashMap<String, Instant>()

    fun put(key: String) {
        entries[key] = Instant.now(clock)
    }

    fun get(key: String): String? {
        val stored = entries[key] ?: return null
        return if (Instant.now(clock).toEpochMilli() - stored.toEpochMilli() > ttlMillis) null else key
    }
}

/** Calls back into whatever loads the value; tests pass a slow fake. */
class Loader(private val fetch: () -> String) {
    fun load(): String = fetch()
}

fun main() {
    println(Loader { "x" }.load())
    val cache = Cache()
    cache.put("a")
    println(cache.get("a"))
}
