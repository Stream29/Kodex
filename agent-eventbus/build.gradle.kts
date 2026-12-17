plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-session-contract"))
    api(project(":agent-turn-contract"))
    api(project(":openai-models"))
    api(project(":tool-request-user-input"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.exposed.jdbc)
    implementation(project(":agent-storage-postgres"))
}
