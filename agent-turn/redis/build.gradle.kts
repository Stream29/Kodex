plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-turn-contract"))
    api(project(":utils-redis"))
    testImplementation(project(":agent-turn-test"))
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
