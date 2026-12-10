plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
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
    testImplementation(project(":agent-storage-in-memory"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(libs.kotlinx.coroutines.test)
}
