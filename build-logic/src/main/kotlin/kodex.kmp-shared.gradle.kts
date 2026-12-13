plugins {
    kotlin("multiplatform")
}

configureCoordinates()
configureWasmNodeCommand()

kotlin {
    configureCompiler()
    configureFrontendTargets()
    configureWasmBrowserKarma(project)
}
