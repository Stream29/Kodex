import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension

public const val KODEX_COMPOSE_UI_STAGING_REPO_PROPERTY: String = "kodex.composeUiStagingRepo"
public const val KODEX_COMPOSE_UI_VERSION_PROPERTY: String = "kodex.composeUiVersion"
public const val KODEX_COMPOSE_UI_TEXT_STAGING_REPO_PROPERTY: String = "kodex.composeUiTextStagingRepo"
public const val KODEX_COMPOSE_UI_TEXT_VERSION_PROPERTY: String = "kodex.composeUiTextVersion"

private val KODEX_COMPOSE_FORK_VERSION_REGEX: Regex = Regex("^1\\.11\\.1-kodex\\.[0-9a-f]{12}$")

public fun isKodexComposeUiTextForkVersion(version: String): Boolean =
    KODEX_COMPOSE_FORK_VERSION_REGEX.matches(version)

public fun Project.resolveComposeUiWasmVersion(): String {
    val stagingRepo = providers.gradleProperty(KODEX_COMPOSE_UI_STAGING_REPO_PROPERTY)
        .orNull?.trim()?.takeIf(String::isNotEmpty)
    val overrideVersion = providers.gradleProperty(KODEX_COMPOSE_UI_VERSION_PROPERTY)
        .orNull?.trim()?.takeIf(String::isNotEmpty)
    if (stagingRepo != null && overrideVersion == null) {
        throw GradleException(
            "Property -P$KODEX_COMPOSE_UI_STAGING_REPO_PROPERTY requires " +
                "-P$KODEX_COMPOSE_UI_VERSION_PROPERTY=1.11.1-kodex.<12hex>.",
        )
    }
    if (overrideVersion != null) {
        if (!KODEX_COMPOSE_FORK_VERSION_REGEX.matches(overrideVersion)) {
            throw GradleException(
                "Invalid -P$KODEX_COMPOSE_UI_VERSION_PROPERTY='$overrideVersion': " +
                    "expected 1.11.1-kodex.<12hex>.",
            )
        }
        return overrideVersion
    }
    return extensions.getByType(VersionCatalogsExtension::class.java)
        .named("libs").findVersion("compose-ui-wasm").get().requiredVersion
}

public fun Project.resolveComposeUiTextWasmVersion(): String {
    val stagingRepo = providers.gradleProperty(KODEX_COMPOSE_UI_TEXT_STAGING_REPO_PROPERTY)
        .orNull?.trim()?.takeIf(String::isNotEmpty)
    val overrideVersion = providers.gradleProperty(KODEX_COMPOSE_UI_TEXT_VERSION_PROPERTY)
        .orNull?.trim()?.takeIf(String::isNotEmpty)
    if (stagingRepo != null && overrideVersion == null) {
        throw GradleException(
            "Property -P$KODEX_COMPOSE_UI_TEXT_STAGING_REPO_PROPERTY requires " +
                "-P$KODEX_COMPOSE_UI_TEXT_VERSION_PROPERTY=1.11.1-kodex.<12hex>.",
        )
    }
    if (overrideVersion != null) {
        if (!isKodexComposeUiTextForkVersion(overrideVersion)) {
            throw GradleException(
                "Invalid -P$KODEX_COMPOSE_UI_TEXT_VERSION_PROPERTY='$overrideVersion': " +
                    "expected 1.11.1-kodex.<12hex>.",
            )
        }
        return overrideVersion
    }
    return extensions.getByType(VersionCatalogsExtension::class.java)
        .named("libs").findVersion("compose-ui-text-wasm").get().requiredVersion
}

internal fun Project.configureComposeWasmUi() {
    val uiVersion = resolveComposeUiWasmVersion()
    val uiTextVersion = resolveComposeUiTextWasmVersion()
    val forceUiTextFork = isKodexComposeUiTextForkVersion(uiTextVersion)
    configurations.configureEach {
        // Keep the official roots and non-Wasm variants; replace only the Wasm leaves.
        resolutionStrategy.force("org.jetbrains.compose.ui:ui-wasm-js:$uiVersion")
        if (forceUiTextFork) {
            resolutionStrategy.force("org.jetbrains.compose.ui:ui-text-wasm-js:$uiTextVersion")
        }
    }
}
