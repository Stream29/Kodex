plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-turn-contract"))
    api(project(":agent-storage-core"))
    api(project(":agent-session-contract"))
    api(project(":utils-mq"))
    implementation(libs.kotlin.logging)
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":agent-storage-in-memory"))
    testImplementation(project(":agent-session-test"))
    testImplementation(project(":utils-mq-test"))
    testImplementation(libs.kotlinx.coroutines.test)
}
