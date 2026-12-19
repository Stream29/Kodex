plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":tool-read-media-contract"))
    api(project(":openai-models"))
    api(project(":tool-core"))
    api(project(":environment-host"))
    implementation(project(":utils-images"))
}
