plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":eventbus-contract"))
    api(project(":agent-core-turn"))
    api(project(":utils-redis"))
}
