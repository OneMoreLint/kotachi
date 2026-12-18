package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.rules.FINDING_ORDER
import io.pfaulabs.kotachi.rules.Program
import io.pfaulabs.kotachi.rules.RULES
import io.pfaulabs.kotachi.rules.plural
import io.pfaulabs.kotachi.rules.ruleCalled
import io.pfaulabs.kotachi.semantic.ExtractionResult
import io.pfaulabs.kotachi.semantic.Extractor
import io.pfaulabs.kotachi.semantic.NullWarning
import io.pfaulabs.kotachi.semantic.ProgramFacts
import io.pfaulabs.kotachi.semantic.ProjectModel
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.SortedSet
import kotlin.io.path.isDirectory
import kotlin.system.exitProcess

internal const val EXIT_CLEAN = 0
internal const val EXIT_FINDINGS = 1
internal const val EXIT_ERROR = 2

internal enum class OutputFormat(val cliName: String) {
    TEXT("text"),
    JSON("json"),
    SARIF("sarif"),
    ;

    companion object {
        fun parse(raw: String): OutputFormat = entries.firstOrNull { it.cliName == raw }
            ?: throw ToolError("unknown format `$raw`; formats are ${entries.joinToString(", ") { it.cliName }}")
    }
}

internal enum class ColorMode(val cliName: String) {
    AUTO("auto"),
    ALWAYS("always"),
    NEVER("never"),
}

fun main(args: Array<String>) {
    val stdout = PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8)
    val stderr = PrintStream(FileOutputStream(FileDescriptor.err), true, Charsets.UTF_8)
    val code = guarded(stderr) { run(args.toList(), stdout, stderr) }
    stdout.flush()
    stderr.flush()
    // The Analysis API leaves non-daemon pool threads behind; exit explicitly.
    exitProcess(code)
}

/**
 * Runs a whole check, for the CLI and for the Gradle plugin alike. Whatever goes wrong ends in exit
 * code 2 and a message on [err]: never findings from a half-done analysis.
 */
internal fun guarded(err: PrintStream, block: () -> Int): Int {
    // The last catch is the crash handler: a bug in kotachi or in the frontend, reported with its trace.
    @Suppress("TooGenericExceptionCaught", "PrintStackTrace")
    return try {
        block()
    } catch (e: ToolError) {
        err.println("error: ${e.message}")
        EXIT_ERROR
    } catch (e: OutOfMemoryError) {
        err.println("error: kotachi ran out of memory; raise it with KOTACHI_OPTS=-Xmx8g")
        err.println(e.toString())
        EXIT_ERROR
    } catch (e: Throwable) {
        err.println("error: internal error in kotachi ${Version.current}; please report it with this trace")
        e.printStackTrace(err)
        EXIT_ERROR
    }
}

internal data class Options(
    val path: Path,
    val format: OutputFormat = OutputFormat.TEXT,
    val profile: String? = null,
    val only: List<String>? = null,
    val ignore: List<String>? = null,
    val exclude: List<String>? = null,
    val color: ColorMode = ColorMode.AUTO,
    val baseline: Path? = null,
    val writeBaseline: Path? = null,
    /** A model directory the Gradle plugin wrote; kotachi then runs no Gradle itself. */
    val model: Path? = null,
    /** The Gradle plugin's `kotachi { }` block, in place of `kotachi.toml`. */
    val settings: Config? = null,
)

/** What `check` and `fix` set up before the analysis: the build, its settings and the rules to run. */
internal class Session(
    val config: Config,
    val selected: List<String>,
    /** Fingerprints of the findings the baseline hides. */
    val accepted: Set<String>,
    val loaded: LoadedModel,
    val progress: Progress,
) {
    val root: Path get() = Path.of(loaded.model.root)

    fun analyze(err: PrintStream): Analysis {
        progress.say("analyzing ${plural(loaded.model.units.size, "source set")}")
        return analyze(loaded, config, selected, progress, err)
    }
}

