plugins {
    id("kodex.jvm")
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir("src/specMain/kotlin")
}

dependencies {
    api(project(":acp-contract"))
    api(project(":agent-state-contract"))
    api(project(":agent-storage-clean-models"))
    api(project(":agent-storage-core"))
    api(project(":agent-turn-contract"))
    api(project(":tool-spawn-terminal-contract"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
}
