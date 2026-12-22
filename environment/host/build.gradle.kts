plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":environment-protocol"))
    api(project(":app-rpc-protocol"))
    api(project(":rpc-models"))
    api(project(":agent-core-history"))
    api(project(":utils-shell-client"))
    api(project(":utils-zlib"))
    api(libs.kotlinx.coroutines.core)
    api(libs.ktor.utils)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.logging)
    testImplementation(libs.kotlinx.coroutines.test)
}