internal fun openSession(options: Options, err: PrintStream, beforeLoad: (Path) -> Unit = {}): Session {
    val progress = Progress.fromEnvironment(err)
    val root = GradleModelLoader.findBuildRoot(options.path)
    val config = Config.resolve(root, options.settings)
    val selected = selectRules(options, config)
    val accepted = options.baseline?.let { Baseline.read(it) }.orEmpty()
    val exclude = options.exclude ?: config.exclude.orEmpty()
    beforeLoad(root)
    val loaded = GradleModelLoader(root, progress).load(exclude, options.model)
    requireJdk(jdkOf(loaded))
    for (unit in loaded.testSupport) {
        err.println(
            "note: $unit is test support (named for tests, or only tests depend on it); kotachi treats it as test code",
        )
    }

    return Session(config, selected, accepted, loaded, progress)
}

internal fun check(options: Options, out: PrintStream, err: PrintStream = System.err): Int {
    if (options.baseline != null && options.writeBaseline != null) {
        throw ToolError("--baseline and --write-baseline cannot be used together")
    }

    val session = openSession(options, err)
    val triaged = when (val analysis = session.analyze(err)) {
        is Analysis.Failed -> {
            err.print(analysis.report)
            return EXIT_ERROR
        }

        is Analysis.Done -> analysis.triaged
    }

    if (options.writeBaseline != null) {
        Baseline.write(options.writeBaseline, triaged.active)
        err.println("kotachi: wrote ${plural(triaged.active.size, "finding")} to ${options.writeBaseline}")
        return EXIT_CLEAN
    }

    val active = triaged.active.filter { it.fingerprint !in session.accepted }
    val report = CheckReport(
        findings = active,
        suppressed = triaged.suppressed,
        baselined = triaged.active.size - active.size,
        notes = triaged.notes,
    )
    val text = when (options.format) {
        OutputFormat.JSON -> JsonRenderer.render(report)

        OutputFormat.SARIF -> SarifRenderer.render(report)

        OutputFormat.TEXT -> TextRenderer(
            SourceCache(session.root),
            useColor(options.color),
            fixCommand(options),
        ).render(report)
    }
    out.print(text)

    return if (active.isEmpty()) EXIT_CLEAN else EXIT_FINDINGS
}

internal sealed interface Analysis {
    /** [warnings] are the compiler's [NULL_WARNINGS], for `kotachi fix` to tell its own from those already there. */
    data class Done(val program: Program, val triaged: Triaged, val warnings: List<NullWarning>) : Analysis

    /** The project does not analyze cleanly; [report] is what goes to stderr. */
    data class Failed(val report: String) : Analysis
}

