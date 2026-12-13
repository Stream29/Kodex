plugins {
    kotlin("multiplatform")
}

configureCoordinates()
configureComposeWasmUi()
configureWasmNodeCommand()

kotlin {
    configureCompiler()
    configureFrontendTargets()
    configureWasmBrowserKarma(project)
}
