plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-schedule"))
    api(project(":eventing-contract"))
    api(project(":eventing-postgres"))
    api(project(":agent-schedule-contract"))
    api(project(":agent-session-models"))
    api(project(":agent-core-storage-postgres"))
    implementation(project(":agent-core-turn"))
    api(project(":scheduler-contract"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
