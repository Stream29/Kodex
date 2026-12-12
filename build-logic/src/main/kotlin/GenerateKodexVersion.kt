import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

val Project.kodexReleaseVersion: Provider<String>
    get() = providers.fileContents(layout.settingsDirectory.file("version.txt")).asText.map { contents ->
        contents.trim().also {
            require(it.matches(Regex("""[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.+-]+)?"""))) {
                "version.txt must contain a single Kodex release version"
            }
        }
    }

abstract class GenerateKodexVersion : DefaultTask() {
    @get:Input
    abstract val applicationVersion: Property<String>

    @get:Input
    abstract val packageName: Property<String>

    init {
        packageName.convention("io.github.stream29.kodex.app.migration")
    }

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val version = applicationVersion.get()
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(
                """
                package ${packageName.get()}

                internal const val GeneratedKodexApplicationVersion: String = "$version"
                """.trimIndent() + "\n",
            )
        }
    }
}
