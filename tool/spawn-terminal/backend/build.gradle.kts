plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":tool-spawn-terminal"))
    api(project(":terminal"))
    api(project(":environment-host"))
    implementation(project(":shell"))
    implementation(project(":eventbus-contract"))
    implementation(libs.kotlin.logging)
}
