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
            api(project(":agent-session-contract"))
            api(project(":agent-storage-postgres"))
            api(project(":utils-kotlinx-io-coroutines"))
            api(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            implementation(libs.kotlin.logging)
            implementation(project(":agent-runtime-composition"))
            implementation(project(":openai-json-codec"))
            implementation(project(":agent-state-core"))
            implementation(project(":agent-turn-in-memory"))
            implementation(project(":utils-coroutines"))
            implementation(libs.postgresql)
            implementation(libs.hikaricp)
        }
        jvmTest.dependencies {
            implementation(project(":openai-client-test"))
            implementation(project(":agent-storage-core"))
            implementation(project(":agent-session-test"))
            implementation(libs.kotlinx.coroutines.test)
            runtimeOnly(libs.slf4j.simple)
        }
    }
}

val pgSessionTestEnvNames = listOf(
    "KODEX_TEST_PG_HOST",
    "KODEX_TEST_PG_PORT",
    "KODEX_TEST_PG_DB",
    "KODEX_TEST_PG_USER",
    "KODEX_TEST_PG_PASSWORD",
    "KODEX_TEST_PG_RO_USER",
    "KODEX_TEST_PG_RO_PASSWORD",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (envName in pgSessionTestEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
    }
}
