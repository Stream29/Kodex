plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-state-contract"))
    api(project(":agent-storage-clean-models"))
    api(project(":tool-unified-exec-contract"))
    api(libs.kotlinx.coroutines.core)
}
