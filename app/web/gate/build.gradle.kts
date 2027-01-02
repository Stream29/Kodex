import org.jetbrains.kotlin.gradle.dsl.JsModuleKind

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-js-executable")
}

kotlin {
    sourceSets {
        jsMain.dependencies {
            implementation(project(":auth-login"))
            implementation(project(":frontend-web-shell"))
        }
    }
}

configureKodexJsExecutable(
    moduleKind = JsModuleKind.MODULE_ES,
    outputFileName = "browser-auth.js",
    elementsConfigurationName = "browserGateAssetsElements",
)
