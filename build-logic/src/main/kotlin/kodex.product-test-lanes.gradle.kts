import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar
import org.gradle.api.tasks.testing.AbstractTestTask
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeHostTest

configureTestBalloonSliceSelection()

val testPgKeys = listOf("HOST", "PORT", "DB", "USER", "PASSWORD", "RO_USER", "RO_PASSWORD")
val storageEnvNames = testPgKeys.map { "KODEX_TEST_PG_$it" } +
    listOf("KODEX_TEST_PG_TLS_PORT", "KODEX_TEST_PG_TLS_CA", "KODEX_TEST_PG_TLS_WRONG_CA", "KODEX_TEST_REDIS_URI") +
    testPgKeys.map { "KODEX_TEST_CLOUD_PG_$it" } +
    listOf("KODEX_TEST_CLOUD_REDIS_URI", "KODEX_TEST_CLOUD_CLI")
val missingStorageEnv = storageEnvNames.filter { providers.environmentVariable(it).orNull.isNullOrBlank() }
val storagePreflight = tasks.register("checkStorageTestEnvironment")
storagePreflight.checkMissingStorageEnvOnExecute(missingStorageEnv)

plugins.apply(ProductTestOutcomeTrackingPlugin::class.java)
val outcomeServiceProvider = gradle.sharedServices.registerIfAbsent(
    PRODUCT_TEST_OUTCOME_SERVICE_NAME,
    ProductTestTaskOutcomeService::class.java,
) {}

val leakedFullLaneEnv = FULL_LANE_DISALLOWED_ENV_NAMES.mapNotNull { envName ->
    providers.environmentVariable(envName).orNull
        ?.takeIf(String::isNotBlank)
        ?.let { envName to it }
}.toMap()
val fullLaneEnvPreflight = tasks.register<CheckFullLaneEnvironmentTask>("checkFullLaneEnvironment") {
    disallowedEnvVars.set(leakedFullLaneEnv)
}

val audit = providers.gradleProperty("auditProductTests").isPresent
val python = providers.gradleProperty("productTestPython").orElse("python3")
fun testLane(name: String, purpose: String, minimum: Int = 1) = tasks.register<ProductTestLane>(name) {
    group = "verification"
    description = purpose
    laneName.set(name)
    auditEnabled.set(audit)
    pythonCommand.set(python)
    auditScript.set(layout.projectDirectory.file("scripts/verify-junit-xml.py"))
    minimumTests.set(minimum)
    disallowedEnvVars.set(leakedFullLaneEnv)
    outcomeService.set(outcomeServiceProvider)
    usesService(outcomeServiceProvider)
    dependsOn(fullLaneEnvPreflight)
}

val fast = testLane("testFastJvm", "Runs offline JVM and multiplatform JVM tests, including lint tests.", 100)
val storage = testLane("testStorageIntegration", "Runs PostgreSQL 17, Redis 7 and cloud storage integration tests.", 20)
val native = testLane("testNativeHost", "Runs Kotlin/Native tests for the current host architecture.")
val web = testLane("testWebWasm", "Runs Wasm browser tests and the backend static Web asset smoke test.")
val live = testLane("testLiveProbes", "Runs live provider probes and any explicitly enabled FHP smoke tests.")

val fixtureSmoke = providers.gradleProperty("fhpFixtureSmoke").isPresent
val wasmTestShards = resolveWasmTestShardsCount()
val hostOs = System.getProperty("os.name").lowercase()
val hostArch = System.getProperty("os.arch").lowercase()
val nativeTarget = when {
    hostOs.startsWith("mac") && hostArch in listOf("aarch64", "arm64") -> "macosArm64"
    hostOs.startsWith("linux") && hostArch in listOf("aarch64", "arm64") -> "linuxArm64"
    hostOs.startsWith("linux") && hostArch in listOf("amd64", "x86_64") -> "linuxX64"
    hostOs.startsWith("windows") && hostArch in listOf("amd64", "x86_64") -> "mingwX64"
    else -> null
}

native.configureNativeLaneGuards(nativeTarget, hostOs, hostArch, fixtureSmoke)
web.configureWebLaneGuards(fixtureSmoke)
live.configureLiveLaneGuards(nativeTarget, fixtureSmoke)

// Kotlin/Native supports linuxArm64 as a target, but not as a compiler host.
// Transfer this archive between runners; only the ARM64 runner executes and audits the tests.
val armTestArchive = layout.buildDirectory.file("distributions/linuxArm64-tests.tar.gz")
val packageArmTests = if (nativeTarget == "linuxX64") {
    tasks.register<Tar>("packageLinuxArm64Tests") {
        group = "build"
        description = "Cross-links the Linux ARM64 product tests for execution on an ARM64 runner."
        archiveFileName.set(armTestArchive.map { it.asFile.name })
        destinationDirectory.set(layout.buildDirectory.dir("distributions"))
        compression = Compression.GZIP
        duplicatesStrategy = DuplicatesStrategy.FAIL
        filePermissions { unix("0755") }
    }
} else null
val armTestDirectory = layout.buildDirectory.dir("linuxArm64-tests")
val unpackArmTests = if (nativeTarget == "linuxArm64") {
    tasks.register<Sync>("unpackLinuxArm64Tests") {
        inputs.file(armTestArchive)
        from(tarTree(armTestArchive))
        into(armTestDirectory)
    }
} else null

val storageProjects = setOf(
    ":agent-storage-postgres",
    ":agent-session-postgres",
    ":agent-schedule-postgres",
    ":agent-turn-redis",
    ":scheduler-postgres",
)
val liveProject = ":integration-test"
val acpProject = project(":acp-backend")
val acpPostgres = "*postgresAcpClientConfigStoreTest*"
gradle.projectsEvaluated {
    acpProject.tasks.named<Test>("test") { selectTestBalloonCases(exclude = listOf(acpPostgres)) }
    acpProject.registerJvmTestSlice("storageIntegrationTest", "Runs the ACP backend tests that require PostgreSQL.")
        .configure { selectTestBalloonCases(include = listOf(acpPostgres)) }
}

