plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-core-identity"))
    api(project(":environment-protocol"))
    api(project(":utils-shell-client"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
