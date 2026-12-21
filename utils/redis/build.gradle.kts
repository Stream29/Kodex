plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":app-rpc-protocol"))
    api(libs.lettuce.core)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
