package demo

fun main() {
    val counter = Counter()
    counter.hit()
    counter.reset()
    println(counter.total())
}

class Counter {
    private var total = 0

    /** When it was last hit. */
    var lastHit: Long = 0L

    var hits = 0

    var label: String = initialLabel()

    var mode = Mode.IDLE

    // How often it was hit.
    var visits = 0

    fun hit() {
        total++
        hits++
        this.hits += 1
        lastHit = System.nanoTime()
        mode = Mode.BUSY
        visits++
        this.visits += 2
        listOf(1).forEach { hits = it }
    }

    fun reset() {
        label = "reset"
        mode = Mode.IDLE
    }

    fun total(): Int = total
}

enum class Mode { IDLE, BUSY }

fun initialLabel(): String = "new"
