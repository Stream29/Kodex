plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-schedule"))
    api(project(":eventbus-contract"))
    api(project(":eventbus-postgres"))
    api(project(":agent-schedule-contract"))
    api(project(":agent-core-storage-postgres"))
    implementation(project(":agent-core-turn"))
    implementation(project(":scheduler-contract"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.kotlin.logging)
}
