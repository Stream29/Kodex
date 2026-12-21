plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":environment-protocol"))
    api(project(":utils-shell-client"))
    api(project(":app-rpc-protocol"))
    api(project(":rpc-models"))
    api(project(":eventbus-contract"))
    api(project(":tool-spawn-terminal-contract"))
    api(project(":agent-core-history"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
    api(libs.kotlinx.serialization.core)
}
