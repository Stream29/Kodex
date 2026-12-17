plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

// Allows validating the core store on the T01/T03a baseline before T03b's SQL and migration fixtures land.
val coreStorageTestsOnly = providers.gradleProperty("kodex.postgres.coreStorageTestsOnly").map(String::toBoolean).orElse(false)
kotlin.sourceSets.named("test") {
    kotlin.srcDir("../core/src/storageContractTestFixtures/kotlin")
    if (coreStorageTestsOnly.get()) {
        kotlin.exclude(
            "**/AgentCwdMigrationTest.kt",
            "**/ContinuationMigrationTest.kt",
            "**/ResponsesProviderIdSchemaTest.kt",
        )
    }
}

dependencies {
    api(project(":agent-state-contract"))
    api(project(":agent-storage-core"))
    api(project(":scheduler-contract"))
    api(project(":scheduler-postgres"))
    api(libs.exposed.core)
    api(libs.exposed.jdbc)
    api(libs.exposed.kotlin.datetime)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(project(":agent-turn-contract"))
    implementation(project(":openai-json-codec"))
    implementation(project(":tool-spawn-terminal-contract"))
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.kotlin.logging)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(project(":utils-test-model-dsl"))
    if (!coreStorageTestsOnly.get()) testImplementation(project(":app-rpc-protocol"))
    testRuntimeOnly(libs.slf4j.simple)
}

val pgTestEnvNames = listOf(
    "KODEX_TEST_PG_HOST",
    "KODEX_TEST_PG_PORT",
    "KODEX_TEST_PG_DB",
    "KODEX_TEST_PG_USER",
    "KODEX_TEST_PG_PASSWORD",
    "KODEX_TEST_PG_RO_USER",
    "KODEX_TEST_PG_RO_PASSWORD",
    "KODEX_TEST_PG_TLS_PORT",
    "KODEX_TEST_PG_TLS_CA",
    "KODEX_TEST_PG_TLS_WRONG_CA",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.file(rootProject.layout.projectDirectory.file("scripts/maintenance/export-v9-migration-manifest.py"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(layout.projectDirectory.file("src/main/resources/cloud-v11.sql")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree("src/test/resources") { include("V10ToV11*.sql") }).withPathSensitivity(PathSensitivity.RELATIVE)
    for (name in listOf("agent-control-settlements", "agent-cwd-and-provider-config", "require-responses-provider-id", "v6-to-v7", "v7-to-v8", "v8-to-v9", "v9-to-v10", "v10-to-v11")) {
        val migration = rootProject.layout.projectDirectory.file("scripts/maintenance/$name.sql")
        inputs.file(migration).withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("kodex.test.migration.$name", migration.asFile.absolutePath)
    }
    for (envName in pgTestEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
        inputs.property(envName, providers.environmentVariable(envName).orElse(""))
    }
}
