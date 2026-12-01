plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm-only")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-storage-core"))
            api(libs.exposed.core)
            api(libs.exposed.jdbc)
            api(libs.exposed.kotlin.datetime)
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
        }
        jvmMain.dependencies {
            implementation(project(":openai-json-codec"))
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

val pgTestEnvNames = listOf(
    "KODEX_TEST_PG_HOST",
    "KODEX_TEST_PG_PORT",
    "KODEX_TEST_PG_DB",
    "KODEX_TEST_PG_USER",
    "KODEX_TEST_PG_PASSWORD",
    "KODEX_TEST_PG_RO_USER",
    "KODEX_TEST_PG_RO_PASSWORD",
    "KODEX_TEST_PG_TLS_PORT",
    "KODEX_TEST_PG_TLS_CA",
    "KODEX_TEST_PG_TLS_WRONG_CA",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (envName in pgTestEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
    }
}
