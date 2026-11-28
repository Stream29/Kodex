plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-turn-contract"))
            api(project(":agent-storage-core"))
            api(project(":agent-session-contract"))
            api(project(":utils-mq"))
        }
        commonMain.dependencies {
            implementation(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(project(":agent-turn-in-memory"))
            implementation(project(":agent-storage-in-memory"))
            implementation(project(":agent-session-test"))
            implementation(project(":utils-mq-test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
