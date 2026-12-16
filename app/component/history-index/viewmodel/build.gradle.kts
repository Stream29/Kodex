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
            api(project(":app-component-history-viewmodel"))
            api(project(":agent-storage-core"))
            api(project(":agent-storage-clean-models"))
            api(libs.kotlinx.coroutines.core)
        }
        commonMain.dependencies {
            implementation(project(":utils-coroutines"))
        }
        commonTest.dependencies {
            implementation(project(":rpc-models"))
            implementation(project(":utils-coroutines"))
            implementation(libs.kotlinx.coroutines.test)
        }
        commonTest { kotlin.srcDir("../../history/viewmodel/src/historyTestFixtures/kotlin") }
    }
}
