plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":eventing-contract"))
    api(project(":agent-core-turn"))
    api(project(":utils-redis"))
}
