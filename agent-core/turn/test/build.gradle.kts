plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-core-turn"))
    implementation(kotlin("test"))
}
