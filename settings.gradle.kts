import java.io.File
import org.gradle.api.initialization.Settings
import org.gradle.authentication.http.BasicAuthentication

val composeUiForkVersionRegex = Regex("^1\\.11\\.1-kodex\\.[0-9a-f]{12}$")
val composeUiStagingRepo = providers.gradleProperty("kodex.composeUiStagingRepo")
    .orNull?.trim()?.takeIf(String::isNotEmpty)
val composeUiVersion = providers.gradleProperty("kodex.composeUiVersion")
    .orNull?.trim()?.takeIf(String::isNotEmpty)
if (composeUiStagingRepo != null) {
    require(composeUiVersion != null && composeUiForkVersionRegex.matches(composeUiVersion)) {
        "Using -Pkodex.composeUiStagingRepo requires -Pkodex.composeUiVersion=1.11.1-kodex.<12hex>."
    }
} else if (composeUiVersion != null) {
    require(composeUiForkVersionRegex.matches(composeUiVersion)) {
        "Invalid -Pkodex.composeUiVersion='$composeUiVersion': expected 1.11.1-kodex.<12hex>."
    }
}
val composeUiStagingRepoDir = composeUiStagingRepo?.let { raw ->
    val resolved = File(raw).let { if (it.isAbsolute) it else settingsDir.resolve(it) }.normalize()
    require(resolved.isDirectory) {
        "Missing -Pkodex.composeUiStagingRepo directory: $resolved"
    }
    resolved
}

val composeUiTextForkVersionRegex = Regex("^1\\.11\\.1-kodex\\.[0-9a-f]{12}$")
val composeUiTextStagingRepo = providers.gradleProperty("kodex.composeUiTextStagingRepo")
    .orNull?.trim()?.takeIf(String::isNotEmpty)
val composeUiTextVersion = providers.gradleProperty("kodex.composeUiTextVersion")
    .orNull?.trim()?.takeIf(String::isNotEmpty)
if (composeUiTextStagingRepo != null) {
    require(composeUiTextVersion != null && composeUiTextForkVersionRegex.matches(composeUiTextVersion)) {
        "Using -Pkodex.composeUiTextStagingRepo requires -Pkodex.composeUiTextVersion=1.11.1-kodex.<12hex>."
    }
} else if (composeUiTextVersion != null) {
    require(composeUiTextForkVersionRegex.matches(composeUiTextVersion)) {
        "Invalid -Pkodex.composeUiTextVersion='$composeUiTextVersion': expected 1.11.1-kodex.<12hex>."
    }
}
val composeUiTextStagingRepoDir = composeUiTextStagingRepo?.let { raw ->
    val resolved = File(raw).let { if (it.isAbsolute) it else settingsDir.resolve(it) }.normalize()
    require(resolved.isDirectory) {
        "Missing -Pkodex.composeUiTextStagingRepo directory: $resolved"
    }
    resolved
}

pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("kodex.architecture-settings")
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    repositories {
        if (composeUiStagingRepoDir != null && composeUiVersion != null) {
            exclusiveContent {
                forRepository {
                    maven {
                        name = "kodexComposeUiStaging"
                        url = composeUiStagingRepoDir.toURI()
                    }
                }
                filter {
                    includeVersion(
                        "org.jetbrains.compose.ui",
                        "ui-wasm-js",
                        composeUiVersion,
                    )
                }
            }
        }
        if (composeUiTextStagingRepoDir != null && composeUiTextVersion != null) {
            exclusiveContent {
                forRepository {
                    maven {
                        name = "kodexComposeUiTextStaging"
                        url = composeUiTextStagingRepoDir.toURI()
                    }
                }
                filter {
                    includeVersion(
                        "org.jetbrains.compose.ui",
                        "ui-text-wasm-js",
                        composeUiTextVersion,
                    )
                }
            }
        }
        exclusiveContent {
            forRepository {
                maven {
                    name = "kodexForkPackages"
                    url = uri("https://maven.pkg.github.com/Stream29/Kodex")
                    credentials {
                        username = providers.gradleProperty("gpr.user")
                            .orElse(providers.environmentVariable("GITHUB_ACTOR")).orNull
                        password = providers.gradleProperty("gpr.key")
                            .orElse(providers.environmentVariable("GITHUB_TOKEN")).orNull
                    }
                    authentication {
                        create<BasicAuthentication>("basic")
                    }
                }
            }
            filter {
                includeGroup("com.jakewharton.mosaic")
                includeGroup("io.modelcontextprotocol")
                if (composeUiStagingRepoDir == null) {
                    includeVersionByRegex(
                        "org\\.jetbrains\\.compose\\.ui",
                        "ui-wasm-js",
                        "1\\.11\\.1-kodex\\.[0-9a-f]{12}",
                    )
                }
                if (composeUiTextStagingRepoDir == null) {
                    includeVersionByRegex(
                        "org\\.jetbrains\\.compose\\.ui",
                        "ui-text-wasm-js",
                        "1\\.11\\.1-kodex\\.[0-9a-f]{12}",
                    )
                }
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "Kodex"

includeBuild("lint")
