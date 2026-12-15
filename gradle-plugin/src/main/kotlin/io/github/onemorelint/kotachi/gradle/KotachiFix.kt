package io.github.onemorelint.kotachi.gradle

import io.github.onemorelint.kotachi.api.Fixing
import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.options.Option
import org.gradle.work.DisableCachingByDefault

/**
 * `kotachiFix`: makes the mechanical changes kotachi's findings ask for and keeps those that compile. The
 * findings left are in its summary; they do not fail the build, as `kotachiCheck` is there for that.
 */
@DisableCachingByDefault(because = "it edits the build's sources")
abstract class KotachiFix : KotachiTask() {
    // Gradle owns --dry-run (skip every task), so the fix's dry run takes another name.
    @get:Input
    @get:Option(option = "preview", description = "Report what would be fixed and put every file back.")
    abstract val preview: Property<Boolean>

    @get:Input
    @get:Option(option = "allow-dirty", description = "Fix a work tree with uncommitted changes.")
    abstract val allowDirty: Property<Boolean>

    init {
        preview.convention(false)
        allowDirty.convention(false)
    }

    @TaskAction
    fun fix() {
        val outcome = run(Fixing(preview.get(), allowDirty.get()))
        if (outcome.report.isNotEmpty()) {
            logger.quiet(outcome.report.trimEnd('\n'))
        }

        if (outcome.messages.isNotBlank()) {
            logger.error(outcome.messages.trimEnd('\n'))
        }

        if (outcome.exitCode > 1) {
            throw GradleException("kotachi could not fix this build; see the error above")
        }
    }
}
