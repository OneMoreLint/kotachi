package demo.core

// Not reported: the core module owns the interface, the app module implements it.
interface Storage {
    fun load(key: String): String?
}

class Service(private val storage: Storage) {
    fun greet(key: String): String = "hello, " + (storage.load(key) ?: "nobody")
}
