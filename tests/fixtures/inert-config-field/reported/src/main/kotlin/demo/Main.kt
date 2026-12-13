package demo

import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int

class Serve : CoreCliktCommand(name = "serve") {
    private val port by option().int().default(8080)

    // Reported: parsed, never read.
    private val verbose by option().flag()

    // Not reported: a plain property is no option.
    private val banner = "demo"

    override fun run() {
        println("$banner serving on $port")
    }
}

fun main(args: Array<String>) {
    val config = loadConfig()
    println(config.address)
    println(MailProperties().sender)
    Serve().main(args)
}
