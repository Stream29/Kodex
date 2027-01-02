import ArchitectureRole.*
import InfraCap.*

enum class ArchitectureRole { Utility, Kernel, Domain, Wire, Adapter, Host }
enum class InfraCap { JDBC, REDIS, KTOR_SERVER }

data class ArchitectureModule(
    val path: String,
    val role: ArchitectureRole,
    val platforms: Set<String>,
    val directInfra: Set<InfraCap> = emptySet(),
    val transitiveInfra: Set<InfraCap> = emptySet(),
    val assetEdges: Set<String> = emptySet(),
) {
    val id = ":${path.replace('/', '-')}"
    val owner = path.substringBefore('/')
}

object ArchitectureRegistry {
    private val jvm = setOf("jvm")
    private val native = setOf("linuxX64", "linuxArm64", "macosArm64", "mingwX64")
    private val web = setOf("wasmJs")
    private val js = setOf("js")
    private val desktop = native + jvm
    private val frontend = native + web
    private val shared = frontend + jvm
    private val sharedJs = shared + js

    val modules = buildList<ArchitectureModule> {
        fun register(role: ArchitectureRole, platforms: Set<String>, vararg paths: String) {
            paths.forEach { add(ArchitectureModule(it, role, platforms)) }
        }
        register(Utility, shared,
            "utils/coroutines", "utils/diagnostics", "utils/image-inspection", "utils/kotlinx-io-serialization",
            "utils/local-storage", "utils/patch", "utils/rpc-exception", "utils/shell-client", "utils/test-model-dsl",
        )
        add(ArchitectureModule("utils/sqlite", Utility, shared, assetEdges = setOf(":utils-sqlite-worker")))
        register(Utility, web, "utils/browser")
        register(Utility, js, "utils/sqlite/worker")
        register(Utility, desktop,
            "utils/images", "utils/kotlinx-io-coroutines", "utils/ktor-client-ext", "utils/logging/backend-scope",
            "utils/os-environment", "utils/process-client", "utils/shell-client/system", "utils/zlib",
        )
        register(Utility, frontend, "utils/external-url", "utils/terminal-text")
        add(ArchitectureModule("utils/redis", Utility, jvm, setOf(REDIS)))
        register(Kernel, shared, "agent-core/identity", "mcp/result", "tool/intent-name")
        register(Domain, sharedJs, "auth/login")
        register(Domain, shared,
            "acp/contract", "admin/contract", "agent-core/context/settings", "agent-core/history", "agent-core/state", "agent-core/storage",
            "agent-core/turn", "agent-schedule/contract", "agent-session/models", "auth/contract", "cli/usage",
            "environment/protocol", "eventing/contract", "mcp/contract", "openai/account-usage", "openai/json-codec",
            "openai/models", "provider/catalog", "scheduler/contract", "settings/contract", "tool/await-event",
            "tool/core", "tool/read-media/contract", "tool/request-user-input", "tool/spawn-terminal/contract",
        )
        register(Domain, desktop, "agent-core/context", "tool/apply-patch", "tool/spawn-terminal")
        register(Domain, jvm,
            "agent-core/runtime/contract", "agent-schedule", "agent-session",
            "agent-session/contract", "auth", "shell",
        )
        register(Domain, shared, "agent-core/storage/in-memory")
        register(Wire, shared, "rpc/protocol", "rpc/routes")
        register(Wire, desktop, "cli/contract")
        register(Adapter, jvm,
            "acp/backend", "agent-core/runtime", "agent-core/turn/in-memory", "agent-core/turn/test",
            "environment/host", "mcp/cloud", "openai/account-usage/backend", "openai/client", "openai/model-catalog",
            "provider", "provider/llm", "provider/llm/test", "rpc/rejections", "scheduler/in-memory", "terminal",
            "tool/apply-patch/backend", "tool/read-media/backend", "tool/spawn-terminal/backend",
        )
        register(Adapter, desktop, "mcp/backend")
        register(Adapter, web, "rpc/browser-client")
        register(Adapter, js, "frontend/web-shell")
        register(Adapter, shared,
            "rpc/client", "frontend/rpc", "frontend/component/agent/contract",
            "frontend/component/session/contract", "frontend/component/application/viewmodel",
            "frontend/component/composer/viewmodel", "frontend/component/history/viewmodel",
            "frontend/component/history-index/viewmodel", "frontend/component/path-picker/viewmodel",
            "frontend/component/request-user-input/viewmodel", "frontend/component/runtime-configuration/viewmodel",
            "frontend/component/schedules/viewmodel", "frontend/component/session-catalog/viewmodel",
            "frontend/component/settings/viewmodel",
        )
        register(Adapter, frontend,
            "frontend/component/agent/view", "frontend/component/application/view", "frontend/component/composer/view",
            "frontend/component/history/view", "frontend/component/history-index/view", "frontend/component/path-picker/view",
            "frontend/component/schedules/view", "frontend/component/session-catalog/view",
            "frontend/component/settings/view", "frontend/component/widgets",
        )
        add(ArchitectureModule("agent-core/turn/watchdog", Adapter, jvm, transitiveInfra = setOf(REDIS)))
        add(ArchitectureModule("agent-session/postgres", Adapter, jvm, setOf(JDBC, REDIS)))
        listOf("agent-core/storage/postgres", "agent-schedule/postgres",
            "eventing/postgres", "scheduler/postgres").forEach {
            add(ArchitectureModule(it, Adapter, jvm, setOf(JDBC)))
        }
        add(ArchitectureModule("agent-core/turn/redis", Adapter, jvm, setOf(REDIS)))
        add(ArchitectureModule("backend/persistence", Adapter, jvm, setOf(JDBC, REDIS)))
        register(Host, desktop, "app/daemon")
        register(Host, native, "app/cli")
        register(Host, js, "app/browser-boot", "app/web/gate", "app/web/diagram", "app/web/preview-head")
        add(ArchitectureModule("app/web/worker", Host, js, assetEdges = setOf(":app-browser-boot")))
        register(Host, web, "app/web/theme")
        add(ArchitectureModule("app/web/renderer", Host, web, assetEdges = setOf(":app-web-diagram")))
        add(ArchitectureModule("app/web", Host, web, assetEdges = setOf(
            ":utils-sqlite",
            ":app-browser-boot",
            ":app-web-gate",
            ":app-web-worker",
            ":app-web-preview-head",
        )))
        add(ArchitectureModule("app/cloud-backend", Host, jvm, setOf(KTOR_SERVER), setOf(JDBC, REDIS),
            setOf(":app-web", ":app-cli")))
        add(ArchitectureModule("app/admin-web", Host, web, assetEdges = setOf(":app-browser-boot")))
        add(ArchitectureModule("app/admin-backend", Host, jvm, setOf(KTOR_SERVER), setOf(JDBC, REDIS),
            setOf(":app-admin-web")))
        add(ArchitectureModule("ops", Host, jvm))
        add(ArchitectureModule("probe", Host, jvm, setOf(REDIS)))
        add(ArchitectureModule("integration-test", Host, jvm, setOf(KTOR_SERVER, JDBC, REDIS)))
    }
    val byId = modules.associateBy { it.id }.also { index ->
        require(index.size == 134 && modules.size == index.size)
        require(ArchitectureRole.entries.map { role -> modules.count { it.role == role } } == listOf(23, 3, 36, 3, 53, 16))
    }
}
