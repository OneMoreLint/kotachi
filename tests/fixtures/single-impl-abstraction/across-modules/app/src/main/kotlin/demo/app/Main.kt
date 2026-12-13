package demo.app

import demo.core.Service
import demo.core.Storage

class MapStorage : Storage {
    override fun load(key: String): String? = mapOf("a" to "Ann")[key]
}

fun main() {
    println(Service(MapStorage()).greet("a"))
}
