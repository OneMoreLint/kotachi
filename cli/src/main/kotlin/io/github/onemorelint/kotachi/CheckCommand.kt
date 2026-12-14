package io.github.onemorelint.kotachi

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.output.ParameterFormatter
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.options.RawOption
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.path
import io.github.onemorelint.kotachi.rules.Profile
import io.github.onemorelint.kotachi.rules.RULES
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.isDirectory

fun run(args: List<String>, out: PrintStream, err: PrintStream = System.err): Int {
    // `kotachi <path>` is short for `kotachi check <path>`; bare `kotachi` prints the help.
    val argv = when (args.firstOrNull()) {
        null, "help" -> listOf("--help")
        "check" -> args.drop(1)
        else -> args
    }
    val command = CheckCommand()
    return try {
        command.parse(argv)
        check(command.options, out)
    } catch (e: UsageError) {
        val message = e.formatMessage((e.context ?: command.currentContext).localization, ParameterFormatter.Plain)
        err.println("error: $message (try `kotachi --help`)")
        EXIT_ERROR
    } catch (e: CliktError) {
        // --help and --version end parsing with status 0.
        val text = command.getFormattedHelp(e)
        if (e.statusCode == 0) {
            out.println(text)
            EXIT_CLEAN
        } else {
            err.println(text)
            EXIT_ERROR
        }
    } catch (e: ToolError) {
        err.println("error: ${e.message}")
        EXIT_ERROR
    }
}

/** Parses `kotachi check`; the analysis itself runs after parsing, in [check]. */
private class CheckCommand : CoreCliktCommand(name = "kotachi check") {
    lateinit var options: Options

    private val path by argument(help = "a Gradle build root (default: the current directory)")
        .path()
        .default(Path.of("."))
    private val format by option(help = "output format (default: text)").choice("text", "json", "sarif").default("text")
    private val profile by option(metavar = "<profile>", help = "rule profile (default: all)")
    private val only by option(metavar = "<rule,...>", help = "run exactly these rules").commaList()
    private val ignore by option(metavar = "<rule,...>", help = "skip these rules").commaList()
    private val exclude by option(metavar = "<module,...>", help = "leave Gradle projects out, e.g. :legacy")
        .commaList()
    private val color by option(help = "ANSI colors (default: auto; respects NO_COLOR)")
        .choice("auto", "always", "never")
        .default("auto")
    private val baseline by option(metavar = "<file>", help = "hide findings recorded in a baseline file").path()
    private val writeBaseline by option(metavar = "<file>", help = "record the current findings and exit 0").path()
    private val model by option(metavar = "<dir>", help = "read the build model the Gradle plugin wrote").path()
    private val config by option(metavar = "<file>", help = "read settings from this file, not $CONFIG_FILE").path()

    init {
        versionOption(Version.current, names = setOf("-V", "--version")) { "kotachi $it" }
    }

    override fun help(context: Context) = "Deterministic whole-program Kotlin linter against AI slop."

    override fun helpEpilog(context: Context) = epilog()

    override fun run() {
        if (!path.isDirectory()) {
            throw ToolError("unknown command or path: $path (try `kotachi --help`)")
        }

        options = Options(
            path,
            format,
            profile,
            only.given(),
            ignore.given(),
            exclude.given(),
            color,
            baseline,
            writeBaseline,
            model,
            config,
        )
    }
}

private fun RawOption.commaList() = convert { value -> value.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
    .multiple()

/** `--only a,b --only c` is `[a, b, c]`; an option not given at all is null, so the config file decides. */
private fun List<List<String>>.given(): List<String>? = takeIf { it.isNotEmpty() }?.flatten()

private fun epilog(): String {
    val rules = RULES.joinToString("\n") { rule ->
        "  %-26s %-13s %s".format(rule.meta.name, rule.meta.profile.id, rule.meta.summary)
    }
    val profiles = Profile.entries.joinToString("\n") { "  %-13s %s".format(it.id, it.description) } +
        "\n  %-13s %s".format("all", "every rule (the default)")
    return """
        |profiles:
        |$profiles
        |
        |rules:
        |$rules
        |
        |config: $CONFIG_FILE at the build root (profile, only, ignore, exclude, exclude_paths, [rules.<rule>] enabled)
        |suppress: // kotachi-ignore[<rule>]: <reason>       (next line)
        |          // kotachi-ignore-file[<rule>]: <reason>  (whole file)
        |          @Suppress("kotachi:<rule>") under a // <reason> comment  (that declaration, expression or file)
        |exit codes: 0 clean, 1 findings, 2 tool or build error
    """.trimMargin()
}
