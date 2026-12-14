import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.api.tasks.testing.Test
import org.gradle.process.ExecOperations
import org.gradle.process.CommandLineArgumentProvider

plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
    id("kodex.jvm-tests")
}

configurations.configureEach {
    exclude(group = "org.slf4j", module = "slf4j-simple")
    // The backend uses an explicit uncolored call formatter; no native ANSI console is needed.
    exclude(group = "org.fusesource.jansi", module = "jansi")
}

val webDistribution = configurations.create("webDistribution") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    webDistribution(project(path = ":app-web", configuration = "webDistributionElements"))
}

// Only the production JAR needs either of the native executables.
val cliPackaging = sourceSets.create("cliPackaging")
dependencies {
    add(cliPackaging.implementationConfigurationName, project(":env-control-protocol"))
    add(cliPackaging.implementationConfigurationName, libs.kotlinx.serialization.json)
}

private fun Project.nativeRelease(role: String, target: String, producer: String) =
    configurations.create("${role}Release${target.replaceFirstChar { it.uppercase() }}") {
        isCanBeConsumed = false
        isCanBeResolved = true
        dependencies.add(project.dependencies.project(mapOf(
            "path" to producer,
            "configuration" to "${target}ReleaseExecutableElements",
        )))
    }

abstract class CliDistributionTargetArguments : CommandLineArgumentProvider {
    @get:Input
    abstract val label: Property<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val launcherArchive: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val coreExecutable: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> =
        listOf(label.get(), launcherArchive.singleFile.absolutePath, coreExecutable.singleFile.absolutePath)
}

private val cliTargets = mapOf(
    "linuxX64" to "linux-x64",
    "linuxArm64" to "linux-arm64",
    "macosArm64" to "macos-arm64",
    "mingwX64" to "windows-x64",
)
val cliDistributionDir = layout.buildDirectory.dir("generated/cli-distribution")
val releaseVersion = kodexReleaseVersion
val assembleCliDistribution = tasks.register<JavaExec>("assembleCliDistribution") {
    group = "distribution"
    description = "Assembles all-platform launcher archives, compressed cores, checksums, and the CLI manifest."
    classpath = cliPackaging.runtimeClasspath
    mainClass.set("io.github.stream29.kodex.app.cloudbackend.AssembleCliDistributionKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    args(releaseVersion.get(), cliDistributionDir.get().asFile.absolutePath)
    outputs.dir(cliDistributionDir)
}

for ((target, label) in cliTargets) {
    val launcher = project.nativeRelease("launcher", target, ":app-launcher")
    val core = project.nativeRelease("core", target, ":app-cli")
    val windows = target == "mingwX64"
    val archiveName = releaseVersion.map { "kodex-$it-$label." + if (windows) "zip" else "tar.gz" }
    val taskName = "packageLauncher${target.replaceFirstChar { it.uppercase() }}Archive"
    fun AbstractArchiveTask.configureLauncherArchive() {
        from(launcher) {
            rename { if (windows) "kodex.exe" else "kodex" }
            if (!windows) filePermissions { unix("0755") }
        }
        destinationDirectory.set(layout.buildDirectory.dir("launcher-archives"))
        archiveFileName.set(archiveName)
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    val archive = if (windows) {
        tasks.register<Zip>(taskName) { configureLauncherArchive() }
    } else {
        tasks.register<Tar>(taskName) {
            configureLauncherArchive()
            compression = Compression.GZIP
        }
    }
    val targetArguments = objects.newInstance<CliDistributionTargetArguments>().also {
        it.label.set(label)
        it.launcherArchive.from(archive.flatMap { task -> task.archiveFile })
        it.coreExecutable.from(core)
    }
    assembleCliDistribution.configure { argumentProviders.add(targetArguments) }
}

abstract class GenerateCloudVersionTask : DefaultTask() {
    @get:Input
    abstract val applicationVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun writeVersion() {
        val rootDir = outputDirectory.get().asFile
        rootDir.mkdirs()
        File(rootDir, "kodex-cloud-version.txt").writeText(applicationVersion.get() + "\n")
    }
}

val generateCloudVersion = tasks.register<GenerateCloudVersionTask>("generateCloudVersion") {
    applicationVersion.set(releaseVersion)
    outputDirectory.set(layout.buildDirectory.dir("generated/cloud-version"))
}

abstract class PrecompressWebResourcesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDistribution: ConfigurableFileCollection

    @get:Input
    abstract val nodeCommand: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun precompress() {
        val rootDir = outputDirectory.get().asFile
        val staticWebDir = File(rootDir, "static/web")
        files.sync {
            from(sourceDistribution)
            into(staticWebDir)
        }
        val compressibleExtensions = setOf("wasm", "js", "html", "css", "json", "svg", "txt", "map", "ttf")
        val targetFiles = staticWebDir.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in compressibleExtensions }
            .sortedBy { it.relativeTo(staticWebDir).invariantSeparatorsPath }
            .toList()

        for (file in targetFiles) {
            val gzFile = File(file.parentFile, "${file.name}.gz")
            FileOutputStream(gzFile).use { fos ->
                GZIPOutputStream(fos).use { gzip ->
                    file.inputStream().use { input -> input.copyTo(gzip) }
                }
            }
        }

        if (targetFiles.isNotEmpty()) {
            val brotliScript = """
                const fs = require('fs');
                const path = require('path');
                const zlib = require('zlib');
                const exts = new Set(['.wasm', '.js', '.html', '.css', '.json', '.svg', '.txt', '.map', '.ttf']);
                const root = process.argv[1];
                function walk(dir) {
                  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
                    const full = path.join(dir, entry.name);
                    if (entry.isDirectory()) {
                      walk(full);
                    } else if (entry.isFile() && exts.has(path.extname(entry.name).toLowerCase())) {
                      const data = fs.readFileSync(full);
                      const compressed = zlib.brotliCompressSync(data, {
                        params: { [zlib.constants.BROTLI_PARAM_QUALITY]: 6 }
                      });
                      fs.writeFileSync(full + '.br', compressed);
                    }
                  }
                }
                walk(root);
            """.trimIndent()
            execOps.exec {
                commandLine(nodeCommand.get(), "-e", brotliScript, staticWebDir.absolutePath)
            }
        }
    }
}

