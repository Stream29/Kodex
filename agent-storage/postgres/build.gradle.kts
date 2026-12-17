plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":agent-state-contract"))
    api(project(":agent-storage-core"))
    api(project(":scheduler-contract"))
    api(project(":scheduler-postgres"))
    api(libs.exposed.core)
    api(libs.exposed.jdbc)
    api(libs.exposed.kotlin.datetime)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(project(":agent-turn-contract"))
    implementation(project(":openai-json-codec"))
    implementation(project(":tool-spawn-terminal-contract"))
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.kotlin.logging)
}
