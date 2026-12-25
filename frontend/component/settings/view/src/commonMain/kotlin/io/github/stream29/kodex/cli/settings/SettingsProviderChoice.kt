package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption

@Composable
internal fun SettingsRenderer.ProviderChoice(
    fieldKey: String,
    providers: List<ProviderSummary>,
    acpClients: List<AcpClientConfig>,
    responsesId: String?,
    acpId: String?,
    unselected: Boolean,
    boundUnavailable: Boolean,
    enabled: Boolean,
    selectResponses: (String) -> Unit,
    selectAcp: (String) -> Unit,
    selectAutomatic: (() -> Unit)? = null,
) {
    val selectedKey = when {
        unselected -> "staged"
        acpId != null -> "acp:$acpId"
        responsesId != null -> "responses:$responsesId"
        else -> "automatic"
    }
    val options = buildList {
        if (selectAutomatic != null) add(UiChoiceOption("automatic", "Automatic provider"))
        providers.forEach { provider ->
            val key = "responses:${provider.id}"
            if (!boundUnavailable || key != selectedKey) add(UiChoiceOption(key, provider.choiceLabel()))
        }
        acpClients.forEach { client ->
            val key = "acp:${client.id}"
            if (!boundUnavailable || key != selectedKey || !client.online) {
                val label = if (client.online) client.name else "${client.name} (offline)"
                add(UiChoiceOption(key, label, enabled = client.online))
            }
        }
    }
    val missing = options.none { it.key == selectedKey }
    val placeholder = when {
        unselected -> "Select provider"
        acpId != null -> "Unavailable ACP client ($acpId)"
        responsesId != null -> "Unavailable ($responsesId)"
        else -> "Automatic provider"
    }
    Choice(
        fieldKey = fieldKey,
        label = "Provider",
        options = if (missing) options + UiChoiceOption(selectedKey, placeholder, enabled = false) else options,
        selectedKey = selectedKey,
        onSelect = { key ->
            if (options.any { it.key == key && it.enabled }) {
                when {
                    key == "automatic" -> selectAutomatic?.invoke()
                    key.startsWith("responses:") -> selectResponses(key.removePrefix("responses:"))
                    key.startsWith("acp:") -> selectAcp(key.removePrefix("acp:"))
                }
            }
        },
        enabled = enabled,
        supportingText = when {
            unselected -> "Select a provider to apply the environment change."
            missing && (acpId != null || responsesId != null) -> "Selected provider is unavailable. Choose another provider."
            else -> null
        },
    )
}
