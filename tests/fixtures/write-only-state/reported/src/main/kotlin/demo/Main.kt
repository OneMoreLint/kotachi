package demo

fun main() {
    val tracker = Tracker()
    tracker.record("start")
    tracker.record("stop")

    println(Session.current)
    Session.current = "admin"

    val counter = Counter()
    counter.hit()

    val point = Point(1, 2)
    point.x = 5
    println(point.y)
}
