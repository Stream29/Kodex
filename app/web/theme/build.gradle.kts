plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-web")
    id("org.jetbrains.kotlin.plugin.compose")
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(compose.runtime)
            api(compose.ui)
        }
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(compose.components.resources)
            implementation(compose.material3)
        }
        wasmJsMain.dependencies {
            implementation(project(":utils-browser"))
        }
    }
}

compose.resources {
    packageOfResClass = "io.github.stream29.kodex.app.ui.browser.resources"
}
