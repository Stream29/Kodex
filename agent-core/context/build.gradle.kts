plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain") {
            dependencies {
                api(project(":agent-core-context-settings"))
                api(project(":agent-core-history"))
                api(project(":utils-shell-client"))
                api(libs.kotlinx.coroutines.core)
                api(libs.kotlinx.io.core)
            }
        }
        commonMain.dependencies {
            implementation(libs.kotlinx.datetime)
            implementation(project(":cli-usage"))
        }
        commonTest.dependencies {
            implementation(project(":openai-models"))
            implementation(project(":utils-test-model-dsl"))
        }
    }
}