// With missing inputs the graph contains only the preflight, not the test compilation prerequisites.
storage.configure { dependsOn(storagePreflight) }
if (missingStorageEnv.isEmpty()) {
    for (projectPath in storageProjects) {
        storage.addTestPath("$projectPath:test")
    }
    storage.addTestPath(":acp-backend:storageIntegrationTest")
    storage.addTestPath(":utils-redis:storageIntegrationTest")
    storage.addTestPath(":app-cloud-backend:storageIntegrationTest")
    // Keep real-storage HTTPS coverage in the lane. CI prepares its Wasm assets in a separate invocation.
    storage.addTestPath(":app-cloud-backend:staticWebStorageTest")
}

fast.configure {
    dependsOn(gradle.includedBuild("lint").task(":test"))
    val lintReportDir = layout.projectDirectory.dir("lint/build/test-results/test").asFile.absolutePath
    reportDirectories.add(lintReportDir)
    expectedTestTasks.put(":lint:test", lintReportDir)
}
live.addTestPath("$liveProject:test")
if (nativeTarget == "linuxX64" && fixtureSmoke) {
    live.addTestPath(":rpc-client:linuxX64Test")
    live.addTestPath(":rpc-browser-client:wasmJsBrowserTest")
}
if (!fixtureSmoke) web.addTestPath(":app-cloud-backend:staticWebTest")

gradle.projectsEvaluated {
    project(":agent-turn-redis").registerJvmTestSlice("fastJvmTest", "Runs Redis adapter tests without a Redis server.")
        .configure { selectTestBalloonCases(include = listOf("*redisTurnStoreConfigTest*")) }
    fast.addTestPath(":agent-turn-redis:fastJvmTest")

    for (candidate in subprojects) {
        candidate.tasks.withType<AbstractTestTask>().configureEach {
            cleanJunitXmlReportOnExecute()
            if (audit) {
                testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
        if (candidate.path == liveProject || candidate.path in storageProjects) continue
        val kmp = candidate.extensions.findByType<KotlinMultiplatformExtension>()
        if (kmp == null) {
            if (candidate.fileTree("src/test") { include("**/*.kt", "**/*.java") }.isEmpty.not()) {
                fast.addTest(candidate, "test")
            }
            continue
        }
        fun hasTests(target: String): Boolean {
            val sources = kmp.targets.findByName(target)?.compilations?.findByName("test") ?: return false
            return sources.allKotlinSourceSets.any { it.kotlin.matching { include("**/*.kt") }.isEmpty.not() }
        }
        val rendererShardedTask = if (candidate.path == RENDERER_PROJECT_PATH) {
            candidate.configureRendererWasmSharding(wasmTestShards)
        } else {
            null
        }
        if (hasTests("jvm")) fast.addTest(candidate, "jvmTest")
        if (!fixtureSmoke) {
            val modulePath = candidate.path.removePrefix(":").replace(':', '/')
            if (packageArmTests != null && hasTests("linuxArm64")) {
                val target = kmp.targets.getByName("linuxArm64") as KotlinNativeTarget
                val link = target.binaries.getTest(NativeBuildType.DEBUG).linkTaskProvider
                packageArmTests.configure {
                    dependsOn(link)
                    from(link.flatMap { it.outputFile }) {
                        into(modulePath)
                        rename { "test.kexe" }
                    }
                    if (candidate.path == ":app-launcher") {
                        val launcher = target.binaries.getExecutable("debug").linkTaskProvider
                        dependsOn(launcher)
                        from(launcher.flatMap { it.outputFile }) {
                            into(modulePath)
                            rename { "kodex.kexe" }
                        }
                    }
                }
            }
            if (nativeTarget != null && hasTests(nativeTarget)) {
                val taskName = "${nativeTarget}Test"
                if (unpackArmTests != null) {
                    val executableFile = armTestDirectory.map { it.file("$modulePath/test.kexe").asFile }
                    candidate.tasks.register<KotlinNativeHostTest>(taskName) {
                        group = "verification"
                        targetName = "linuxArm64"
                        workingDir = candidate.projectDir.absolutePath
                        dependsOn(unpackArmTests)
                        executable(executableFile)
                        val results = candidate.layout.buildDirectory.dir("test-results/$taskName")
                        binaryResultsDirectory.set(results.map { it.dir("binary") })
                        reports.junitXml.outputLocation.set(results)
                        reports.html.outputLocation.set(candidate.layout.buildDirectory.dir("reports/tests/$taskName"))
                    }
                }
                native.addTest(candidate, taskName)
            }
            if (rendererShardedTask != null && wasmTestShards > 1) {
                web.addShardedWasmTest(candidate, rendererShardedTask)
            } else if (hasTests("wasmJs")) {
                web.addTest(candidate, "wasmJsBrowserTest")
            }
        }
    }
}

fun TaskProvider<ProductTestLane>.addShardedWasmTest(
    project: Project,
    shardedTask: TaskProvider<WasmJsBrowserShardedTestTask>,
) {
    attachShardedWasmTestTask(project, shardedTask)
}

fun TaskProvider<ProductTestLane>.addTest(project: Project, taskName: String) {
    attachAbstractTestTask(project, taskName)
}

// Explicit paths also allow the producer to register its task later in project configuration.
fun TaskProvider<ProductTestLane>.addTestPath(path: String) {
    gradle.projectsEvaluated {
        addTest(project(path.substringBeforeLast(':')), path.substringAfterLast(':'))
    }
}
