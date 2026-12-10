import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

abstract class ProductTestLane : DefaultTask() {
    @get:Input abstract val auditEnabled: Property<Boolean>
    @get:Input abstract val pythonCommand: Property<String>
    @get:Internal abstract val auditScript: RegularFileProperty
    @get:Input abstract val minimumTests: Property<Int>
    @get:Input abstract val reportDirectories: ListProperty<String>
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun auditReports() {
        if (!auditEnabled.get()) return
        execOperations.exec {
            commandLine(listOf(
                pythonCommand.get(), auditScript.get().asFile.absolutePath, "--minimum", minimumTests.get().toString(),
            ) + reportDirectories.get())
        }
    }
}
