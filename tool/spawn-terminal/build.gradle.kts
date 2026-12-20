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
                api(project(":tool-spawn-terminal-contract"))
                api(project(":openai-models"))
                api(libs.kotlinx.schema.json)
            }
        }
        commonTest.dependencies {
            implementation(project(":agent-core-history"))
            implementation(project(":utils-shell-client"))
            implementation(project(":utils-test-model-dsl"))
            implementation(libs.kotlinx.serialization.json)
        }
        jvmMain.dependencies {
            api(project(":terminal"))
            api(project(":environment-host"))
            implementation(libs.kotlin.logging)
        }
    }
}
