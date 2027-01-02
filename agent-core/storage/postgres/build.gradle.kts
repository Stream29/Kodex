plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":eventing-contract"))
    api(project(":eventing-postgres"))
    api(project(":agent-core-state"))
    api(project(":agent-core-storage"))
    api(project(":scheduler-contract"))
    api(project(":scheduler-postgres"))
    api(project(":utils-coroutines"))
    api(libs.exposed.core)
    api(libs.exposed.jdbc)
    api(libs.exposed.kotlin.datetime)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(project(":agent-core-turn"))
    implementation(project(":auth"))
    implementation(project(":openai-json-codec"))
    implementation(project(":tool-spawn-terminal-contract"))
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.kotlin.logging)
}
