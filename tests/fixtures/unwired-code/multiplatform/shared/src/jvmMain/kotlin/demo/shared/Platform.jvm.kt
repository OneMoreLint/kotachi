package demo.shared

actual fun platformName(): String = "JVM ${javaVersion()}"

private fun javaVersion(): String = System.getProperty("java.version")

actual class Clock actual constructor() {
    actual fun now(): Long = System.currentTimeMillis()
}

actual typealias Lock = java.util.concurrent.locks.ReentrantLock

actual fun deviceName(): String = "jvm"
