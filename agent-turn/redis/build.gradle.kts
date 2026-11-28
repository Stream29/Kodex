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
            api(project(":agent-turn-contract"))
        }
        jvmMain.dependencies {
            implementation(libs.lettuce.core)
            implementation(libs.kotlin.logging)
        }
        jvmTest.dependencies {
            implementation(project(":agent-turn-in-memory"))
            implementation(libs.kotlinx.coroutines.test)
            runtimeOnly(libs.slf4j.simple)
        }
    }
}
