package demo

class Tracker {
    // Reported: assigned on every call, never read.
    var lastEvent: String? = null

    // Not reported: read below.
    var count = 0

    fun record(event: String) {
        lastEvent = event
        count++
        if (count > 100) {
            println("busy")
        }
    }
}

object Session {
    // Not reported: main reads it.
    var current: String = "guest"
}

class Counter {
    // Reported: `+=` reads only to assign.
    private var hits = 0

    fun hit() {
        hits += 1
    }
}

// Reported: `x` is assigned; only `y` is read.
class Point(var x: Int, var y: Int)
