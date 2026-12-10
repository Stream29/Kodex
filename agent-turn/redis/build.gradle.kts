plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-turn-contract"))
    api(project(":utils-redis"))
    implementation(libs.kotlin.logging)
    testImplementation(project(":agent-eventbus"))
    testImplementation(project(":agent-session-test"))
    testImplementation(project(":agent-turn-core"))
    testImplementation(project(":agent-turn-test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)
}

val redisTestEnvNames = listOf(
    "KODEX_TEST_REDIS_URI",
    "KODEX_TEST_REDIS_PASSWORD",
    "KODEX_TEST_REDIS_TLS_URI",
    "KODEX_TEST_REDIS_TLS_PASSWORD",
    "KODEX_TEST_REDIS_TLS_CA_PATH",
    "KODEX_TEST_REDIS_TLS_WRONG_CA_PATH",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (envName in redisTestEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
    }
}
