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
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.kotlin.logging)
    implementation(project(":agent-context"))
    implementation(project(":agent-state-core"))
    implementation(project(":mcp-contract"))
    implementation(project(":openai-json-codec"))
    implementation(project(":openai-models"))
    implementation(project(":tool-request-user-input"))
    testImplementation(libs.kotlinx.coroutines.test)
}
