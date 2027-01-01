plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-core-turn"))
    api(project(":agent-core-storage"))
    api(project(":utils-redis"))
    implementation(project(":utils-coroutines"))
    implementation(libs.kotlin.logging)
    runtimeOnly("org.slf4j:slf4j-api:${libs.versions.slf4j.get()}")
}
