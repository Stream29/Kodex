import org.gradle.api.tasks.testing.AbstractTestTask
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

val testPgKeys = listOf("HOST", "PORT", "DB", "USER", "PASSWORD", "RO_USER", "RO_PASSWORD")
val storageEnvNames = testPgKeys.map { "KODEX_TEST_PG_$it" } +
    listOf("KODEX_TEST_PG_TLS_PORT", "KODEX_TEST_PG_TLS_CA", "KODEX_TEST_PG_TLS_WRONG_CA", "KODEX_TEST_REDIS_URI") +
    testPgKeys.map { "KODEX_TEST_CLOUD_PG_$it" } +
    listOf("KODEX_TEST_CLOUD_REDIS_URI", "KODEX_TEST_CLOUD_CLI")
val missingStorageEnv = storageEnvNames.filter { providers.environmentVariable(it).orNull.isNullOrBlank() }
val storagePreflight = tasks.register("checkStorageTestEnvironment") {
    doFirst {
        if (missingStorageEnv.isNotEmpty()) {
            throw GradleException("testStorageIntegration requires PostgreSQL 17, Redis 7, and the native CLI. Missing environment variables:\n" +
                missingStorageEnv.joinToString("\n") { "  $it" })
        }
    }
}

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
val desktopSmoke = providers.gradleProperty("fhpDesktopSmoke").isPresent
val hostOs = System.getProperty("os.name").lowercase()
val hostArch = System.getProperty("os.arch").lowercase()
val nativeTarget = when {
    hostOs.startsWith("mac") && hostArch in listOf("aarch64", "arm64") -> "macosArm64"
    hostOs.startsWith("linux") && hostArch in listOf("aarch64", "arm64") -> "linuxArm64"
    hostOs.startsWith("linux") && hostArch in listOf("amd64", "x86_64") -> "linuxX64"
    hostOs.startsWith("windows") && hostArch in listOf("amd64", "x86_64") -> "mingwX64"
    else -> null
}

native.configure {
    doFirst {
        if (nativeTarget == null) throw GradleException("No Native test target supports $hostOs/$hostArch.")
        if (fixtureSmoke || desktopSmoke) throw GradleException("Use testLiveProbes for FHP smoke tests.")
    }
}
web.configure {
    doFirst {
        if (fixtureSmoke || desktopSmoke) throw GradleException("Use testLiveProbes for FHP smoke tests.")
    }
}
live.configure {
    doFirst {
        if ((fixtureSmoke || desktopSmoke) && nativeTarget != "linuxX64") {
            throw GradleException("The FHP smoke tests require a Linux x64 host.")
        }
    }
}

val storageProjects = setOf(":agent-storage-postgres", ":agent-session-postgres", ":agent-schedule-postgres", ":agent-turn-redis")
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
if (nativeTarget == "linuxX64" && desktopSmoke) live.addTestPath(":app-web-host:linuxX64Test")
if (!fixtureSmoke && !desktopSmoke) web.addTestPath(":app-cloud-backend:staticWebTest")

gradle.projectsEvaluated {
    project(":agent-turn-redis").registerJvmTestSlice("fastJvmTest", "Runs Redis adapter tests without a Redis server.")
        .configure { selectTestBalloonCases(include = listOf("*redisTurnStoreConfigTest*")) }
    fast.addTestPath(":agent-turn-redis:fastJvmTest")

    for (candidate in subprojects) {
        candidate.tasks.withType<AbstractTestTask>().configureEach {
            cleanJunitXmlReportOnExecute()
        }
        if (candidate.path == liveProject || candidate.path in storageProjects) continue
        val kmp = candidate.extensions.findByType<KotlinMultiplatformExtension>()
        if (kmp == null) {
            if (candidate.fileTree("src/test") { include("**/*.kt", "**/*.java") }.isEmpty.not()) {
                fast.addTest(candidate, "test")
            }
            continue
        }
        fun addTarget(lane: TaskProvider<ProductTestLane>, target: String, taskName: String) {
            val sources = kmp.targets.findByName(target)?.compilations?.findByName("test") ?: return
            if (sources.allKotlinSourceSets.any { it.kotlin.matching { include("**/*.kt") }.isEmpty.not() }) {
                lane.addTest(candidate, taskName)
            }
        }
        addTarget(fast, "jvm", "jvmTest")
        if (!fixtureSmoke && !desktopSmoke) {
            nativeTarget?.let { addTarget(native, it, "${it}Test") }
            addTarget(web, "wasmJs", "wasmJsBrowserTest")
        }
    }
}

fun TaskProvider<ProductTestLane>.addTest(project: Project, taskName: String) {
    val test = project.tasks.named<AbstractTestTask>(taskName)
    test.configure {
        cleanJunitXmlReportOnExecute()
    }
    val taskPath = if (project.path == ":") ":$taskName" else "${project.path}:$taskName"
    val reportDir = test.flatMap { it.reports.junitXml.outputLocation }.map { it.asFile.absolutePath }
    configure {
        dependsOn(test)
        reportDirectories.add(reportDir)
        expectedTestTasks.put(taskPath, reportDir)
    }
}

// Explicit paths also allow the producer to register its task later in project configuration.
fun TaskProvider<ProductTestLane>.addTestPath(path: String) {
    gradle.projectsEvaluated {
        addTest(project(path.substringBeforeLast(':')), path.substringAfterLast(':'))
    }
}