val precompressWebResources = tasks.register<PrecompressWebResourcesTask>("precompressWebResources") {
    sourceDistribution.from(webDistribution)
    nodeCommand.set(providers.gradleProperty("kodex.nodeCommand").orElse("node"))
    outputDirectory.set(layout.buildDirectory.dir("generated/web-static"))
}

sourceSets {
    main {
        resources.srcDir(generateCloudVersion)
    }
}

val staticAssets = precompressWebResources.flatMap { it.outputDirectory }
val staticFontCase = "*packaged TrueType font is precompressed*"
val staticStorageCase = "*serves pre-compressed Wasm*"
val cloudStorageSuites = listOf(
    "*activeTextDomainTest*",
    "*cloudAcpNewSessionTest*",
    "*cloudBackendEndToEndTest*",
    "*cloudDeviceAuthTest*",
    "*cloudEnvironmentConnectIntegrationTest*",
    "*cloudOrchestrationEndToEndTest*",
    "*cloudPasskeyAuthTest*",
    "*cloudPasswordAuthTest*",
    "*cloudRemoteDispatchIntegrationTest*",
    "*cloudRemoteStdioMcpEndToEndTest*",
    "*cloudRemoteToolExecutionEndToEndTest*",
    "*cloudMissingWorkingDirectoryTest*",
    "*cloudSubscriptionMultiplexerRedisLiveTest*",
    "*cloudTelemetryProcessTest*",
    "*cloudTurnControlEndToEndTest*",
    "*cloudSessionTitleEndToEndTest*",
    "*cloudProvidersMigrationTest*",
    "*acpSteerHandoffEndToEndTest*",
    "*environmentAcpBurstTest*",
    "*environmentAcpLifecycleTest*",
    "*environmentShellRepositoryAndResolverTest*",
    "*environmentTerminalEndToEndTest*",
    "*hubAcpEnvironmentUsagePortTest*",
    "*environmentTerminalStoreBufferTest*",
    "*environmentTerminalStoreUnitTest*",
    "*frontendHttpFoundationTest*",
    "*globalBusinessLiveTest*",
    "*oauthDomainTest*",
    "*postgresProviderRepositoryTest*",
    "*postgresUnifiedSettingsPersistenceTest*",
)

tasks.named<Test>("test") {
    selectTestBalloonCases(exclude = cloudStorageSuites + staticFontCase)
}

