plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":tool-apply-patch"))
    api(project(":tool-core"))
    api(project(":environment-host"))
}
