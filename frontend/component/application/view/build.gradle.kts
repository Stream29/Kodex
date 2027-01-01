plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-component-view")
    alias(libs.plugins.compose.multiplatform)
}

val releaseVersion = kodexReleaseVersion
val generateApplicationViewVersion = tasks.register<GenerateKodexVersion>("generateApplicationViewVersion") {
    applicationVersion.set(releaseVersion)
    packageName.set("io.github.stream29.kodex.cli.app")
    outputFile.set(layout.buildDirectory.file("generated/version/ApplicationViewVersion.kt"))
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":frontend-component-application-viewmodel"))
            api(project(":frontend-component-agent-view"))
            api(project(":frontend-component-composer-view"))
            api(project(":frontend-component-history-index-view"))
            api(project(":frontend-component-session-catalog-view"))
            api(project(":frontend-component-widgets"))
            api(project(":environment-protocol"))
            api(libs.kotlinx.datetime)
            api(compose.runtime)
        }
        commonMain {
            kotlin.srcDir(generateApplicationViewVersion.map { it.outputFile.get().asFile.parentFile })
        }
        commonMain.dependencies {
            implementation(project(":agent-core-context-settings"))
            implementation(project(":frontend-component-settings-view"))
            implementation(libs.kotlinx.collections.immutable)
        }
    }
}