registerJvmTestSlice("storageIntegrationTest", "Runs cloud tests that require PostgreSQL or Redis.")
    .configure { selectTestBalloonCases(include = cloudStorageSuites, exclude = listOf(staticStorageCase)) }
registerJvmTestSlice("staticWebTest", "Verifies the packaged precompressed font and its HTTP response.", files(staticAssets))
    .configure { selectTestBalloonCases(include = listOf(staticFontCase)) }
registerJvmTestSlice("staticWebStorageTest", "Verifies packaged Wasm over HTTPS using real cloud storage.", files(staticAssets))
    .configure { selectTestBalloonCases(include = listOf(staticStorageCase)) }

private class CleanPackagedStaticAssetsAction(
    private val targetDirs: List<Provider<Directory>>,
) : Action<Task> {
    override fun execute(task: Task) {
        for (targetDir in targetDirs) {
            targetDir.get().asFile.deleteRecursively()
        }
    }
}

tasks.named<ProcessResources>("processResources") {
    doFirst(
        CleanPackagedStaticAssetsAction(
            listOf(
                layout.buildDirectory.dir("resources/main/static/web"),
                layout.buildDirectory.dir("resources/main/static/cli"),
            ),
        ),
    )
}

dependencies {
    api(project(":env-control-protocol"))
    api(project(":rpc-server"))
    api(project(":agent-storage-postgres"))
    api(project(":agent-session-postgres"))
    api(project(":agent-schedule-postgres"))
    api(project(":agent-turn-contract"))
    api(project(":agent-turn-core"))
    api(project(":agent-turn-redis"))
    api(project(":utils-redis"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(project(":app-rpc-protocol"))
    implementation(project(":app-cli-contract"))
    implementation(project(":acp-backend"))
    implementation(project(":agent-context-settings"))
    implementation(project(":agent-eventbus"))
    implementation(project(":agent-runtime-contract"))
    implementation(project(":agent-schedule-contract"))
    testImplementation(project(":scheduler-contract"))
    implementation(project(":agent-session-contract"))
    implementation(project(":agent-state-contract"))
    implementation(project(":agent-state-core"))
    implementation(project(":agent-storage-clean-models"))
    implementation(project(":agent-storage-core"))
    implementation(project(":mcp-backend"))
    implementation(project(":openai-client"))
    implementation(project(":openai-models"))
    implementation(project(":rpc-client"))
    implementation(project(":rpc-models"))
    implementation(project(":tool-apply-patch"))
    implementation(project(":tool-await-event"))
    implementation(project(":tool-core"))
    implementation(project(":tool-intent-name"))
    implementation(project(":tool-plan"))
    implementation(project(":tool-read-media"))
    implementation(project(":tool-read-media-contract"))
    implementation(project(":tool-spawn-terminal"))
    implementation(project(":tool-spawn-terminal-contract"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-images"))
    implementation(project(":utils-kotlinx-io-coroutines"))
    implementation(project(":utils-ktor-client-ext"))
    implementation(project(":utils-patch"))
    implementation(project(":utils-rpc-exception"))
    implementation(project(":utils-shell-client"))
    implementation(project(":utils-shell-client-system"))
    implementation(project(":utils-zlib"))
    implementation(libs.bcpkix.jdk18on)
    implementation(libs.bcprov.jdk18on)
    implementation(libs.webauthn4j.core)
    implementation(libs.clikt.core)
    implementation(libs.kotlin.logging)
    implementation(libs.kotlinx.schema.json)
    implementation(libs.ktor.http)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.body.limit)
    implementation(libs.ktor.server.caching.headers)
    implementation(libs.ktor.server.call.id)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.server.conditional.headers)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.default.headers)
    implementation(libs.ktor.server.forwarded.header)
    implementation(libs.ktor.server.jetty.jakarta)
    implementation(libs.ktor.server.sessions)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.websockets)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.logback.classic)
    implementation(libs.opentelemetry.api)
    implementation(libs.opentelemetry.sdk)
    implementation(libs.opentelemetry.exporter.otlp)
    implementation(libs.opentelemetry.extension.kotlin)
    testImplementation(project(":agent-runtime-composition"))
    testImplementation(project(":agent-session-test"))
    testImplementation(project(":agent-state-core"))
    testImplementation(project(":agent-state-test"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":app-client-agent"))
    testImplementation(project(":app-rpc-test-support"))
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":rpc-in-memory"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.okhttp)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.client.websockets)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.opentelemetry.proto)
}

