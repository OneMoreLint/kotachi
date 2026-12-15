package io.github.onemorelint.kotachi.gradle

import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.options.Option
import org.gradle.work.DisableCachingByDefault
import java.io.File

/** `kotachiCheck`: reports what kotachi finds, and fails the build when it finds problems. */
@DisableCachingByDefault(because = "a report over the whole build; its inputs are every source and classpath")
abstract class KotachiCheck : KotachiTask() {
    @get:Input
    @get:Optional
    @get:Option(option = "format", description = "Output format: text, json or sarif.")
    abstract val format: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "write-baseline", description = "Record the current findings in this file and pass.")
    abstract val writeBaseline: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "output", description = "Write the report to this file instead of the console.")
    abstract val output: Property<String>

    @TaskAction
    fun check() {
        val outcome = run(fixing = null, format.orNull, writeBaseline.orNull)
        val root = buildRoot.get().asFile
        val file = output.map { File(it).takeIf(File::isAbsolute) ?: File(root, it) }.orNull
        if (file != null) {
            file.parentFile.mkdirs()
            file.writeText(outcome.report)
        } else if (outcome.report.isNotEmpty()) {
            logger.quiet(outcome.report.trimEnd('\n'))
        }

        if (outcome.messages.isNotBlank()) {
            logger.error(outcome.messages.trimEnd('\n'))
        }

        file?.let { logger.lifecycle("kotachi report: {}", it) }
        when (outcome.exitCode) {
            0 -> Unit
            1 -> throw GradleException("kotachi found problems; see the report ${file?.let { "in $it" } ?: "above"}")
            else -> throw GradleException("kotachi could not check this build; see the error above")
        }
    }
}
