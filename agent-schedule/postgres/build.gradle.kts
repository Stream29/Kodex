plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm-only")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-eventbus"))
            api(project(":agent-schedule-contract"))
            api(project(":agent-storage-postgres"))
            api(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            implementation(libs.postgresql)
            implementation(libs.hikaricp)
            implementation(libs.kotlin.logging)
        }
        jvmTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            runtimeOnly(libs.slf4j.simple)
        }
    }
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
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
    }
}
