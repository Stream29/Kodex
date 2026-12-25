plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":acp-contract"))
    api(project(":agent-core-state"))
    api(project(":agent-core-history"))
    api(project(":agent-core-storage"))
    api(project(":agent-core-turn"))
    api(project(":tool-spawn-terminal-contract"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
}
