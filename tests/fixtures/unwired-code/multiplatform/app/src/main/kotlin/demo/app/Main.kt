package demo.app

import demo.shared.greeting
import demo.shared.platformName

fun main() {
    println(greeting())
    println(platformName())
    println(demo.shared.stamp())
    println(demo.shared.lines("a", "b"))
}
