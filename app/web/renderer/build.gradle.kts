plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-web")
    id("org.jetbrains.kotlin.plugin.compose")
    alias(libs.plugins.compose.multiplatform)
}

val diagramAssets = registerAssetConsumer("diagramAssets", ":app-web-diagram", "diagramAssetsElements")
val generateEmbeddedDiagramScript = tasks.register<GenerateEmbeddedJsSourceTask>("generateEmbeddedDiagramScript") {
    scriptFile.set(layout.file(diagramAssets.flatMap { it.elements }.map { files -> files.single().asFile }))
    packageName.set("io.github.stream29.kodex.app.ui.compose")
    propertyName.set("EmbeddedMermaidDiagramScript")
    mode.set("inline-html-script")
    outputFile.set(layout.buildDirectory.file("generated/diagram-script/EmbeddedMermaidDiagramScript.kt"))
}

kotlin {
    wasmJs {
        compilations.named("main") {
            compileTaskProvider.configure {
                // The pinned LaTeX renderer has no public KaTeX readiness signal.
                compilerOptions.freeCompilerArgs.add("-Xwarning-level=ERROR_SUPPRESSION:disabled")
            }
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(project(":frontend-component-application-viewmodel"))
            api(project(":frontend-component-application-view"))
            api(project(":frontend-component-history-view"))
            api(project(":frontend-component-settings-view"))
            api(compose.runtime)
        }
        wasmJsMain.dependencies {
            implementation(project(":app-web-theme"))
            implementation(project(":frontend-component-path-picker-view"))
            implementation(project(":frontend-component-schedules-view"))
            implementation(project(":frontend-component-session-catalog-view"))
            implementation(project(":rpc-browser-client"))
            implementation(project(":utils-browser"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-image-inspection"))
            implementation(libs.multiplatform.markdown.core)
            implementation(libs.multiplatform.markdown.m3)
            implementation(libs.latex.renderer)
            implementation(libs.latex.fonts.katex)
            implementation(libs.latex.parser)
            implementation(libs.navigation.event)
            implementation(libs.navigation.event.compose)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
        }
        wasmJsMain {
            kotlin.srcDir(generateEmbeddedDiagramScript.map { it.outputFile.get().asFile.parentFile })
        }
    }
}
