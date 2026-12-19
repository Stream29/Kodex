plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":environment-protocol"))
    api(project(":utils-shell-client"))
    api(project(":app-rpc-protocol"))
    api(project(":rpc-models"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
