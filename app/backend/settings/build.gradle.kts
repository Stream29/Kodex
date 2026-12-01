plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":rpc-models"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.io.core)
    api(project(":utils-kotlinx-io-coroutines"))
    implementation(libs.kaml)
    implementation(libs.kotlinx.serialization.core)
    testImplementation(libs.kotlinx.coroutines.test)
}
