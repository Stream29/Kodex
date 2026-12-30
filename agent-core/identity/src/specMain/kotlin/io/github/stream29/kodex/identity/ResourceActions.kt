package io.github.stream29.kodex.identity

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val MaxEnvironmentIdLength: Int = 128

private fun validateResourceId(label: String, value: String) {
    require(value.isNotBlank()) { "$label ID must not be blank." }
    require('\u0000' !in value) { "$label ID must not contain NUL." }
}

private fun validateEnvironmentResourceId(value: String) {
    require(value.isNotBlank()) { "EnvironmentId must not be blank." }
    require(value.length <= MaxEnvironmentIdLength) {
        "EnvironmentId exceeds maximum length of $MaxEnvironmentIdLength: ${value.length}"
    }
    require('\u0000' !in value) { "EnvironmentId must not contain NUL." }
}

/** Closed resource families eligible for tenant-scoped role authorization (R4c §4). */
@Serializable
public enum class ResourceKind(public val wireName: String) {
    @SerialName("provider") Provider("provider"),
    @SerialName("environment") Environment("environment"),
    @SerialName("mcp") Mcp("mcp"),
    @SerialName("acp") Acp("acp"),
    ;

    public companion object {
        private val byWireName: Map<String, ResourceKind> = entries.associateBy(ResourceKind::wireName)

        public fun fromWireNameOrNull(raw: String?): ResourceKind? = raw?.let(byWireName::get)
    }
}

/**
 * Tenant-scoped stable identity key for an authorizable resource (R4c §3, §7).
 *
 * Excludes name-based selectors (such as MCP server names) and Platform resources,
 * which do not accept tenant role grants. Equality is scoped to `(kind, tenantId, resourceId)`.
 *
 * This kernel model is distinct from `io.github.stream29.kodex.rpc.contract.http.ResourceRef`
 * in `:settings-contract` to avoid introducing a reverse module dependency.
 */
@Serializable
public sealed interface ResourceRef {
    public val tenantId: TenantId
    public val kind: ResourceKind
    public val resourceId: String

    public fun belongsTo(tenantId: TenantId): Boolean = this.tenantId == tenantId

    public fun requireTenant(tenantId: TenantId) {
        require(belongsTo(tenantId)) {
            "Resource belongs to tenant '${this.tenantId}', expected '$tenantId'."
        }
    }

    public fun accepts(action: ResourceAction): Boolean = action.kind == kind

    public fun accepts(actionSet: ResourceActionSet): Boolean = actionSet.kind == kind

    public fun requireAction(action: ResourceAction) {
        require(accepts(action)) {
            "Action '${action.wireName}' (${action.kind.wireName}) is not valid for resource kind '${kind.wireName}'."
        }
    }

    public fun requireActionSet(actionSet: ResourceActionSet) {
        require(accepts(actionSet)) {
            "Action set for '${actionSet.kind.wireName}' is not valid for resource kind '${kind.wireName}'."
        }
    }

    @Serializable
    @SerialName("provider")
    public data class Provider(
        override val tenantId: TenantId,
        public val providerId: String,
    ) : ResourceRef {
        init {
            validateResourceId("Provider", providerId)
        }

        override val kind: ResourceKind
            get() = ResourceKind.Provider

        override val resourceId: String
            get() = providerId
    }

    @Serializable
    @SerialName("environment")
    public data class Environment(
        override val tenantId: TenantId,
        public val environmentId: String,
    ) : ResourceRef {
        init {
            validateEnvironmentResourceId(environmentId)
        }

        override val kind: ResourceKind
            get() = ResourceKind.Environment

        override val resourceId: String
            get() = environmentId
    }

    @Serializable
    @SerialName("mcp")
    public data class Mcp(
        override val tenantId: TenantId,
        public val serverId: String,
    ) : ResourceRef {
        init {
            validateResourceId("MCP server", serverId)
        }

        override val kind: ResourceKind
            get() = ResourceKind.Mcp

        override val resourceId: String
            get() = serverId
    }

    @Serializable
    @SerialName("acp")
    public data class Acp(
        override val tenantId: TenantId,
        public val clientId: String,
    ) : ResourceRef {
        init {
            validateResourceId("ACP client", clientId)
        }

        override val kind: ResourceKind
            get() = ResourceKind.Acp

        override val resourceId: String
            get() = clientId
    }
}

