plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":eventbus-contract"))
    api(project(":agent-core-runtime-contract"))
    api(project(":app-rpc-protocol"))
    api(project(":rpc-models"))
}
