plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.io.core)
    api(project(":openai-models"))
    implementation(project(":openai-json-codec"))
    implementation(project(":utils-ktor-client-ext"))
    implementation(project(":utils-os-environment"))
    implementation(libs.kotlin.logging)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.sse)
    implementation(libs.zstd.jni)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":openai-json-codec"))
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.server.cio)
}
