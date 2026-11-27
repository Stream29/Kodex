plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain") {
            dependencies {
                api(project(":openai-models"))
                api(libs.kotlinx.serialization.json)
                api(libs.tomlkt)
                api(project(":utils-kotlinx-io-coroutines"))
                api(libs.kotlinx.io.core)
            }
        }
        commonMain.dependencies {
            implementation(project(":openai-json-codec"))
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
