import java.io.File
import java.security.MessageDigest
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import javax.inject.Inject

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-cli-executable")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

class WebPackArguments(
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val distribution: FileCollection,
    @get:Internal
    val output: File,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = listOf(distribution.singleFile.absolutePath, output.absolutePath)
}

val webDistributionClasspath = configurations.create("webDistributionClasspath") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies {
    add("webDistributionClasspath", project(mapOf("path" to ":app-web", "configuration" to "webDistributionElements")))
}
val resourceScript = layout.settingsDirectory.file("utils/kauri/scripts/embed-frontend.mjs")
val nodeExecutable = providers.gradleProperty("kodex.nodeCommand").getOrElse("node")
val assetClang: File = providers.gradleProperty("kodex.assetClang").orNull
    ?.takeIf { it.isNotBlank() }
    ?.let(::file)
    ?: file("/usr/bin/clang").takeIf { it.isFile }
    ?: file("${providers.systemProperty("user.home").get()}/.konan/dependencies")
        .listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("llvm-") }
        ?.sortedByDescending { it.name }
        ?.map { it.resolve("bin/clang") }
        ?.firstOrNull { it.isFile }
    ?: file("/usr/bin/clang")
val webPack = layout.buildDirectory.file("embedded-web/frontend.pack")
val packWebResources = tasks.register<Exec>("packWebResources") {
    inputs.file(resourceScript)
    inputs.property("nodeExecutable", nodeExecutable)
    outputs.file(webPack)
    commandLine(nodeExecutable, resourceScript.asFile, "pack")
    argumentProviders.add(WebPackArguments(files(webDistributionClasspath), webPack.get().asFile))
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main").cinterops.create("loginTerminal") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/login_terminal.def"))
        }
        val targetName = name
        val resourceObject = layout.buildDirectory.file("embedded-web/$targetName/frontend.o")
        val embedWebResources = tasks.register<Exec>("embed${targetName.replaceFirstChar { it.uppercase() }}WebResources") {
            dependsOn(packWebResources)
            inputs.file(webPack)
            inputs.file(resourceScript)
            inputs.file(assetClang)
            inputs.property("target", targetName)
            inputs.property("nodeExecutable", nodeExecutable)
            outputs.file(resourceObject)
            commandLine(
                nodeExecutable,
                resourceScript.asFile,
                "embed",
                webPack.get().asFile,
                resourceObject.get().asFile,
                targetName,
                assetClang,
            )
        }
        binaries.withType<Executable>().configureEach {
            linkerOpts(resourceObject.get().asFile.absolutePath)
            linkTaskProvider.configure {
                dependsOn(embedWebResources)
                inputs.file(resourceObject)
            }
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(libs.clikt.core)
            api(project(":acp-contract"))
            api(project(":app-rpc-protocol"))
            api(project(":env-workspace"))
            api(project(":mcp-contract"))
            api(project(":openai-models"))
            api(project(":tool-await-event"))
            api(project(":tool-request-user-input"))
            api(libs.kotlinx.serialization.core)
            api(libs.kotlinx.serialization.json)
        }
        commonMain.dependencies {
            implementation(libs.kaml)
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(project(":agent-schedule-contract"))
            implementation(project(":agent-storage-clean-models"))
            implementation(project(":app-client-agent"))
            implementation(project(":app-rpc"))
            implementation(project(":app-tui-host"))
            implementation(project(":app-web-host"))
            implementation(project(":rpc-client"))
            implementation(project(":rpc-connection"))
            implementation(project(":rpc-models"))
            implementation(project(":tool-unified-exec-contract"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-kauri"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-shell-client"))
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":app-rpc-fake-test-support"))
            implementation(project(":rpc-in-memory"))
        }
    }
}

private data class CliArchiveTargetSpec(
    val gradleTargetName: String,
    val distLabel: String,
    val binaryName: String,
    val isWindows: Boolean,
)

private val cliArchiveSpecs = listOf(
    CliArchiveTargetSpec("linuxX64", "linux-x64", "kodex", false),
    CliArchiveTargetSpec("linuxArm64", "linux-arm64", "kodex", false),
    CliArchiveTargetSpec("macosArm64", "macos-arm64", "kodex", false),
    CliArchiveTargetSpec("mingwX64", "windows-x64", "kodex.exe", true),
)

