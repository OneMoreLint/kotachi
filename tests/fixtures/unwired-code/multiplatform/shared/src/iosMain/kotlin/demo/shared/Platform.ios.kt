package demo.shared

actual fun platformName(): String = iosOnlyHelper()

actual class Clock actual constructor() {
    actual fun now(): Long = 0
}

actual class Lock actual constructor()
