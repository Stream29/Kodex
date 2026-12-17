plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-client"))
    api(project(":agent-context-settings"))
    api(project(":agent-state-contract"))
    api(project(":agent-storage-in-memory"))
    api(libs.kotlinx.coroutines.core)
    implementation(project(":utils-shell-client"))
    implementation(libs.kotlinx.io.core)
}
