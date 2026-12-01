import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipFile
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.tasks.Jar
import org.gradle.process.ExecOperations

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm-only")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

val webDistribution = configurations.create("webDistribution") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    webDistribution(project(path = ":app-web", configuration = "webDistributionElements"))
}

abstract class PrecompressWebResourcesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDistribution: ConfigurableFileCollection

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
        val compressibleExtensions = setOf("wasm", "js", "html", "css", "json", "svg", "txt", "map")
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
                const exts = new Set(['.wasm', '.js', '.html', '.css', '.json', '.svg', '.txt', '.map']);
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
                commandLine("node", "-e", brotliScript, staticWebDir.absolutePath)
            }
        }
    }
}

val precompressWebResources = tasks.register<PrecompressWebResourcesTask>("precompressWebResources") {
    sourceDistribution.from(webDistribution)
    outputDirectory.set(layout.buildDirectory.dir("generated/web-static"))
}

abstract class MergeServiceFilesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val classpathFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun mergeServices() {
        val outRoot = outputDirectory.get().asFile
        outRoot.deleteRecursively()
        val servicesDir = File(outRoot, "META-INF/services")
        servicesDir.mkdirs()

        val merged = linkedMapOf<String, LinkedHashSet<String>>()

        fun recordLines(serviceName: String, content: String) {
            val bucket = merged.getOrPut(serviceName) { linkedSetOf() }
            content.lineSequence()
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
                .forEach { bucket.add(it) }
        }

        for (file in classpathFiles.files.sortedBy { it.name }) {
            if (!file.exists()) continue
            if (file.isDirectory) {
                val dir = File(file, "META-INF/services")
                if (dir.isDirectory) {
                    dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.forEach { serviceFile ->
                        recordLines(serviceFile.name, serviceFile.readText(Charsets.UTF_8))
                    }
                }
            } else if (file.name.endsWith(".jar", ignoreCase = true)) {
                ZipFile(file).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (!entry.isDirectory && entry.name.startsWith("META-INF/services/")) {
                            val serviceName = entry.name.removePrefix("META-INF/services/")
                            if (serviceName.isNotEmpty() && '/' !in serviceName) {
                                zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
                                    recordLines(serviceName, reader.readText())
                                }
                            }
                        }
                    }
                }
            }
        }

        for ((serviceName, providers) in merged) {
            if (providers.isNotEmpty()) {
                File(servicesDir, serviceName).writeText(providers.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            }
        }
    }
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":env-control-protocol"))
            api(project(":rpc-server"))
            api(project(":agent-storage-postgres"))
            api(project(":agent-session-postgres"))
            api(project(":agent-schedule-postgres"))
            api(project(":agent-turn-contract"))
            api(project(":agent-turn-core"))
            api(project(":agent-turn-redis"))
            api(project(":utils-stream-redis"))
            api(project(":utils-mq-rabbitmq"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
        }
        jvmMain {
            resources.srcDir(precompressWebResources)
            dependencies {
                implementation(project(":app-rpc-protocol"))
                implementation(project(":agent-context-settings"))
                implementation(project(":agent-eventbus"))
                implementation(project(":agent-runtime-contract"))
                implementation(project(":agent-schedule-contract"))
                implementation(project(":agent-session-contract"))
                implementation(project(":agent-state-contract"))
                implementation(project(":agent-storage-clean-models"))
                implementation(project(":agent-storage-core"))
                implementation(project(":openai-client"))
                implementation(project(":openai-models"))
                implementation(project(":rpc-client"))
                implementation(project(":rpc-models"))
                implementation(project(":rpc-websocket"))
                implementation(project(":tool-apply-patch"))
                implementation(project(":tool-core"))
                implementation(project(":tool-plan"))
                implementation(project(":tool-read-media"))
                implementation(project(":tool-read-media-contract"))
                implementation(project(":tool-unified-exec"))
                implementation(project(":tool-unified-exec-contract"))
                implementation(project(":utils-coroutines"))
                implementation(project(":utils-images"))
                implementation(project(":utils-kotlinx-io-coroutines"))
                implementation(project(":utils-oauth-loopback"))
                implementation(project(":utils-patch"))
                implementation(project(":utils-rpc-exception"))
                implementation(project(":utils-shell-client"))
                implementation(libs.clikt.core)
                implementation(libs.kotlin.logging)
                implementation(libs.kotlinx.rpc.krpc.server)
                implementation(libs.kotlinx.rpc.krpc.serialization.json)
                implementation(libs.ktor.client.cio)
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.http)
                implementation(libs.ktor.serialization.kotlinx.json)
                implementation(libs.ktor.server.auth)
                implementation(libs.ktor.server.body.limit)
                implementation(libs.ktor.server.caching.headers)
                implementation(libs.ktor.server.call.logging)
                implementation(libs.ktor.server.conditional.headers)
                implementation(libs.ktor.server.content.negotiation)
                implementation(libs.ktor.server.core)
                implementation(libs.ktor.server.default.headers)
                implementation(libs.ktor.server.forwarded.header)
                implementation(libs.ktor.server.netty)
                implementation(libs.ktor.server.sessions)
                implementation(libs.ktor.server.status.pages)
                implementation(libs.ktor.server.websockets)
                implementation(libs.postgresql)
                implementation(libs.hikaricp)
                implementation(libs.sqlite.jdbc)
                runtimeOnly(libs.slf4j.simple)
            }
        }
        jvmTest.dependencies {
            implementation(project(":agent-session-test"))
            implementation(project(":agent-turn-in-memory"))
            implementation(project(":app-client-agent"))
            implementation(project(":openai-client-test"))
            implementation(project(":rpc-in-memory"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.server.test.host)
            implementation(libs.kotlinx.rpc.krpc.client)
        }
    }
}

