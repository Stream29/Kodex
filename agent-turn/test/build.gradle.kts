plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-turn-contract"))
    implementation(kotlin("test"))
}