/** Facts → rules → path exclusions → inline suppressions. Everything after the build model. */
internal fun analyze(
    loaded: LoadedModel,
    config: Config,
    selected: List<String>,
    progress: Progress,
    err: PrintStream = System.err,
): Analysis {
    // For kotachi's own development: the build model every unit is analyzed with (see AGENTS.md).
    System.getenv("KOTACHI_DUMP_MODEL")?.takeIf { it.isNotBlank() }?.let { file ->
        Files.writeString(Path.of(file), PRETTY.encodeToString(ProjectModel.serializer(), loaded.model) + "\n")
    }
    val models = Config.resolveModels(Path.of(loaded.model.root), config, config.source)
    val extractor = Extractor(loaded.model, jdkOf(loaded), semanticModels = models.semanticModels())
    val extracted = when (val result = extractor.extract()) {
        is ExtractionResult.Ok -> {
            for (note in result.notes) {
                err.println("note: $note")
            }

            // For kotachi's own development: the facts every rule sees (see AGENTS.md).
            System.getenv("KOTACHI_DUMP_FACTS")?.takeIf { it.isNotBlank() }?.let { file ->
                Files.writeString(Path.of(file), PRETTY.encodeToString(ProgramFacts.serializer(), result.facts) + "\n")
            }
            result
        }

        is ExtractionResult.Failed -> {
            val report = StringBuilder()
            val shown = result.errors.take(MAX_COMPILER_ERRORS)
            report.append("error: kotachi cannot analyze this project: ")
            report.append(
                "the Kotlin frontend reports ${plural(result.errors.size, "compiler error")}, " +
                    "so its facts would be incomplete\n",
            )
            for (error in shown) {
                report.append("  ${error.pos}: ${error.message}\n")
            }

            if (result.errors.size > shown.size) {
                report.append("  … and ${result.errors.size - shown.size} more\n")
            }

            for (note in result.notes) {
                report.append("note: $note\n")
            }

            val projectKotlin = loaded.model.kotlinVersion ?: "an unknown version"
            report.append(
                "note: kotachi analyzes with Kotlin $KOTLIN_FRONTEND_VERSION; " +
                    "the project builds with Kotlin $projectKotlin\n",
            )
            return Analysis.Failed(report.toString())
        }
    }
    val program = Program(extracted.facts, models, loaded.usedByExcluded.toSortedSet())
    val excludedPaths = config.excludePaths.map { Config.compileGlob(it, config.source) }
    progress.say("running ${plural(selected.size, "rule")}")
    val raw = selected
        .flatMap { name -> ruleCalled(name).check(program) }
        .filter { finding -> excludedPaths.none { matcher -> matcher.matches(Path.of(finding.pos.file)) } }
        .sortedWith(FINDING_ORDER)

    val triaged = InlineSuppressions(program, selected.toSet()).apply(raw)
    return Analysis.Done(program, triaged, extracted.warnings)
}

/** The class library the build compiles against: its Java toolchain, else the JDK kotachi runs on. */
internal fun jdkOf(loaded: LoadedModel): Path = Path.of(loaded.jdkHome ?: System.getProperty("java.home"))

private const val MAX_COMPILER_ERRORS = 30

/** How the user runs `kotachi fix`: the Gradle plugin's task, or the CLI. */
internal fun fixCommand(options: Options): String =
    if (options.model != null) "the `kotachiFix` task" else "`kotachi fix`"
internal val KOTLIN_FRONTEND_VERSION: String = KotlinVersion.CURRENT.toString()

private fun requireJdk(home: Path) {
    val hasModules = home.resolve("lib/modules").toFile().isFile || home.resolve("jmods").isDirectory()
    if (!hasModules) {
        throw ToolError(
            "the Java runtime at $home has no class library image (lib/modules); " +
                "run kotachi with a full JDK 17 or newer",
        )
    }
}

private fun useColor(mode: ColorMode): Boolean = when (mode) {
    ColorMode.ALWAYS -> true
    ColorMode.NEVER -> false
    ColorMode.AUTO -> System.getenv("NO_COLOR").isNullOrEmpty() && isTerminal("kotachi.stdout.tty")
}

/**
 * Rules to run: the profile's rules, or exactly `--only`, minus `--ignore`. The command line
 * wins: `--only` or `--profile` replaces the file's selection (and `--only` its `ignore` too),
 * and `--ignore` replaces the file's `ignore`.
 */
internal fun selectRules(options: Options, config: Config): List<String> {
    val profile = options.profile ?: config.profile ?: "all"
    validateProfile(profile)

    val only = options.only ?: config.only.takeIf { options.profile == null }
    val ignore = options.ignore ?: if (options.only == null) config.ignore.orEmpty() else emptyList()
    for (name in only.orEmpty() + ignore) {
        validateRule(name)
    }

    val base = only?.toSortedSet()
        ?: rulesForProfile(profile, if (options.profile == null) config.enabled else emptyMap())

    return (base - ignore.toSet()).toList()
}

private fun rulesForProfile(profile: String, overrides: Map<String, Boolean>): SortedSet<String> {
    val selected = RULES.filter { profile == "all" || it.meta.profile.id == profile }
        .map { it.meta.name }
        .toSortedSet()
    for ((rule, enabled) in overrides) {
        if (enabled) {
            selected += rule
        } else {
            selected -= rule
        }
    }

    return selected
}
