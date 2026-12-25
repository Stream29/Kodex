import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

abstract class ArchitectureCheck : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val manifests: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val inputs = manifests.files.map { it.readLines() }
        val registry = ArchitectureRegistry.byId
        val ids = inputs.map { it.first() }
        require(ids.size == registry.size && ids.toSet() == registry.keys) {
            "Manifest mismatch: missing=${registry.keys - ids.toSet()}, unexpected=${ids - registry.keys}, duplicates=${ids.groupingBy { it }.eachCount().filterValues { it > 1 }}"
        }
        val violations = sortedSetOf<String>()
        val graph = inputs.associate { lines ->
            val id = lines.first()
            val module = registry.getValue(id)
            if (lines[1].toInt() == 0) violations.add("$id: empty production module")
            val edges = lines.drop(2).mapNotNull { line ->
                val (kind, label, target) = line.split('|', limit = 3)
                when (kind) {
                    "direct", "resolved" -> {
                        val cap = InfraCap.valueOf(label)
                        if (cap !in module.directInfra && (kind == "direct" || cap !in module.transitiveInfra)) {
                            violations.add("$id [$kind $cap] $target")
                        }
                        null
                    }
                    "test" -> null
                    "asset", "production" -> {
                        val destination = registry.getValue(target)
                        if (kind == "production" && destination.role > module.role) {
                            violations.add("$id (${module.role}) -[$label]-> $target (${destination.role})")
                        }
                        Edge(target, label, kind == "asset")
                    }
                    else -> error("Unknown record: $line")
                }
            }
            val assets = edges.filter { it.asset }.map { it.target }.toSet()
            if (assets != module.assetEdges) violations.add("$id: assets $assets, expected ${module.assetEdges}")
            id to edges
        }
        for (start in graph.keys) {
            for (combined in listOf(false, true)) {
                val queue = ArrayDeque(listOf(start to start))
                val visited = mutableSetOf(start)
                var cycle = false
                while (queue.isNotEmpty()) {
                    val (node, route) = queue.removeFirst()
                    for (edge in graph.getValue(node)) {
                        if (!combined && edge.asset) continue
                        val next = edge.target
                        val path = "$route -[${edge.label}]-> $next"
                        if (next == start && !cycle) {
                            violations.add("${if (combined) "combined" else "production"} cycle: $path")
                            cycle = true
                        }
                        if (!visited.add(next)) continue
                        if (!combined) forbidden(start.drop(1), next.drop(1)).forEach {
                            violations.add("closure $it: $path")
                        }
                        queue.add(next to path)
                    }
                }
            }
        }
        check(violations.isEmpty()) { violations.joinToString("\n") }
    }

    private data class Edge(val target: String, val label: String, val asset: Boolean)
}

internal fun forbidden(from: String, to: String): List<Int> = buildList {
    fun String.family(vararg prefixes: String) = prefixes.any { startsWith("$it-") }
    val history = to == "agent-core-history"
    val client = to in setOf("rpc-client", "rpc-browser-client") || to.family("frontend")
    if (from.family("utils") && ArchitectureRegistry.byId.getValue(":$to").role != ArchitectureRole.Utility) add(1)
    if (from in setOf("auth", "shell", "terminal", "environment-host", "environment-protocol") &&
        (history || to.family("eventing", "rpc", "backend", "app"))) add(2)
    if (from in setOf("provider", "provider-llm", "agent-session", "agent-schedule", "tool-spawn-terminal-backend") &&
        to.family("rpc", "backend", "app", "frontend")) add(3)
    if (from == "provider-llm" && to in setOf("environment-host", "tool-read-media-backend")) add(4)
    if (from == "openai-models" && (history || to.family("environment") || to in setOf("mcp-contract", "provider-catalog"))) add(5)
    if (from == "mcp-contract" && to in setOf("openai-models", "openai-client")) add(5)
    if (from == "agent-core-history" && (to.family("rpc") || to in setOf("provider-catalog", "environment-protocol"))) add(6)
    if (from == "rpc-routes" && (client || to == "rpc-rejections") || from == "app-cloud-backend" && client) add(7)
    if (from == "cli-server" && to in setOf("eventing-postgres", "agent-core-storage-postgres", "provider", "agent-schedule")) add(8)
    if (from == "agent-core-storage-postgres" && to in setOf("backend-persistence", "agent-session-postgres", "agent-schedule-postgres")) add(9)
    if (!from.family("app", "frontend") && to.family("app", "frontend")) add(10)
}
