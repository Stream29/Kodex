plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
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
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)
}

val pgScheduleTestEnvNames = listOf(
    "KODEX_TEST_PG_HOST",
    "KODEX_TEST_PG_PORT",
    "KODEX_TEST_PG_DB",
    "KODEX_TEST_PG_USER",
    "KODEX_TEST_PG_PASSWORD",
    "KODEX_TEST_PG_RO_USER",
    "KODEX_TEST_PG_RO_PASSWORD",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (envName in pgScheduleTestEnvNames) {
        val configured = providers.environmentVariable(envName)
        configured.orNull?.let { value ->
            environment(envName, value)
        }
        inputs.property(envName, configured.orElse(""))
    }
}