val cloudE2eEnvNames = listOf(
    "KODEX_TEST_CLOUD_PG_HOST",
    "KODEX_TEST_CLOUD_PG_PORT",
    "KODEX_TEST_CLOUD_PG_DB",
    "KODEX_TEST_CLOUD_PG_USER",
    "KODEX_TEST_CLOUD_PG_PASSWORD",
    "KODEX_TEST_CLOUD_PG_RO_USER",
    "KODEX_TEST_CLOUD_PG_RO_PASSWORD",
    "KODEX_TEST_CLOUD_REDIS_URI",
    "KODEX_TEST_CLOUD_CLI",
    "KODEX_TEST_PG_HOST",
    "KODEX_TEST_PG_PORT",
    "KODEX_TEST_PG_DB",
    "KODEX_TEST_PG_USER",
    "KODEX_TEST_PG_PASSWORD",
    "KODEX_TEST_PG_RO_USER",
    "KODEX_TEST_PG_RO_PASSWORD",
    "KODEX_TEST_REDIS_URI",
)

abstract class BackendProcessClasspath : CommandLineArgumentProvider {
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> =
        listOf("-Dkodex.test.backend-classpath=${classpath.asPath}")
}

val cloudStorageSlots = providers.gradleProperty("kodexCloudSlots").orNull?.trim()?.let { raw ->
    val parsed = raw.toIntOrNull()
        ?: throw GradleException("Invalid -PkodexCloudSlots='$raw': expected an integer in 1..4.")
    if (parsed !in 1..4) {
        throw GradleException("Invalid -PkodexCloudSlots=$parsed: allowed range is 1..4.")
    }
    parsed
} ?: 1

tasks.withType<Test>().configureEach {
    systemProperty("kodex.cloud.slots", cloudStorageSlots.toString())
    jvmArgumentProviders.add(objects.newInstance<BackendProcessClasspath>().also {
        it.classpath.from(sourceSets.test.get().runtimeClasspath)
        if (name == "staticWebTest" || name == "staticWebStorageTest") it.classpath.from(staticAssets)
    })
    for (envName in cloudE2eEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
    }
}

tasks.register<JavaExec>("frontendHttpFixture") {
    group = "verification"
    description = "Runs the isolated, test-only FHP wire fixture on a loopback Jetty listener."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("io.github.stream29.kodex.app.cloudbackend.FrontendHttpFixtureMain")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
}

tasks.register<JavaExec>("localSseCapacity") {
    group = "verification"
    description = "Measures bounded SSE capacity against isolated, in-memory loopback Jetty listeners."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("io.github.stream29.kodex.app.cloudbackend.LocalSseCapacityMain")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
    jvmArgs("-Xmx384m", "-XX:MaxDirectMemorySize=128m", "-XX:ActiveProcessorCount=4")
}

private fun ShadowJar.configureCloudBackendFatJar(classifier: String, releaseVersion: Provider<String>) {
    archiveBaseName.set("kodex-cloud-backend")
    archiveVersion.set(releaseVersion)
    archiveClassifier.set(classifier)
    isZip64 = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA",
        "META-INF/*.EC",
        "META-INF/INDEX.LIST",
    )
    manifest {
        attributes(
            "Main-Class" to "io.github.stream29.kodex.app.cloudbackend.CloudBackendMainKt",
            "Implementation-Title" to "kodex-cloud-backend",
            "Implementation-Version" to releaseVersion.get(),
        )
    }
}

tasks.shadowJar {
    configureCloudBackendFatJar(classifier = "dev", releaseVersion)
}

tasks.register("cloudBackendDevFatJar") {
    group = "distribution"
    description = "Builds a bare development Fat JAR for kodex-cloud-backend (no embedded Wasm or CLI assets)."
    dependsOn(tasks.shadowJar)
}

tasks.register<ShadowJar>("cloudBackendFatJar") {
    group = "distribution"
    description = "Builds the complete production Fat JAR for kodex-cloud-backend with embedded Wasm UI and all-platform CLI assets."
    configureCloudBackendFatJar(classifier = "all", releaseVersion)
    from(sourceSets.main.get().output)
    configurations.set(listOf(project.configurations.runtimeClasspath.get()))
    from(precompressWebResources)
    from(assembleCliDistribution) {
        into("static/cli")
    }
}
