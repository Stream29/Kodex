package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.validate
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.openai.CustomModelSpec
import io.github.stream29.kodex.openai.OpenAiModelId

/** Operator commands for managing Cloud Backend LLM/tool Providers (`kodex provider ...`). */
public class ProviderCommand : KodexGroupCommand(
    "provider",
    "Manage configured LLM and tool Providers (ChatGPT OAuth and Codex API relays).",
    ProviderListCommand(),
    ProviderAddCodexApiCommand(),
    ProviderUpdateCommand(),
    ProviderDeleteCommand(),
    ProviderTestCommand(),
    ProviderLoginCommand(),
    ProviderRoutingCommand(),
    ProviderModelsCommand(),
    isToolGroup = true,
)

public class ProviderListCommand : KodexToolLeafCommand(
    "list",
    "List all configured Providers and current Tool Routing bindings.",
)

public class ProviderAddCodexApiCommand : KodexToolLeafCommand(
    "add-codex-api",
    "Create a new Codex API / relay Provider using an API key and base URL.",
) {
    public val label: String by option("--label", metavar = "LABEL", help = "Unique Provider label.")
        .convert { it.trim().also { v -> if (v.isEmpty()) fail("Provider label must not be blank.") } }
        .required()

    public val baseUrl: String by option("--base-url", metavar = "URL", help = "Base URL of the Codex API / relay endpoint.")
        .convert { it.trim().also { v -> if (v.isEmpty()) fail("Base URL must not be blank.") } }
        .required()

    public val apiKey: String? by option("--api-key", metavar = "KEY", help = "API key secret (or pass --api-key-stdin).")

    public val apiKeyStdin: Boolean by option("--api-key-stdin", help = "Read the API key secret from standard input.").flag()

    public val capabilities: List<ProviderCapability> by option(
        "--capability",
        metavar = "CAP",
        help = "Repeatable capability (llm, image). Defaults to llm.",
    ).convert { parseCliProviderCapability(it) }.multiple()

    public val compaction: String? by option(
        "--compaction",
        metavar = "MODE",
        help = "Compaction strategy: local_summary (default), remote_v2, or disabled.",
    )

    public val summaryModel: OpenAiModelId? by option(
        "--summary-model",
        metavar = "MODEL",
        help = "Optional summary model slug for local_summary compaction.",
    ).convert { it.trim().also { v -> if (v.isEmpty()) fail("Summary model must not be blank.") }.let(::OpenAiModelId) }

    public val imageModel: String? by option(
        "--image-model",
        metavar = "MODEL",
        help = "Optional image generation model slug for this provider.",
    )

    public val customModels: List<CustomModelSpec> by option(
        "--custom-model",
        metavar = "ID[:CTX[:PCT]]",
        help = "Repeatable custom model spec (id, optional :context_window_tokens, optional :effective_percent).",
    ).convert { parseCliCustomModelSpec(it) }.multiple()

    override fun validate() {
        if ((apiKey == null) == !apiKeyStdin) {
            throw UsageError("Provide exactly one of --api-key or --api-key-stdin.")
        }
        if (apiKey != null && apiKey!!.isBlank()) {
            throw UsageError("API key must not be blank.", paramName = "--api-key")
        }
        parseCliCompactionStrategy(compaction, summaryModel)
    }
}

public class ProviderUpdateCommand : KodexToolLeafCommand(
    "update",
    "Update an existing Provider's label, capabilities, compaction strategy, endpoint, API key, or custom models.",
) {
    public val providerId: String by argument("id", help = "Provider ID.")
        .validate { if (it.isBlank()) fail("Provider ID must not be blank.") }

    public val label: String? by option("--label", metavar = "LABEL", help = "New unique label.")
        .convert { it.trim().also { v -> if (v.isEmpty()) fail("Provider label must not be blank.") } }

    public val baseUrl: String? by option("--base-url", metavar = "URL", help = "New base URL (Codex API providers only).")
        .convert { it.trim().also { v -> if (v.isEmpty()) fail("Base URL must not be blank.") } }

    public val apiKey: String? by option("--api-key", metavar = "KEY", help = "New API key secret (Codex API providers only).")
    public val apiKeyStdin: Boolean by option("--api-key-stdin", help = "Read the replacement API key from standard input.").flag()

    public val capabilities: List<ProviderCapability> by option(
        "--capability",
        metavar = "CAP",
        help = "Replace enabled capabilities (repeatable: llm, web_search, image).",
    ).convert { parseCliProviderCapability(it) }.multiple()

    public val compaction: String? by option(
        "--compaction",
        metavar = "MODE",
        help = "Compaction strategy: local_summary, remote_v2, or disabled.",
    )

    public val summaryModel: OpenAiModelId? by option(
        "--summary-model",
        metavar = "MODEL",
        help = "Summary model slug when --compaction local_summary is specified.",
    ).convert { it.trim().also { v -> if (v.isEmpty()) fail("Summary model must not be blank.") }.let(::OpenAiModelId) }

    public val imageModel: String? by option("--image-model", metavar = "MODEL", help = "Set image generation model slug.")
    public val clearImageModel: Boolean by option("--clear-image-model", help = "Clear custom image model override.").flag()

    public val customModels: List<CustomModelSpec> by option(
        "--custom-model",
        metavar = "ID[:CTX[:PCT]]",
        help = "Replace custom model specs (repeatable).",
    ).convert { parseCliCustomModelSpec(it) }.multiple()
    public val clearCustomModels: Boolean by option("--clear-custom-models", help = "Clear all custom model specs.").flag()

    override fun validate() {
        if (apiKey != null && apiKeyStdin) {
            throw UsageError("Cannot combine --api-key with --api-key-stdin.")
        }
        if (imageModel != null && clearImageModel) {
            throw UsageError("Cannot combine --image-model with --clear-image-model.")
        }
        if (customModels.isNotEmpty() && clearCustomModels) {
            throw UsageError("Cannot combine --custom-model with --clear-custom-models.")
        }
        if (compaction != null) {
            parseCliCompactionStrategy(compaction, summaryModel)
        } else if (summaryModel != null) {
            throw UsageError("--summary-model requires --compaction local_summary.", paramName = "--summary-model")
        }
    }
}

