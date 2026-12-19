plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

kotlin.sourceSets.named("main") {
    // The provider shares the ACP bridge's internal attachment and transport state.
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("agent-core/providers/acp/src/main/kotlin"))
}

dependencies {
    api(project(":acp-contract"))
    api(project(":agent-core-runtime-contract"))
    api(project(":agent-core-state"))
    api(project(":agent-core-history"))
    api(project(":agent-core-storage"))
    api(project(":agent-core-turn"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(project(":environment-protocol"))
    implementation(libs.kotlin.logging)
    implementation(project(":agent-core-context"))
    implementation(project(":agent-core-execution"))
    implementation(project(":mcp-contract"))
    implementation(project(":openai-json-codec"))
    implementation(project(":openai-models"))
    implementation(project(":tool-request-user-input"))
    testImplementation(project(":agent-core-storage-in-memory"))
    testImplementation(libs.kotlinx.coroutines.test)
}
