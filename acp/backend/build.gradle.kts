plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":acp-contract"))
    api(project(":agent-core-runtime-contract"))
    api(project(":agent-core-storage"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(project(":environment-protocol"))
    implementation(libs.kotlin.logging)
    implementation(project(":mcp-contract"))
    testImplementation(project(":agent-core-storage-in-memory"))
    testImplementation(libs.kotlinx.coroutines.test)
}
