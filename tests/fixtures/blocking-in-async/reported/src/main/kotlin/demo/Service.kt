package demo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class Service(private val scope: CoroutineScope, private val root: File) {
    // Direct: a real sleep inside a suspend function.
    suspend fun poll(): Int {
        Thread.sleep(100)
        return 1
    }

    // Transitive: the suspend function reaches File.readText through a plain helper.
    suspend fun loadConfig(): String = parseConfig()

    private fun parseConfig(): String = readRaw().trim()

    private fun readRaw(): String = File(root, "config.txt").readText()

    // Offloaded: fine.
    suspend fun loadOffloaded(): String = withContext(Dispatchers.IO) { readRaw() }

    // Suspending alternative: fine.
    suspend fun pause() {
        // delay suspends instead of blocking, so this suppression silences nothing.
        @Suppress("kotachi:blocking-in-async")
        delay(100)
    }

    // A coroutine body in a plain function.
    fun start() {
        scope.launch {
            File(root, "out.txt").writeText("started")
        }
    }

    // Launched on the IO dispatcher: fine.
    fun startOnIo() {
        scope.launch(Dispatchers.IO) {
            File(root, "out.txt").writeText("started")
        }
    }

    // Inline lambdas run in the caller's context.
    suspend fun all(names: List<String>): List<String> =
        @Suppress("kotachi:blocking-in-async")
        names.map { File(root, it).readText() }

    // Flow on the IO dispatcher: fine.
    fun lines(): Flow<String> = flow { emit(readRaw()) }.flowOn(Dispatchers.IO)

    // A plain function is not a coroutine; blocking here is the caller's business.
    fun blockingOnPurpose(): String = readRaw()
}
