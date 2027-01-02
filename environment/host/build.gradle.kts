plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":environment-protocol"))
    api(project(":auth-contract"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-diagnostics"))
    api(project(":agent-core-identity"))
    api(project(":utils-shell-client"))
    api(project(":utils-zlib"))
    implementation(project(":utils-coroutines"))
    api(libs.kotlinx.coroutines.core)
    api(libs.ktor.utils)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.logging)
    testImplementation(libs.kotlinx.coroutines.test)
}
