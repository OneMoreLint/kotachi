package demo

import demo.legacy.OldReport
import demo.legacy.render

fun main() {
    val store = Store()
    store.put("a")
    println(store.size())
    println(Shapes.square(2))
    println(shapes())
    println(spaced())
}

class Store {
    private val items = ArrayList<String>()

    fun put(item: String) {
        items += item
    }

    // Copies the store.
    // Nobody asked for it.
    /** A copy of this store. */
    @Deprecated("use put")
    fun copy(): Store = Store().also { it.items += items }

    fun size(): Int = items.size

    fun clear() = items.clear()
}

object Shapes {
    // region squares
    fun square(side: Int): Int = side * side

    fun cube(side: Int): Int = side * side * side // the third power
    // endregion
}

/** Only a test calls it. */
fun testedOnly(): Int = 3

interface Shape {
    val name: String

    /** Never asked for. */
    fun area(): Double
}

class Square(private val side: Double) : Shape {
    override val name: String = "square"

    override fun area(): Double = side * side
}

fun describe(shape: Shape): String = shape.name

fun shapes(): String = describe(Square(2.0))

class Spaced {

    fun deadA() = 1

    fun deadB() = 2

    fun live() = 3
}

fun spaced(): Int = Spaced().live()
