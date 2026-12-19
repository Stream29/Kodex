plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-schedule-contract"))
    api(project(":scheduler-contract"))
    api(project(":agent-core-history"))
    api(project(":agent-session-contract"))
    api(project(":eventbus-contract"))
    api(project(":app-rpc-protocol"))
    api(project(":rpc-models"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.logging)
}
