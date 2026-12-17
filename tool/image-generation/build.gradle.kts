plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":openai-models"))
    api(project(":rpc-models"))
    api(project(":openai-client"))
    implementation(project(":utils-images"))
}
