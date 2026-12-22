plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-view")
}

kotlin {
    sourceSets {
        specMain.dependencies {
            api(project(":app-rpc-protocol"))
            api(libs.mosaic.runtime)
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        mosaicMain.dependencies {
            api(project(":utils-terminal-text"))
            implementation(project(":app-component-widgets"))
            implementation(libs.mosaic.animation)
        }
    }
}
