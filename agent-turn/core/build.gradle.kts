plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-turn-contract"))
    api(project(":agent-storage-core"))
    api(project(":utils-redis"))
    implementation(libs.kotlin.logging)
    runtimeOnly("org.slf4j:slf4j-api:${libs.versions.slf4j.get()}")
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":agent-turn-test"))
    testImplementation(libs.kotlinx.coroutines.test)
}
