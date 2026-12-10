plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-storage-clean-models"))
            api(project(":agent-storage-core"))
            api(project(":agent-state-contract"))
            api(project(":rpc-models"))
            api(libs.kotlinx.coroutines.core)
        }
        commonMain.dependencies {
            implementation(libs.kotlin.logging)
            implementation(project(":env-control-protocol"))
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-rpc-exception"))
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":openai-json-codec"))
        }
        commonTest { kotlin.srcDir("src/historyTestFixtures/kotlin") }
        jvmTest.dependencies {
            runtimeOnly(libs.slf4j.simple)
        }
    }
}
