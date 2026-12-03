plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":tool-read-media-contract"))
    api(project(":tool-core"))
    api(project(":utils-images"))
    api(project(":utils-kotlinx-io-coroutines"))
}
