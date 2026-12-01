plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-context-settings"))
    api(project(":agent-storage-in-memory"))
    api(libs.kotlinx.coroutines.core)
    implementation(project(":utils-shell-client"))
    implementation(libs.kotlinx.io.core)
}