val jvmJarTask = tasks.named<Jar>("jvmJar")
val jvmRuntimeClasspathConfig = configurations.named("jvmRuntimeClasspath")

val cloudE2eEnvNames = listOf(
    "KODEX_TEST_CLOUD_PG_HOST",
    "KODEX_TEST_CLOUD_PG_PORT",
    "KODEX_TEST_CLOUD_PG_DB",
    "KODEX_TEST_CLOUD_PG_USER",
    "KODEX_TEST_CLOUD_PG_PASSWORD",
    "KODEX_TEST_CLOUD_PG_RO_USER",
    "KODEX_TEST_CLOUD_PG_RO_PASSWORD",
    "KODEX_TEST_CLOUD_REDIS_URI",
    "KODEX_TEST_CLOUD_RABBITMQ_URI",
    "KODEX_TEST_PG_HOST",
    "KODEX_TEST_PG_PORT",
    "KODEX_TEST_PG_DB",
    "KODEX_TEST_PG_USER",
    "KODEX_TEST_PG_PASSWORD",
    "KODEX_TEST_PG_RO_USER",
    "KODEX_TEST_PG_RO_PASSWORD",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (envName in cloudE2eEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
    }
}

val mergeServiceFiles = tasks.register<MergeServiceFilesTask>("mergeServiceFiles") {
    dependsOn(jvmJarTask)
    classpathFiles.from(jvmJarTask.map { it.archiveFile })
    classpathFiles.from(jvmRuntimeClasspathConfig)
    outputDirectory.set(layout.buildDirectory.dir("generated/merged-services"))
}

tasks.register<Jar>("cloudBackendFatJar") {
    group = "distribution"
    description = "Builds a runnable Fat JAR for kodex-cloud-backend with embedded pre-compressed Wasm assets."
    dependsOn(mergeServiceFiles, jvmJarTask)
    archiveBaseName.set("kodex-cloud-backend")
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    isZip64 = true

    manifest {
        attributes(
            "Main-Class" to "io.github.stream29.kodex.app.cloudbackend.CloudBackendMainKt",
            "Implementation-Title" to "kodex-cloud-backend",
            "Implementation-Version" to project.version.toString(),
        )
    }

    from(mergeServiceFiles)
    from(jvmJarTask.map { zipTree(it.archiveFile.get().asFile) }) {
        exclude(
            "META-INF/MANIFEST.MF",
            "META-INF/services/**",
            "META-INF/*.SF",
            "META-INF/*.DSA",
            "META-INF/*.RSA",
        )
    }
    from(jvmRuntimeClasspathConfig.map { cfg -> cfg.files.map { if (it.isDirectory) it else zipTree(it) } }) {
        exclude(
            "META-INF/MANIFEST.MF",
            "META-INF/services/**",
            "META-INF/*.SF",
            "META-INF/*.DSA",
            "META-INF/*.RSA",
            "META-INF/INDEX.LIST",
        )
    }
}
