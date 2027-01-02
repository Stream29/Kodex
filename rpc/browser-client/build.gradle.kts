plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-web")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":rpc-protocol"))
            api(project(":rpc-client"))
        }
        wasmJsMain.dependencies {
            implementation(project(":utils-browser"))
            implementation(libs.kotlinx.browser)
        }
    }
}
