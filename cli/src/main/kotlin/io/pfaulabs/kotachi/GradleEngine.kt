package io.pfaulabs.kotachi

import io.pfaulabs.kotachi.api.Configuration
import io.pfaulabs.kotachi.api.Engine
import io.pfaulabs.kotachi.api.Fixing
import io.pfaulabs.kotachi.api.Outcome
import io.pfaulabs.kotachi.api.Request
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.TreeMap

/**
 * `kotachi check` and `kotachi fix` for the Gradle plugin, which calls them with objects in a worker process
 * instead of running the CLI. The report and what the CLI prints on stderr come back in the [Outcome].
 */
class GradleEngine : Engine {
    override fun check(request: Request): Outcome = run { out, err -> check(options(request), out, err) }

    override fun fix(request: Request, fixing: Fixing): Outcome = run { out, err ->
        fix(options(request), FixOptions(dryRun = fixing.dryRun, allowDirty = fixing.allowDirty), out, err)
    }

    private fun run(block: (PrintStream, PrintStream) -> Int): Outcome {
        val report = ByteArrayOutputStream()
        val messages = ByteArrayOutputStream()
        val code = PrintStream(report, true, Charsets.UTF_8).use { out ->
            PrintStream(messages, true, Charsets.UTF_8).use { err ->
                guarded(err) { block(out, err) }
            }
        }

        return Outcome(code, report.toString(Charsets.UTF_8), messages.toString(Charsets.UTF_8))
    }

    private fun options(request: Request) = Options(
        path = Path.of(request.buildRoot),
        format = request.format ?: "text",
        profile = request.profile,
        only = request.only,
        ignore = request.ignore,
        exclude = request.exclude,
        color = "never",
        baseline = request.baseline?.let(Path::of),
        writeBaseline = request.writeBaseline?.let(Path::of),
        model = Path.of(request.modelDir),
        settings = request.settings?.let(::config),
    )

    private fun config(settings: Configuration) = Config(
        profile = settings.profile,
        only = settings.only,
        ignore = settings.ignore,
        exclude = settings.exclude,
        excludePaths = settings.excludePaths.orEmpty(),
        enabled = TreeMap(settings.rules.orEmpty()),
        disableModels = settings.disableModels.orEmpty(),
        modelFiles = settings.modelFiles.orEmpty(),
        metaAnnotations = settings.metaAnnotations,
        inlineModels = settings.inlineModels.orEmpty(),
        inlineModelFlags = TreeMap(settings.inlineModelFlags.orEmpty()),
    )
}
