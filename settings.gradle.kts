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

val declaredModulePaths = mutableSetOf<String>()

class ModuleTreeScope(
    private val settings: Settings,
    private val segments: List<String>,
    private val declaredPaths: MutableSet<String>,
) {
    private val path = segments.joinToString("/")

    init {
        require(segments.isNotEmpty() && segments.all { it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) }) {
            "Invalid module path: $path"
        }
        require(segments.none { it == "spec" || it == "impl" }) {
            "Use business module names (contract for shared protocol or cycle-breaking boundaries): $path"
        }
        val directory = settings.settingsDir.resolve(path)
        require(directory.isDirectory) { "Missing module directory: $path" }
        require(declaredPaths.add(path)) { "Duplicate declared module path: $path" }
        if (directory.resolve("build.gradle.kts").isFile) {
            val projectPath = ":${segments.joinToString("-")}"
            require(settings.findProject(projectPath) == null) {
                "Duplicate module path or flat project ID: $path -> $projectPath"
            }
            settings.include(projectPath)
            settings.project(projectPath).projectDir = directory
        }
    }

    fun moduleTree(name: String, block: ModuleTreeScope.() -> Unit) {
        ModuleTreeScope(settings, segments + name, declaredPaths).block()
    }

    fun module(name: String) {
        require(name.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*"))) { "Invalid module segment: $name" }
        val childPath = "$path/$name"
        require(settings.settingsDir.resolve("$childPath/build.gradle.kts").isFile) {
            "Leaf module requires build.gradle.kts: $childPath"
        }
        ModuleTreeScope(settings, segments + name, declaredPaths)
    }
}

fun Settings.moduleTree(name: String, block: ModuleTreeScope.() -> Unit) {
    ModuleTreeScope(this, listOf(name), declaredModulePaths).block()
}

moduleTree("acp") {
    module("contract")
    module("backend")
}

moduleTree("agent-core") {
    moduleTree("context") {
        module("settings")
    }
    moduleTree("execution") {
        module("test")
    }
    module("history")
    moduleTree("runtime") {
        module("contract")
    }
    module("state")
    moduleTree("storage") {
        module("in-memory")
        module("postgres")
    }
    moduleTree("turn") {
        module("in-memory")
        module("redis")
        module("test")
        module("watchdog")
    }
}

moduleTree("eventbus") {
    module("contract")
    module("postgres")
}

moduleTree("agent-schedule") {
    module("contract")
    module("postgres")
}

moduleTree("agent-session") {
    module("postgres")
    module("contract")
}

moduleTree("cli") {
    module("server")
}

moduleTree("app") {
    moduleTree("backend") {
        module("persistence")
    }
    module("cli")
    module("launcher")
    module("client-agent")
    module("cloud-backend")
    moduleTree("component") {
        moduleTree("agent") {
            module("contract")
            module("view")
        }
        moduleTree("application") {
            module("view")
            module("viewmodel")
        }
        moduleTree("composer") {
            module("view")
            module("viewmodel")
        }
        moduleTree("history") {
            module("view")
            module("viewmodel")
        }
        moduleTree("history-index") {
            module("view")
            module("viewmodel")
        }
        moduleTree("path-picker") {
            module("view")
            module("viewmodel")
        }
        moduleTree("request-user-input") {
            module("viewmodel")
        }
        moduleTree("runtime-configuration") {
            module("viewmodel")
        }
        moduleTree("schedules") {
            module("view")
            module("viewmodel")
        }
        moduleTree("session") {
            module("contract")
        }
        moduleTree("session-catalog") {
            module("view")
            module("viewmodel")
        }
        moduleTree("settings") {
            module("view")
            module("viewmodel")
        }
        module("widgets")
    }
    moduleTree("rpc") {
        module("protocol")
    }
    moduleTree("tui") {
        module("components")
        module("host")
        module("renderer")
    }
    moduleTree("web") {
        module("renderer")
        module("theme")
    }
}

moduleTree("auth") {}

moduleTree("provider") {}

moduleTree("environment") {
    module("protocol")
    module("host")
}

moduleTree("mcp") {
    module("contract")
    module("backend")
    module("cloud")
}

moduleTree("openai") {
    moduleTree("account-usage") {
        module("backend")
    }
    module("client")
    module("json-codec")
    module("model-catalog")
    module("models")
}

moduleTree("rpc") {
    module("browser-client")
    module("client")
    module("models")
}

moduleTree("scheduler") {
    module("contract")
    module("postgres")
    module("in-memory")
}

moduleTree("shell") {}

moduleTree("terminal") {}

moduleTree("tool") {
    moduleTree("apply-patch") {
        module("backend")
    }
    moduleTree("await-event") {
        module("backend")
    }
    module("core")
    module("intent-name")
    moduleTree("read-media") {
        module("contract")
    }
    moduleTree("request-user-input") {
        module("backend")
    }
    moduleTree("spawn-terminal") {
        module("contract")
        module("backend")
    }
}

moduleTree("utils") {
    module("coroutines")
    module("external-url")
    module("image-inspection")
    module("images")
    module("kotlinx-io-coroutines")
    module("kotlinx-io-serialization")
    module("ktor-client-ext")
    module("local-storage")
    moduleTree("logging") {
        module("backend-scope")
    }
    module("os-environment")
    module("patch")
    module("process-client")
    module("redis")
    module("rpc-exception")
    moduleTree("shell-client") {
        module("system")
    }
    module("sqlite")
    module("terminal-text")
    module("test-model-dsl")
    module("zlib")
}
