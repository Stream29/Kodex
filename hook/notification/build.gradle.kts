plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-cli")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":rpc-models"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonMain.dependencies {
            api(project(":utils-shell-client-system"))
            implementation(project(":utils-coroutines"))
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":utils-kotlinx-io-coroutines"))
        }
        jvmTest.dependencies {
            implementation(project(":agent-eventbus"))
            implementation(project(":agent-storage-in-memory"))
            implementation(project(":agent-turn-in-memory"))
            runtimeOnly(libs.slf4j.simple)
        }
    }
}

tasks.register("test") {
    dependsOn("jvmTest")
}
