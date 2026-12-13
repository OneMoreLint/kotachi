package demo.app

import demo.core.ByteHandler
import demo.core.Handler
import demo.core.label
import demo.core.over
import demo.util.helper
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Event(val id: Int, val name: String)

interface Plugin {
    fun name(): String
}

class MyPlugin : Plugin {
    override fun name(): String = "mine"
}

fun main() {
    val handler: Handler<Byte> = ByteHandler()
    println(handler.handle(1))
    println(handler)
    println(over(41))
    println(helper())
    println(demo.core.Labelled("x").label)
    println(demo.core.Users.ddl())
    println(demo.core.first() + demo.core.second())
    println(demo.core.NamedThing.label() + demo.core.SizedThing.label())
    println(demo.core.Mode.FAST.speed())
    println(Json.encodeToString(Event.serializer(), Event(1, "start")))
}