abstract class AssembleCliDistributionTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val archiveFiles: ConfigurableFileCollection

    @get:Input
    abstract val applicationVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun assemble() {
        val ver = applicationVersion.get()
        val expectedArchives = listOf(
            "kodex-$ver-linux-x64.tar.gz",
            "kodex-$ver-linux-arm64.tar.gz",
            "kodex-$ver-macos-arm64.tar.gz",
            "kodex-$ver-windows-x64.zip",
        )
        val outDir = outputDirectory.get().asFile
        files.sync {
            from(archiveFiles)
            into(outDir)
        }
        val missing = expectedArchives.filter { !File(outDir, it).isFile }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Missing CLI release archives (${missing.joinToString()}). " +
                    "Full cross-platform CLI packaging requires macOS (MacBook) or all 4 release executables.",
            )
        }
        val digestLines = expectedArchives.sorted().map { name ->
            val file = File(outDir, name)
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            "$hex  $name"
        }
        File(outDir, "kodex-$ver-SHA256SUMS.txt").writeText(digestLines.joinToString("\n") + "\n")
    }
}

val cliArchiveDir = layout.buildDirectory.dir("cli-archives")
val cliArchiveTasks = cliArchiveSpecs.map { spec ->
    val target = kotlin.targets.getByName(spec.gradleTargetName) as KotlinNativeTarget
    val executable = target.binaries.getExecutable("release")
    val linkTask = executable.linkTaskProvider
    val binaryProvider = executable.linkTaskProvider.flatMap { it.outputFile }
    val taskName = "packageCli${spec.gradleTargetName.replaceFirstChar { it.uppercase() }}Archive"
    val outFileName = "kodex-${project.version}-${spec.distLabel}." + if (spec.isWindows) "zip" else "tar.gz"
    if (spec.isWindows) {
        tasks.register<Zip>(taskName) {
            group = "distribution"
            dependsOn(linkTask)
            from(binaryProvider) {
                rename { spec.binaryName }
            }
            destinationDirectory.set(cliArchiveDir)
            archiveFileName.set(outFileName)
            isReproducibleFileOrder = true
            isPreserveFileTimestamps = false
            doFirst {
                val exe = binaryProvider.get()
                if (!exe.isFile) {
                    throw GradleException(
                        "Cannot package CLI archive '$outFileName': executable missing at ${exe.absolutePath}. " +
                            "Build complete production artifacts on macOS (MacBook).",
                    )
                }
            }
        }
    } else {
        val permBinaryName = spec.binaryName
        tasks.register<Tar>(taskName) {
            group = "distribution"
            dependsOn(linkTask)
            from(binaryProvider) {
                rename { permBinaryName }
                filePermissions { unix("0755") }
            }
            destinationDirectory.set(cliArchiveDir)
            archiveFileName.set(outFileName)
            compression = Compression.GZIP
            isReproducibleFileOrder = true
            isPreserveFileTimestamps = false
            doFirst {
                val exe = binaryProvider.get()
                if (!exe.isFile) {
                    throw GradleException(
                        "Cannot package CLI archive '$outFileName': executable missing at ${exe.absolutePath}. " +
                            "Build complete production artifacts on macOS (MacBook).",
                    )
                }
            }
        }
    }
}

val assembleCliDistribution = tasks.register<AssembleCliDistributionTask>("assembleCliDistribution") {
    group = "distribution"
    description = "Packages all 4 native kodex CLI archives and kodex-<version>-SHA256SUMS.txt."
    dependsOn(cliArchiveTasks)
    applicationVersion.set(project.version.toString())
    archiveFiles.from(cliArchiveTasks.map { it.flatMap { t -> t.archiveFile } })
    outputDirectory.set(layout.buildDirectory.dir("cli-distribution"))
}

configurations.create("cliDistributionElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(assembleCliDistribution.flatMap { it.outputDirectory }) {
        builtBy(assembleCliDistribution)
    }
}
