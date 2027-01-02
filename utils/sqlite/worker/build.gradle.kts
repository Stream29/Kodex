import org.jetbrains.kotlin.gradle.dsl.JsModuleKind

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-js-executable")
}

configureKodexJsExecutable(
    moduleKind = JsModuleKind.MODULE_ES,
    outputFileName = "kodex-sqlite.worker.js",
    elementsConfigurationName = "sqliteWorkerAssetsElements",
)