public class ProviderDeleteCommand : KodexToolLeafCommand(
    "delete",
    "Delete a stored Provider and reconcile settings references.",
) {
    public val providerId: String by argument("id", help = "Provider ID to delete.")
        .validate { if (it.isBlank()) fail("Provider ID must not be blank.") }
}

public class ProviderTestCommand : KodexToolLeafCommand(
    "test",
    "Test connectivity and /models availability for a configured Provider.",
) {
    public val providerId: String by argument("id", help = "Provider ID to test.")
        .validate { if (it.isBlank()) fail("Provider ID must not be blank.") }
}

public class ProviderLoginCommand : KodexToolLeafCommand(
    "login",
    "Add a new ChatGPT OAuth Provider or re-login an existing one via Device Code Flow.",
) {
    public val label: String? by option(
        "--label",
        metavar = "LABEL",
        help = "Optional unique label for a newly created ChatGPT OAuth Provider.",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Provider label must not be blank.") else trimmed
    }

    public val reloginProviderId: String? by option(
        "--relogin",
        metavar = "ID",
        help = "Re-authenticate an existing ChatGPT OAuth Provider ID instead of creating a new entry.",
    ).convert {
        val trimmed = it.trim()
        if (trimmed.isEmpty()) fail("Provider ID must not be blank.") else trimmed
    }

    override fun validate() {
        if (label != null && reloginProviderId != null) {
            throw UsageError("--label cannot be combined with --relogin.")
        }
    }
}

public class ProviderRoutingCommand : KodexToolLeafCommand(
    "routing",
    "Inspect or update global Tool Routing bindings (Web Search and Image Generation providers).",
) {
    public val webSearchProviderId: String? by option(
        "--web-search",
        metavar = "ID|none",
        help = "Set Web Search provider ID, or 'none' to disable.",
    )

    public val imageProviderId: String? by option(
        "--image",
        metavar = "ID|none",
        help = "Set Image Generation provider ID, or 'none' to disable.",
    )
}

public class ProviderModelsCommand : KodexGroupCommand(
    "models",
    "Manage per-provider model catalogs.",
    ProviderModelsRefreshCommand(),
    isToolGroup = true,
)

public class ProviderModelsRefreshCommand : KodexToolLeafCommand(
    "refresh",
    "Refresh the cached model catalog for a specific Provider.",
) {
    public val providerId: String by argument("id", help = "Provider ID.")
        .validate { if (it.isBlank()) fail("Provider ID must not be blank.") }
}

internal fun parseCliProviderCapability(raw: String): ProviderCapability = when (raw.trim().lowercase()) {
    "llm" -> ProviderCapability.Llm
    "web_search", "web-search", "websearch" -> ProviderCapability.WebSearch
    "image" -> ProviderCapability.Image
    else -> throw UsageError("Unknown capability '$raw'; expected llm, web_search, or image.")
}

internal fun parseCliCompactionStrategy(
    mode: String?,
    summaryModel: OpenAiModelId?,
): ProviderCompactionStrategy? {
    val normalized = mode?.trim()?.lowercase() ?: return null
    return when (normalized) {
        "remote_v2", "remote-v2", "remotev2" -> {
            if (summaryModel != null) throw UsageError("--summary-model is only valid with local_summary.")
            ProviderCompactionStrategy.RemoteV2
        }
        "local_summary", "local-summary", "localsummary" ->
            ProviderCompactionStrategy.LocalSummary(summaryModel = summaryModel)
        "disabled" -> {
            if (summaryModel != null) throw UsageError("--summary-model is only valid with local_summary.")
            ProviderCompactionStrategy.Disabled
        }
        else -> throw UsageError("Unknown compaction strategy '$mode'; expected remote_v2, local_summary, or disabled.")
    }
}

internal fun parseCliCustomModelSpec(raw: String): CustomModelSpec {
    val parts = raw.split(':')
    val id = parts.firstOrNull()?.trim().orEmpty()
    if (id.isEmpty()) throw UsageError("Custom model spec '$raw' must start with a non-blank model ID.")
    val ctx = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        it.toLongOrNull()?.takeIf { v -> v > 0L }
            ?: throw UsageError("Invalid context_window_tokens '$it' in custom model spec '$raw'.")
    }
    val pct = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        it.toLongOrNull()?.takeIf { v -> v in 1L..100L }
            ?: throw UsageError("Invalid effective_context_window_percent '$it' in custom model spec '$raw'.")
    }
    return CustomModelSpec(
        id = id,
        contextWindowTokens = ctx,
        effectiveContextWindowPercent = pct,
    )
}