/**
 * System-defined action applicable to a single [ResourceKind] (R4c §4).
 *
 * Actions are strictly non-implying: `manage` is a distinct high-trust configuration action
 * and does not imply usage, runtime, file, execution, deletion, transfer, device credential,
 * or re-granting rights.
 */
public sealed interface ResourceAction {
    public val kind: ResourceKind
    public val wireName: String
    public val isManage: Boolean
    public val isUsage: Boolean
        get() = !isManage

    public companion object {
        public fun allFor(kind: ResourceKind): Set<ResourceAction> = when (kind) {
            ResourceKind.Provider -> ProviderAction.allActions
            ResourceKind.Environment -> EnvironmentAction.allActions
            ResourceKind.Mcp -> McpAction.allActions
            ResourceKind.Acp -> AcpAction.allActions
        }

        public fun usageActionsFor(kind: ResourceKind): Set<ResourceAction> = when (kind) {
            ResourceKind.Provider -> ProviderAction.usageActions
            ResourceKind.Environment -> EnvironmentAction.usageActions
            ResourceKind.Mcp -> McpAction.usageActions
            ResourceKind.Acp -> AcpAction.usageActions
        }

        public fun manageActionFor(kind: ResourceKind): ResourceAction = when (kind) {
            ResourceKind.Provider -> ProviderAction.Manage
            ResourceKind.Environment -> EnvironmentAction.Manage
            ResourceKind.Mcp -> McpAction.Manage
            ResourceKind.Acp -> AcpAction.Manage
        }

        public fun fromWireNameOrNull(kind: ResourceKind, raw: String?): ResourceAction? = when (kind) {
            ResourceKind.Provider -> ProviderAction.fromWireNameOrNull(raw)
            ResourceKind.Environment -> EnvironmentAction.fromWireNameOrNull(raw)
            ResourceKind.Mcp -> McpAction.fromWireNameOrNull(raw)
            ResourceKind.Acp -> AcpAction.fromWireNameOrNull(raw)
        }

        public fun fromWireName(kind: ResourceKind, raw: String): ResourceAction =
            requireNotNull(fromWireNameOrNull(kind, raw)) {
                "Action '$raw' is not valid for resource kind '${kind.wireName}'."
            }
    }
}

/** Applicable actions for [ResourceKind.Provider] (R4c §4). */
@Serializable
public enum class ProviderAction(
    override val wireName: String,
    override val isManage: Boolean,
) : ResourceAction {
    @SerialName("use") Use("use", isManage = false),
    @SerialName("usage.read") UsageRead("usage.read", isManage = false),
    @SerialName("manage") Manage("manage", isManage = true),
    ;

    override val kind: ResourceKind
        get() = ResourceKind.Provider

    public companion object {
        private val byWireName: Map<String, ProviderAction> = entries.associateBy(ProviderAction::wireName)
        public val allActions: Set<ProviderAction> = entries.toSet()
        public val usageActions: Set<ProviderAction> = entries.filterTo(LinkedHashSet()) { it.isUsage }

        public fun fromWireNameOrNull(raw: String?): ProviderAction? = raw?.let(byWireName::get)
    }
}

/** Applicable actions for [ResourceKind.Environment] (R4c §4). */
@Serializable
public enum class EnvironmentAction(
    override val wireName: String,
    override val isManage: Boolean,
) : ResourceAction {
    @SerialName("files.read") FilesRead("files.read", isManage = false),
    @SerialName("files.write") FilesWrite("files.write", isManage = false),
    @SerialName("execute") Execute("execute", isManage = false),
    @SerialName("terminal.read") TerminalRead("terminal.read", isManage = false),
    @SerialName("terminal.write") TerminalWrite("terminal.write", isManage = false),
    @SerialName("terminal.kill") TerminalKill("terminal.kill", isManage = false),
    @SerialName("manage") Manage("manage", isManage = true),
    ;

    override val kind: ResourceKind
        get() = ResourceKind.Environment

    public companion object {
        private val byWireName: Map<String, EnvironmentAction> = entries.associateBy(EnvironmentAction::wireName)
        public val allActions: Set<EnvironmentAction> = entries.toSet()
        public val usageActions: Set<EnvironmentAction> = entries.filterTo(LinkedHashSet()) { it.isUsage }

        public fun fromWireNameOrNull(raw: String?): EnvironmentAction? = raw?.let(byWireName::get)
    }
}

