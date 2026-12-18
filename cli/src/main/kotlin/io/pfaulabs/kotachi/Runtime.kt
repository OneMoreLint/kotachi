package io.pfaulabs.kotachi

import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Path

/** A failure that ends the run with exit code 2 and [message] on stderr. */
internal class ToolError(message: String, cause: Throwable? = null) : Exception(message, cause)

internal val PRETTY = Json { prettyPrint = true }

internal data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

/**
 * Runs [command] with the user's environment minus kotachi's own `KOTACHI_*` settings: the
 * build sees the environment it would see without kotachi, and kotachi adds nothing to it.
 */
internal fun runProcess(command: List<String>, dir: Path): ProcessResult {
    val nullDevice = if (System.getProperty("os.name").lowercase().contains("windows")) "NUL" else "/dev/null"
    val process = ProcessBuilder(command)
        .directory(dir.toFile())
        .redirectInput(ProcessBuilder.Redirect.from(File(nullDevice)))
        .apply { environment().keys.removeIf { it.startsWith("KOTACHI_") } }
        .start()
    try {
        process.outputStream.close()
        var stdout = ""
        var stdoutError: Throwable? = null
        val reader = Thread {
            @Suppress("TooGenericExceptionCaught") // capture any reader failure to rethrow on caller thread
            try {
                stdout = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (e: Throwable) {
                stdoutError = e
            }
        }.apply {
            isDaemon = true
            start()
        }
        val stderr = process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        reader.join()
        stdoutError?.let { throw it }

        return ProcessResult(process.waitFor(), stdout, stderr)
    } finally {
        if (process.isAlive) {
            process.destroyForcibly()
        }
    }
}
