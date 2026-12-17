plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-core-turn"))
    api(project(":utils-redis"))
}