/** Applicable actions for [ResourceKind.Mcp] (R4c §4). */
@Serializable
public enum class McpAction(
    override val wireName: String,
    override val isManage: Boolean,
) : ResourceAction {
    @SerialName("invoke") Invoke("invoke", isManage = false),
    @SerialName("manage") Manage("manage", isManage = true),
    ;

    override val kind: ResourceKind
        get() = ResourceKind.Mcp

    public companion object {
        private val byWireName: Map<String, McpAction> = entries.associateBy(McpAction::wireName)
        public val allActions: Set<McpAction> = entries.toSet()
        public val usageActions: Set<McpAction> = entries.filterTo(LinkedHashSet()) { it.isUsage }

        public fun fromWireNameOrNull(raw: String?): McpAction? = raw?.let(byWireName::get)
    }
}

/** Applicable actions for [ResourceKind.Acp] (R4c §4). */
@Serializable
public enum class AcpAction(
    override val wireName: String,
    override val isManage: Boolean,
) : ResourceAction {
    @SerialName("use") Use("use", isManage = false),
    @SerialName("manage") Manage("manage", isManage = true),
    ;

    override val kind: ResourceKind
        get() = ResourceKind.Acp

    public companion object {
        private val byWireName: Map<String, AcpAction> = entries.associateBy(AcpAction::wireName)
        public val allActions: Set<AcpAction> = entries.toSet()
        public val usageActions: Set<AcpAction> = entries.filterTo(LinkedHashSet()) { it.isUsage }

        public fun fromWireNameOrNull(raw: String?): AcpAction? = raw?.let(byWireName::get)
    }
}

/**
 * Kind-typed action set preventing cross-kind illegal action combinations.
 *
 * Pure data model: contains no authorization evaluation, role resolution, implication
 * expansion, or set-combination operations.
 */
@Serializable
public sealed interface ResourceActionSet {
    public val kind: ResourceKind
    public val actions: Set<ResourceAction>
    public val isEmpty: Boolean
        get() = actions.isEmpty()
    public val hasManage: Boolean
        get() = actions.any(ResourceAction::isManage)
    public val isUsageOnly: Boolean
        get() = actions.all(ResourceAction::isUsage)

    public operator fun contains(action: ResourceAction): Boolean =
        action.kind == kind && action in actions

    @Serializable
    @SerialName("provider")
    public data class Provider(
        public val allowed: Set<ProviderAction> = emptySet(),
    ) : ResourceActionSet {
        override val kind: ResourceKind
            get() = ResourceKind.Provider

        override val actions: Set<ProviderAction>
            get() = allowed
    }

    @Serializable
    @SerialName("environment")
    public data class Environment(
        public val allowed: Set<EnvironmentAction> = emptySet(),
    ) : ResourceActionSet {
        override val kind: ResourceKind
            get() = ResourceKind.Environment

        override val actions: Set<EnvironmentAction>
            get() = allowed
    }

    @Serializable
    @SerialName("mcp")
    public data class Mcp(
        public val allowed: Set<McpAction> = emptySet(),
    ) : ResourceActionSet {
        override val kind: ResourceKind
            get() = ResourceKind.Mcp

        override val actions: Set<McpAction>
            get() = allowed
    }

    @Serializable
    @SerialName("acp")
    public data class Acp(
        public val allowed: Set<AcpAction> = emptySet(),
    ) : ResourceActionSet {
        override val kind: ResourceKind
            get() = ResourceKind.Acp

        override val actions: Set<AcpAction>
            get() = allowed
    }

    public companion object {
        public fun empty(kind: ResourceKind): ResourceActionSet = when (kind) {
            ResourceKind.Provider -> Provider()
            ResourceKind.Environment -> Environment()
            ResourceKind.Mcp -> Mcp()
            ResourceKind.Acp -> Acp()
        }

        public fun fromActions(
            kind: ResourceKind,
            actions: Collection<ResourceAction>,
        ): ResourceActionSet = when (kind) {
            ResourceKind.Provider -> Provider(requireKindActions(kind, actions))
            ResourceKind.Environment -> Environment(requireKindActions(kind, actions))
            ResourceKind.Mcp -> Mcp(requireKindActions(kind, actions))
            ResourceKind.Acp -> Acp(requireKindActions(kind, actions))
        }
    }
}

private inline fun <reified A : ResourceAction> requireKindActions(
    expectedKind: ResourceKind,
    actions: Collection<ResourceAction>,
): Set<A> = buildSet {
    for (action in actions) {
        require(action is A) {
            "Action '${action.wireName}' (${action.kind.wireName}) is not valid for resource kind '${expectedKind.wireName}'."
        }
        add(action)
    }
}
