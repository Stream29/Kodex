import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.initialization.Settings
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

class ArchitectureSettingsPlugin : Plugin<Settings> {
    override fun apply(target: Settings) = with(target) {
        ArchitectureRegistry.modules.forEach { module ->
            val dir = settingsDir.resolve(module.path)
            require(dir.resolve("build.gradle.kts").isFile) { "Missing ${module.path}" }
            include(module.id)
            project(module.id).projectDir = dir
        }
        gradle.settingsEvaluated {
            require(rootProject.children.map { it.path }.toSet() == ArchitectureRegistry.byId.keys &&
                rootProject.children.all { it.children.isEmpty() }) { "Unregistered projects" }
        }
    }
}

class ArchitecturePlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        if (path == ":") aggregate() else export()
    }

    private fun Project.aggregate() {
        configureJsNodeCommand()
        val incoming = configurations.create("architectureManifests") {
            isCanBeConsumed = false
            isTransitive = false
        }
        ArchitectureRegistry.modules.forEach { module ->
            dependencies.add(incoming.name, dependencies.project(mapOf(
                "path" to module.id, "configuration" to "architectureManifestElements",
            )))
        }
        tasks.register("architectureCheck", ArchitectureCheck::class.java) {
            group = "verification"
            manifests.from(incoming)
        }
    }

    private fun Project.export() {
        val module = ArchitectureRegistry.byId.getValue(path)
        require(projectDir == layout.settingsDirectory.dir(module.path).asFile)
        val export = tasks.register("exportArchitectureManifest", ExportArchitectureManifest::class.java) {
            moduleId.set(module.id)
            sources.from(fileTree("src") {
                include("**/*.kt", "**/*.java")
                exclude("test/**", "*Test/**")
            })
            output.set(layout.buildDirectory.file("architecture/${module.id.drop(1)}.manifest"))
        }
        configurations.create("architectureManifestElements") {
            isCanBeResolved = false
            isTransitive = false
            outgoing.artifact(export.flatMap { it.output })
        }
        afterEvaluate {
            val kmp = extensions.findByType(KotlinMultiplatformExtension::class.java)
            val names = if (kmp != null) {
                val jvm = kmp.targets.findByName("jvm")
                if (jvm != null) {
                    listOf(jvm.compilations.getByName("main").compileDependencyConfigurationName)
                } else {
                    listOfNotNull(kmp.targets.findByName("metadata")?.compilations?.findByName("main")
                        ?.compileDependencyConfigurationName).filter { configurations.findByName(it) != null }
                }
            } else {
                val sets = extensions.getByType(SourceSetContainer::class.java)
                listOfNotNull(sets.getByName("main"), sets.findByName("cliPackaging"))
                    .map { it.compileClasspathConfigurationName }
            }
            names.forEach { name ->
                val config = configurations.getByName(name)
                if (config.isCanBeResolved) {
                    val graph = config.incoming.resolutionResult.rootComponent.map { resolvedInfra(it, name) }
                    export.configure { records.addAll(graph) }
                } else require(kmp != null && "jvm" !in module.platforms)
            }
            val declarations = configurations.flatMap { configuration ->
                val name = configuration.name
                val bucket = name.lowercase()
                val kind = when {
                    bucket.contains("test") -> "test"
                    name == "webDistribution" || name == "adminWebDistribution" || name == "sqliteWebAssets" ||
                        name == "browserBootAssets" || name == "browserGateAssets" || name == "browserWorkerAssets" ||
                        name == "diagramAssets" || name == "previewHeadAssets" || name == "sqliteWorkerAssets" ||
                        name.startsWith("cliRelease") -> "asset"
                    listOf("api", "implementation", "compileonly", "runtimeonly").any(bucket::endsWith) -> "production"
                    else -> null
                }
                if (kind == null && !configuration.isCanBeDeclared) return@flatMap emptyList()
                configuration.dependencies.mapNotNull { dep ->
                    if (dep is ProjectDependency) {
                        "${kind ?: "production"}|$name|${dep.path}"
                    } else if (kind != "test" && kind != "asset") {
                        capability(dep.group, dep.name)?.let { "direct|$it|$name -> ${dep.group}:${dep.name}" }
                    } else null
                }
            }
            export.configure { records.addAll(declarations) }
        }
    }
}

private fun capability(group: String?, name: String): InfraCap? = when {
    group in setOf("org.jetbrains.exposed", "org.postgresql", "com.zaxxer", "org.xerial") -> InfraCap.JDBC
    group == "io.lettuce" -> InfraCap.REDIS
    group == "io.ktor" && name.startsWith("ktor-server-") -> InfraCap.KTOR_SERVER
    else -> null
}

private fun resolvedInfra(root: ResolvedComponentResult, name: String): List<String> = buildList {
    val queue = ArrayDeque(listOf(root to name))
    val seen = mutableSetOf(root.id)
    while (queue.isNotEmpty()) {
        val (node, path) = queue.removeFirst()
        for (edge in node.dependencies) {
            if (edge is UnresolvedDependencyResult) error("$path -> ${edge.attempted}: ${edge.failure.message}")
            if (edge !is ResolvedDependencyResult || edge.isConstraint) continue
            val next = edge.selected
            if (!seen.add(next.id)) continue
            val route = "$path -> ${next.id.displayName}"
            queue.add(next to route)
            val id = next.id as? ModuleComponentIdentifier ?: continue
            capability(id.group, id.module)?.let { add("resolved|$it|$route") }
        }
    }
}

@CacheableTask
abstract class ExportArchitectureManifest : DefaultTask() {
    @get:Input abstract val moduleId: Property<String>
    @get:Input abstract val records: ListProperty<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection
    @get:OutputFile abstract val output: RegularFileProperty

    @TaskAction
    fun write() {
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText((listOf(moduleId.get(), sources.files.size.toString()) + records.get().distinct().sorted()).joinToString("\n"))
        }
    }
}
