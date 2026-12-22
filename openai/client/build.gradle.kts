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
    implementation("com.google.code.gson:gson:2.11.0")
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.sse)
    implementation(libs.zstd.jni)
    testImplementation(project(":utils-test-model-dsl"))
    testImplementation(libs.kotlinx.coroutines.test)
}
