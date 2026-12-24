plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-core-context-settings"))
    api(project(":agent-core-state"))
    api(project(":agent-core-storage-in-memory"))
    api(libs.kotlinx.coroutines.core)
}
