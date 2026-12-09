plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":acp-contract"))
    api(project(":agent-runtime-contract"))
    api(project(":agent-state-contract"))
    api(project(":agent-storage-clean-models"))
    api(project(":agent-storage-core"))
    api(project(":agent-turn-contract"))
    api(project(":env-control-protocol"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.kotlin.logging)
    implementation(project(":agent-context"))
    implementation(project(":agent-storage-postgres"))
    implementation(project(":openai-json-codec"))
    implementation(project(":openai-models"))
    implementation(project(":tool-plan"))
    implementation(project(":tool-request-user-input"))
    testImplementation(project(":agent-state-core"))
    testImplementation(project(":agent-state-test"))
    testImplementation(project(":agent-storage-in-memory"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":openai-client-test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)
}

tasks.withType<Test>().configureEach {
    for (key in listOf("HOST", "PORT", "DB", "USER", "PASSWORD", "RO_USER", "RO_PASSWORD")) {
        val name = "KODEX_TEST_PG_$key"
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
    inputs.files(
        layout.projectDirectory.file("../../scripts/maintenance/unify-agent-and-acp.sql"),
    ).withPathSensitivity(PathSensitivity.RELATIVE)
}
