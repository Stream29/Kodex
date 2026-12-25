plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":environment-protocol"))
    api(project(":utils-shell-client"))
    api(project(":tool-spawn-terminal-contract"))
    api(project(":agent-core-identity"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
    api(libs.kotlinx.serialization.core)
}
