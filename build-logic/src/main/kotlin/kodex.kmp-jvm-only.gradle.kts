plugins {
    kotlin("multiplatform")
}

configureCoordinates()

kotlin {
    configureCompiler()
    configureJvmBackendTarget()
}
