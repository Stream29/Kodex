@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import dev.detekt.gradle.extensions.FailOnSeverity
import dev.detekt.gradle.plugin.DetektBasePlugin
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.DefaultTask
import org.gradle.api.artifacts.transform.CacheableTransform
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.artifacts.type.ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

@CacheableTransform
abstract class SpecApiRuleTransform : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = inputArtifact.get().asFile
        input.copyTo(outputs.file(input.name))
    }
}

class SpecApiPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply(DetektBasePlugin::class.java)
            val version = extensions.getByType(VersionCatalogsExtension::class.java)
                .named("libs").findVersion("detekt").get().requiredVersion
            val cli = configurations.create("specApiDetektCli") {
                isCanBeConsumed = false
                isCanBeResolved = true
            }
            dependencies.add(cli.name, "dev.detekt:detekt-cli:$version")
            dependencies.add("detektPlugins", "io.github.stream29.kodex:kodex-lint:1.0")
            dependencies.registerTransform(SpecApiRuleTransform::class.java) {
                from.attribute(ARTIFACT_TYPE_ATTRIBUTE, "jar")
                to.attribute(ARTIFACT_TYPE_ATTRIBUTE, "spec-api-rule")
            }
            val rules = configurations.getByName("detektPlugins").incoming.artifactView {
                attributes.attribute(ARTIFACT_TYPE_ATTRIBUTE, "spec-api-rule")
            }.files
            val settingsDir = layout.settingsDirectory
            val multiplatform = extensions.findByType(KotlinMultiplatformExtension::class.java)
            val jvm = if (multiplatform == null) extensions.getByType(KotlinJvmProjectExtension::class.java) else null
            extensions.configure(DetektExtension::class.java) {
                config.setFrom(settingsDir.file("lint/detekt.yml"))
                if (jvm != null) config.from(settingsDir.file("lint/detekt-jvm.yml"))
                disableDefaultRuleSets.set(true)
                allRules.set(false)
                failOnSeverity.set(FailOnSeverity.Warning)
            }
            val sources = objects.fileCollection()
            val paths = sources.elements.map { locations ->
                locations.map { it.asFile.relativeTo(settingsDir.asFile).invariantSeparatorsPath }.sorted()
            }
            val testSources = objects.fileCollection()
            val production = objects.fileCollection()
            production.from(providers.provider {
                val sets = multiplatform?.sourceSets ?: checkNotNull(jvm).sourceSets
                sets.filter { it.name == "main" || it.name.endsWith("Main") || it.name == "cliPackaging" }
                    .map { it.allKotlinSources }
            })
            production.from(fileTree("src") { include("main/**/*.kt", "*Main/**/*.kt", "cliPackaging/**/*.kt") })
            val productionPaths = production.elements.map { locations ->
                locations.map { it.asFile.relativeTo(settingsDir.asFile).invariantSeparatorsPath }.sorted()
            }
            val caps = ArchitectureRegistry.byId[path]?.directInfra.orEmpty().map { it.name }.sorted()
            val infraConfig = tasks.register("generateInfraConfig", GenerateInfraConfig::class.java) {
                capabilities.set(caps)
                output.set(layout.buildDirectory.file("architecture/infra.yml"))
            }
            val testPaths = testSources.elements.map { locations ->
                locations.map { it.asFile.relativeTo(settingsDir.asFile).invariantSeparatorsPath }.distinct().sorted()
            }
            fun Detekt.configureCommon(taskName: String, sourceFiles: ConfigurableFileCollection, pathInputName: String, pathInput: Provider<List<String>>) {
                detektClasspath.setFrom(cli)
                pluginClasspath.setFrom(rules)
                inputs.property("specApiRuleLoading", "content-addressed-v1")
                inputs.property(pathInputName, pathInput)
                setSource(sourceFiles)
                parallel.set(providers.gradleProperty("specApiParallel").map(String::toBoolean).orElse(false))
                basePath.set(settingsDir.asFile.absolutePath)
                reports {
                    checkstyle.required.set(false)
                    checkstyle.outputLocation.set(layout.buildDirectory.file("reports/spec-api/$taskName.xml"))
                    html.required.set(false)
                    html.outputLocation.set(layout.buildDirectory.file("reports/spec-api/$taskName.html"))
                    markdown.required.set(false)
                    markdown.outputLocation.set(layout.buildDirectory.file("reports/spec-api/$taskName.md"))
                    sarif.required.set(true)
                    sarif.outputLocation.set(layout.buildDirectory.file("reports/spec-api/$taskName.sarif"))
                }
            }
            val report = listOf("checkSpecApiModuleAnalysis", "reportSpecApiModuleAnalysis").map { name ->
                tasks.register(name, Detekt::class.java) {
                    configureCommon(name, sources, "specApiSourcePaths", paths)
                    ignoreFailures.set(name.startsWith("report"))
                }
            }.last()
            tasks.register("checkForbiddenInfraImport", Detekt::class.java) {
                configureCommon("checkForbiddenInfraImport", production, "infraSourcePaths", productionPaths)
                config.setFrom(infraConfig.flatMap { it.output })
                disableDefaultRuleSets.set(true)
                allRules.set(false)
                failOnSeverity.set(FailOnSeverity.Warning)
                ignoreFailures.set(false)
            }
            tasks.register("checkTestBoundaryAnalysis", Detekt::class.java) {
                configureCommon("checkTestBoundaryAnalysis", testSources, "testBoundarySourcePaths", testPaths)
                config.setFrom(settingsDir.file("lint/detekt-test-boundary.yml"))
                disableDefaultRuleSets.set(true)
                allRules.set(false)
                failOnSeverity.set(FailOnSeverity.Warning)
                ignoreFailures.set(false)
            }
            tasks.register("normalizeSpecApiModuleReport", NormalizeSpecApiReport::class.java) {
                sourceFiles.from(sources)
                rawReport.from(report.flatMap { it.reports.sarif.outputLocation })
                dependsOn(report)
                output.set(layout.buildDirectory.file("reports/spec-api/module.sarif"))
            }
            sources.from(providers.provider {
                val targets = multiplatform?.targets ?: listOf(checkNotNull(jvm).target)
                val main = targets.flatMap { target ->
                    target.compilations.findByName("main")?.allKotlinSourceSets.orEmpty()
                }.distinct().filter { it.name != "specMain" }
                main.map { it.allKotlinSources }
            })
            testSources.from(
                objects.fileTree().from(layout.projectDirectory.dir("src")).matching {
                    include("test/**/*.kt", "*Test/**/*.kt")
                },
            )
            testSources.from(providers.provider {
                val targets = multiplatform?.targets ?: listOf(checkNotNull(jvm).target)
                val testSourceSets = buildList {
                    targets.forEach { target ->
                        target.compilations
                            .filter { it.name != "main" && it.name != "cliPackaging" }
                            .forEach { compilation -> addAll(compilation.allKotlinSourceSets) }
                    }
                    if (multiplatform != null) {
                        addAll(multiplatform.sourceSets.filter { it.name == "test" || it.name.endsWith("Test") })
                    }
                }.distinct().filter { it.name != "main" && it.name != "cliPackaging" && !it.name.endsWith("Main") }
                testSourceSets.map { it.allKotlinSources }
            })
        }
    }
}

abstract class GenerateInfraConfig : DefaultTask() {
    @get:Input abstract val capabilities: ListProperty<String>
    @get:OutputFile abstract val output: RegularFileProperty

    @TaskAction
    fun generate() {
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText(
                """
                spec-api:
                  PublicApiOutsideSpec:
                    active: false
                  CrossModuleImplImport:
                    active: false
                  ForbiddenTestBoundary:
                    active: false
                  ForbiddenInfraImport:
                    active: true
                    directInfra: [${capabilities.get().joinToString()}]
                """.trimIndent(),
            )
        }
    }
}

abstract class NormalizeSpecApiReport : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rawReport: ConfigurableFileCollection

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun normalize() {
        val destination = output.get().asFile
        destination.parentFile.mkdirs()
        if (sourceFiles.isEmpty) {
            destination.writeText("""{"version":"2.1.0","${'$'}schema":"https://docs.oasis-open.org/sarif/sarif/v2.1.0/errata01/os/schemas/sarif-schema-2.1.0.json","runs":[]}""")
        } else {
            val report = rawReport.singleFile
            check(report.isFile) { "Missing Spec API report: $report" }
            report.copyTo(destination, overwrite = true)
        }
    }
}
