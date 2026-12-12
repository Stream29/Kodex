plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-session-contract"))
    api(project(":agent-storage-postgres"))
    api(project(":agent-turn-contract"))
    api(project(":utils-kotlinx-io-coroutines"))
    api(project(":utils-redis"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
    api(project(":agent-runtime-composition"))
    implementation(project(":agent-eventbus"))
    implementation(project(":openai-json-codec"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-rpc-exception"))
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":agent-storage-core"))
    testImplementation(project(":agent-session-test"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)
}

val sessionTestEnvNames = listOf(
    "KODEX_TEST_PG_HOST",
    "KODEX_TEST_PG_PORT",
    "KODEX_TEST_PG_DB",
    "KODEX_TEST_PG_USER",
    "KODEX_TEST_PG_PASSWORD",
    "KODEX_TEST_PG_RO_USER",
    "KODEX_TEST_PG_RO_PASSWORD",
    "KODEX_TEST_REDIS_URI",
    "KODEX_TEST_REDIS_PASSWORD",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (envName in sessionTestEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
        inputs.property(envName, providers.environmentVariable(envName).orElse(""))
    }
}
