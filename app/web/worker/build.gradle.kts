import org.jetbrains.kotlin.gradle.dsl.JsModuleKind

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-js-executable")
}

val browserBootAssets = registerAssetConsumer(
    configurationName = "browserBootAssets",
    producerProjectPath = ":app-browser-boot",
    producerElementsConfiguration = "browserBootAssetsElements",
)

val generateOfflineBootSource = tasks.register<GenerateEmbeddedJsSourceTask>("generateOfflineBootSource") {
    dependsOn(browserBootAssets)
    scriptFile.set(
        layout.file(
            browserBootAssets.flatMap { it.elements }.map { locations ->
                locations.single().asFile
            },
        ),
    )
    packageName.set("io.github.stream29.kodex.app.web.worker")
    propertyName.set("OfflineRecoveryBootScript")
    mode.set("inline-html-script")
    outputFile.set(layout.buildDirectory.file("generated/embedded-js/OfflineRecoveryBootScript.kt"))
}

kotlin {
    sourceSets {
        jsMain {
            kotlin.srcDir(generateOfflineBootSource.map { it.outputFile.get().asFile.parentFile })
            dependencies {
                implementation(project(":frontend-web-shell"))
            }
        }
    }
}

configureKodexJsExecutable(
    moduleKind = JsModuleKind.MODULE_PLAIN,
    outputFileName = "sw.js",
    elementsConfigurationName = "browserWorkerAssetsElements",
)
