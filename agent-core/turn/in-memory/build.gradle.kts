plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":eventbus-contract"))
    api(project(":agent-core-turn"))
    testImplementation(project(":agent-core-turn-test"))
}
