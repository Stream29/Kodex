import org.jetbrains.kotlin.gradle.dsl.JsModuleKind

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-js-executable")
}

configureKodexJsExecutable(
    moduleKind = JsModuleKind.MODULE_COMMONJS,
    outputFileName = "kodex-preview-head.js",
    elementsConfigurationName = "previewHeadAssetsElements",
    useProductionWebpack = true,
)
