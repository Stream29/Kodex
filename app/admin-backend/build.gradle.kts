import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import javax.inject.Inject
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskAction
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
}

configurations.configureEach {
    exclude(group = "org.slf4j", module = "slf4j-simple")
    exclude(group = "org.fusesource.jansi", module = "jansi")
}

@CacheableTask
abstract class GenerateAdminVersionTask : DefaultTask() {
    @get:Input
    abstract val applicationVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun writeVersion() {
        val version = applicationVersion.get()
        require(version.isNotEmpty() && version.all { it in '\u0021'..'\u007E' }) {
            "Application version must be a single non-empty printable ASCII token without whitespace or line breaks: '$version'"
        }
        val rootDir = outputDirectory.get().asFile
        if (rootDir.exists()) {
            rootDir.listFiles()?.forEach { entry ->
                check(entry.deleteRecursively()) { "Failed to clean stale version output entry: ${entry.absolutePath}" }
            }
        } else {
            check(rootDir.mkdirs() || rootDir.isDirectory) { "Failed to create version output directory: ${rootDir.absolutePath}" }
        }
        File(rootDir, "kodex-admin-version.txt").writeBytes("$version\n".toByteArray(Charsets.UTF_8))
    }
}

val releaseVersion = kodexReleaseVersion
val generateAdminVersion = tasks.register<GenerateAdminVersionTask>("generateAdminVersion") {
    applicationVersion.set(releaseVersion)
    outputDirectory.set(layout.buildDirectory.dir("generated/admin-version"))
}

sourceSets {
    main {
        resources.srcDir(generateAdminVersion)
    }
}

val adminWebDistribution = configurations.create("adminWebDistribution") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    adminWebDistribution(project(path = ":app-admin-web", configuration = "adminWebDistributionElements"))
}

private class BestCompressionAdminGzipOutputStream(out: OutputStream) : GZIPOutputStream(out) {
    init {
        def.setLevel(Deflater.BEST_COMPRESSION)
    }
}

@CacheableTask
abstract class PrecompressAdminWebTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDirectory: DirectoryProperty

    @get:Input
    abstract val compressibleExtensions: ListProperty<String>

    @get:Input
    abstract val gzipCompressorVersion: Property<String>

    @get:Input
    abstract val algorithmVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun precompress() {
        val outDir = outputDirectory.get().asFile
        files.sync {
            from(sourceDirectory)
            into(outDir)
        }
        val extensions = compressibleExtensions.get().map { it.lowercase() }.toSet()
        val targetFiles = outDir.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in extensions }
            .sortedBy { it.relativeTo(outDir).invariantSeparatorsPath }
            .toList()
        for (file in targetFiles) {
            val gzFile = File(file.parentFile, "${file.name}.gz")
            FileOutputStream(gzFile).buffered().use { fos ->
                BestCompressionAdminGzipOutputStream(fos).use { gzip ->
                    file.inputStream().buffered().use { input -> input.copyTo(gzip) }
                }
            }
            check(file.delete()) { "Failed to remove uncompressed admin web asset after gzip precompression: $file" }
        }
    }
}

val stageAdminWebAssets = tasks.register<Sync>("stageAdminWebAssets") {
    from(adminWebDistribution)
    includeEmptyDirs = false
    into(layout.buildDirectory.dir("generated/admin-static-stage"))
}

val precompressAdminWebAssets = tasks.register<PrecompressAdminWebTask>("precompressAdminWebAssets") {
    dependsOn(stageAdminWebAssets)
    sourceDirectory.set(layout.dir(stageAdminWebAssets.map { it.destinationDir }))
    compressibleExtensions.set(listOf("css", "html", "js", "json", "map", "mjs", "svg", "ttf", "txt", "wasm", "webmanifest"))
    gzipCompressorVersion.set("jdk-gzip:level9:${Runtime.version()}:${System.getProperty("java.vm.version")}")
    algorithmVersion.set("precompress-admin-gzip-v1")
    outputDirectory.set(layout.buildDirectory.dir("generated/admin-static-precompressed"))
}

val precompressAdminWebResources = tasks.register<Sync>("precompressAdminWebResources") {
    description = "Packages precompressed app/admin-web assets into static/admin/."
    duplicatesStrategy = DuplicatesStrategy.FAIL
    into(layout.buildDirectory.dir("generated/admin-static"))
    into("static/admin") {
        from(precompressAdminWebAssets.flatMap { it.outputDirectory })
    }
}

private class CleanPackagedAdminStaticAction(
    private val targetDirs: List<Provider<Directory>>,
) : Action<Task> {
    override fun execute(task: Task) {
        for (targetDir in targetDirs) {
            targetDir.get().asFile.deleteRecursively()
        }
    }
}

tasks.named<ProcessResources>("processResources") {
    filesMatching(listOf("kodex-admin-version.txt", "kodex-postgres-version.txt")) {
        duplicatesStrategy = DuplicatesStrategy.FAIL
    }
    doFirst(
        CleanPackagedAdminStaticAction(
            listOf(layout.buildDirectory.dir("resources/main/static/admin")),
        ),
    )
}

dependencies {
    api(project(":admin-contract"))
    api(project(":auth"))
    implementation(project(":auth-contract"))
    api(project(":backend-persistence"))
    implementation(project(":agent-core-identity"))
    implementation(project(":agent-core-storage-postgres"))
    implementation(project(":agent-core-turn"))
    implementation(project(":agent-core-turn-redis"))
    implementation(project(":environment-host"))
    implementation(project(":environment-protocol"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-diagnostics"))
    implementation(project(":utils-redis"))
    implementation(libs.clikt.core)
    implementation(libs.kotlin.logging)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.http)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.body.limit)
    implementation(libs.ktor.server.call.id)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.default.headers)
    implementation(libs.ktor.server.forwarded.header)
    implementation(libs.ktor.server.jetty.jakarta)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.logback.classic)
}

private fun ShadowJar.configureAdminBackendFatJar(classifier: String, releaseVersion: Provider<String>) {
    archiveBaseName.set("kodex-admin-backend")
    archiveVersion.set(releaseVersion)
    archiveClassifier.set(classifier)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    filesMatching(listOf("kodex-admin-version.txt", "kodex-postgres-version.txt")) {
        duplicatesStrategy = DuplicatesStrategy.FAIL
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
            "Main-Class" to "io.github.stream29.kodex.app.adminbackend.AdminBackendMainKt",
            "Implementation-Title" to "kodex-admin-backend",
            "Implementation-Version" to releaseVersion.get(),
        )
    }
}

tasks.shadowJar {
    configureAdminBackendFatJar(classifier = "dev", releaseVersion)
}

tasks.register<ShadowJar>("adminBackendFatJar") {
    group = "distribution"
    description = "Builds the standalone kodex-admin-backend Fat JAR with embedded precompressed static/admin/ assets."
    configureAdminBackendFatJar(classifier = "all", releaseVersion)
    from(sourceSets.main.get().output)
    configurations.set(listOf(project.configurations.runtimeClasspath.get()))
    from(precompressAdminWebResources)
}
