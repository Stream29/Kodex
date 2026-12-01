plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-turn-contract"))
    testImplementation(project(":agent-turn-test"))
    testImplementation(libs.kotlinx.coroutines.test)
}
