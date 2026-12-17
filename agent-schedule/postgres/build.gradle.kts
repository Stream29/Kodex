plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-schedule-contract"))
    api(project(":agent-storage-postgres"))
    implementation(project(":agent-turn-contract"))
    implementation(project(":scheduler-contract"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.kotlin.logging)
}
