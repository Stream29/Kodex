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
                api(project(":openai-models"))
                api(project(":utils-kotlinx-io-coroutines"))
                api(project(":utils-patch"))
            }
        }
        commonTest.dependencies {
            implementation(project(":agent-core-history"))
            implementation(project(":openai-json-codec"))
        }
        jvmMain.dependencies {
            api(project(":tool-core"))
            api(project(":environment-host"))
        }
    }
}
