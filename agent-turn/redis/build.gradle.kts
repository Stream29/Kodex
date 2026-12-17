plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-turn-contract"))
    api(project(":utils-redis"))
}
