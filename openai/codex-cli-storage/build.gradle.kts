plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-models"))
    api(libs.kotlinx.serialization.json)
    api(libs.tomlkt)
    api(project(":utils-kotlinx-io-coroutines"))
    api(libs.kotlinx.io.core)
    implementation(project(":openai-json-codec"))
    testImplementation(libs.kotlinx.coroutines.test)
}
