plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-tests")
    id("kodex.kmp-web")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

val prepareMermaidTestAssets = tasks.register<DownloadMermaidAssets>("prepareMermaidTestAssets") {
    destination.set(layout.buildDirectory.dir("generated/wasm-test-mermaid"))
}

kotlin {
    wasmJs {
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    useConfigDirectory(projectDir.resolve("src/wasmJsTest/karma.config.d"))
                }
            }
        }
        compilations.named("main") {
            compileTaskProvider.configure {
                // The pinned LaTeX renderer has no public KaTeX readiness signal.
                compilerOptions.freeCompilerArgs.add("-Xwarning-level=ERROR_SUPPRESSION:disabled")
            }
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(project(":app-component-application-viewmodel"))
            api(project(":app-component-application-view"))
            api(project(":app-component-history-view"))
            api(project(":app-component-settings-view"))
            api(compose.runtime)
        }
        wasmJsMain.dependencies {
            implementation(project(":app-web-theme"))
            implementation(project(":app-component-path-picker-view"))
            implementation(project(":app-component-schedules-view"))
            implementation(project(":app-component-session-catalog-view"))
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
        wasmJsTest {
            resources.srcDir(prepareMermaidTestAssets.flatMap { it.destination })
        }
    }
}
