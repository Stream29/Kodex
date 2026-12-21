@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentsession.contract.AgentCatalogItem
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CallerIdentity
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.AgentStateValue
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class CliAgentListCwdTest {
    private val unusedPorts: CliCoreBackend = Proxy.newProxyInstance(
        CliCoreBackend::class.java.classLoader,
        arrayOf(CliCoreBackend::class.java),
    ) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as CliCoreBackend

    private val fixedClock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_700_000_000L)
    }

    private class CountingEnvironmentList(
        private val delegate: List<EnvironmentDescriptor>,
    ) : AbstractList<EnvironmentDescriptor>() {
        var iteratorCalls: Int = 0
            private set
        var elementReads: Int = 0
            private set

        override val size: Int
            get() = delegate.size

        override fun get(index: Int): EnvironmentDescriptor {
            elementReads += 1
            return delegate[index]
        }

        override fun iterator(): Iterator<EnvironmentDescriptor> {
            iteratorCalls += 1
            val inner = delegate.iterator()
            return object : Iterator<EnvironmentDescriptor> {
                override fun hasNext(): Boolean = inner.hasNext()
                override fun next(): EnvironmentDescriptor {
                    elementReads += 1
                    return inner.next()
                }
            }
        }
    }

    private fun descriptor(
        id: String,
        displayName: String,
        status: EnvironmentStatus = EnvironmentStatus.Online,
        hostname: String = "host-$id",
        osPlatform: OsPlatform = OsPlatform.Linux,
    ): EnvironmentDescriptor = EnvironmentDescriptor(
        environmentId = EnvironmentId(id),
        displayName = displayName,
        osPlatform = osPlatform,
        hostname = hostname,
        status = status,
    )

    private fun catalogItem(
        id: Int,
        cwd: AgentCwd,
        rootId: Int = 100,
        parentId: Int? = 100,
    ): AgentCatalogItem = AgentCatalogItem(
        agentId = AgentId(id),
        rootAgentId = AgentId(rootId),
        parentAgentId = parentId?.let(::AgentId),
        sessionType = if (parentId == null) AgentSessionType.Active.wireName else AgentSessionType.Subagent.wireName,
        name = "agent-$id",
        state = AgentState.Completed.Success,
        running = false,
        cwd = cwd,
        createdAt = Instant.fromEpochSeconds(id.toLong()),
        updatedAt = Instant.fromEpochSeconds(id.toLong() + 10L),
    )

    private fun context(vararg args: String): CliContext {
        val credential = BusinessCredential(BusinessCredentialKey.Device("test"), null, null) { true }
        return CliContext(
            CallerIdentity.OperatorBearer(credential),
            CliInvocation.Command(args.toList(), cwd = "/repo"),
        )
    }

    private suspend fun CliEngine.runEnvelope(vararg args: String): JsonObject {
        val result = assertIs<CliResult.Text>(execute(context(*args)))
        assertEquals(0, result.exitCode, result.body)
        val envelope = Json.parseToJsonElement(result.body).jsonObject
        assertEquals(JsonPrimitive(true), envelope["ok"])
        return envelope.getValue("result").jsonObject
    }

    private suspend fun CliEngine.runJson(vararg args: String): JsonObject {
        val result = assertIs<CliResult.Text>(execute(context(*args)))
        assertEquals(0, result.exitCode, result.body)
        return Json.parseToJsonElement(result.body).jsonObject
    }

    @Test
    fun listReusesUniqueEnvironmentPrefixAcrossTwentyRowsWithDistinctPaths() = runBlocking {
        val paths = listOf(
            "/workspace/child-0",
            "C:\\Users\\dev\\repo-1",
            "D:/work/app-2",
            "/tmp/foo:bar/child-3",
            "C:\\dir\\a:b:c\\child-4",
            "/srv/with space/child-5",
            "E:\\project\\v1:v2",
            "/opt/a/b/c:7",
            "/home/user/repo-8",
            "C:\\Windows\\Temp\\child-9",
            "/var/log/12:34:56",
            "/workspace/child-11",
            "F:/drive/sub:dir/12",
            "/repo/13",
            "/repo/14:suffix",
            "C:\\repo\\15",
            "/repo/16",
            "/repo/17",
            "/repo/18:extra:colons",
            "Z:\\final\\child-19",
        )
        assertEquals(20, paths.size)

        val inventory = CountingEnvironmentList(
            listOf(
                descriptor("env-other-1", "alpha"),
                descriptor("env-other-2", "beta", status = EnvironmentStatus.Offline),
                descriptor("env-parent", "workstation", osPlatform = OsPlatform.Windows),
                descriptor("env-other-3", "gamma"),
            ),
        )
        val items = paths.mapIndexed { index, path ->
            catalogItem(id = 200 + index, cwd = AgentCwd("env-parent", path))
        }
        val queries = mutableListOf<AgentCatalogQuery>()
        var getEnvironmentsForCwdDisplayCalls = 0
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage {
                    queries += query
                    return AgentCatalogPage(items = items, hasMore = true)
                }

                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> {
                    getEnvironmentsForCwdDisplayCalls += 1
                    return inventory
                }
            })
        })

        val result = engine.runEnvelope("agent", "list", "--parent=100")
        assertEquals(listOf(AgentCatalogQuery(parentAgentId = AgentId(100), offset = 0, limit = 20)), queries)
        assertEquals(1, getEnvironmentsForCwdDisplayCalls)
        assertEquals(1, inventory.iteratorCalls)
        assertEquals(4, inventory.elementReads)
        assertEquals(JsonPrimitive(true), result["has_more"])

        val actualRows = result.getValue("items").jsonArray.map { row ->
            val obj = row.jsonObject
            obj.getValue("agent_id").jsonPrimitive.int to obj.getValue("cwd").jsonPrimitive.content
        }
        val expectedRows = paths.mapIndexed { index, path ->
            (200 + index) to "workstation:$path"
        }
        assertEquals(expectedRows, actualRows)
    }

    @Test
    fun listCachesUnavailablePrefixesPerEnvironmentIdAcrossAllFallbackCases() = runBlocking {
        val inventory = CountingEnvironmentList(
            listOf(
                descriptor("env-unrelated", "unrelated", hostname = "env-missing"),
                descriptor("env-tombstone", "env-tombstone", status = EnvironmentStatus.Revoked, hostname = "tomb-host"),
                descriptor("env-dup", "dup-box", hostname = "dup-host-1"),
                descriptor("env-dup", "dup-box", hostname = "dup-host-2"),
                descriptor("env-blank", "   ", hostname = "blank-host"),
                descriptor("env-colon", "bad:name", hostname = "colon-host"),
            ),
        )
        val rowSpecs = listOf(
            AgentCwd("env-missing", "/missing/one"),
            AgentCwd("env-missing", "C:\\missing\\two:col"),
            AgentCwd("env-tombstone", "/tomb/one"),
            AgentCwd("env-tombstone", "/tomb/two:col"),
            AgentCwd("env-dup", "/dup/one"),
            AgentCwd("env-dup", "D:\\dup\\two"),
            AgentCwd("env-blank", "/blank/one"),
            AgentCwd("env-blank", "/blank/a:b"),
            AgentCwd("env-colon", "/colon/one"),
            AgentCwd("env-colon", "C:\\colon\\two:three"),
        )
        val items = rowSpecs.mapIndexed { index, cwd -> catalogItem(id = 300 + index, cwd = cwd) }
        var getEnvironmentsForCwdDisplayCalls = 0
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage =
                    AgentCatalogPage(items = items, hasMore = false)

                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> {
                    getEnvironmentsForCwdDisplayCalls += 1
                    return inventory
                }
            })
        })

        val result = engine.runEnvelope("agent", "list")
        assertEquals(1, getEnvironmentsForCwdDisplayCalls)
        assertEquals(5, inventory.iteratorCalls)
        assertEquals(28, inventory.elementReads)
        assertEquals(JsonPrimitive(false), result["has_more"])

        val actualCwds = result.getValue("items").jsonArray.map { it.jsonObject.getValue("cwd").jsonPrimitive.content }
        val expectedCwds = rowSpecs.map { "<unavailable environment>:${it.path}" }
        assertEquals(expectedCwds, actualCwds)
    }

    @Test
    fun listInterleavedEnvironmentsABAPreservesOrderAndPathsWhileScanningTwice() = runBlocking {
        val inventory = CountingEnvironmentList(
            listOf(
                descriptor("env-a", "alpha"),
                descriptor("env-b", "beta", osPlatform = OsPlatform.Windows),
                descriptor("env-c", "gamma"),
            ),
        )
        val items = listOf(
            catalogItem(id = 10, cwd = AgentCwd("env-a", "/work/a-first")),
            catalogItem(id = 11, cwd = AgentCwd("env-b", "C:\\work\\b:second")),
            catalogItem(id = 12, cwd = AgentCwd("env-a", "/work/a:third")),
        )
        var getEnvironmentsForCwdDisplayCalls = 0
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage =
                    AgentCatalogPage(items = items, hasMore = false)

                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> {
                    getEnvironmentsForCwdDisplayCalls += 1
                    return inventory
                }
            })
        })

        val result = engine.runEnvelope("agent", "list")
        assertEquals(1, getEnvironmentsForCwdDisplayCalls)
        assertEquals(2, inventory.iteratorCalls)
        assertEquals(6, inventory.elementReads)

        val actual = result.getValue("items").jsonArray.map { row ->
            val obj = row.jsonObject
            obj.getValue("agent_id").jsonPrimitive.int to obj.getValue("cwd").jsonPrimitive.content
        }
        assertEquals(
            listOf(
                10 to "alpha:/work/a-first",
                11 to "beta:C:\\work\\b:second",
                12 to "alpha:/work/a:third",
            ),
            actual,
        )
    }

    @Test
    fun listEmptyPageSkipsEnvironmentLookupAndPreservesHasMore() = runBlocking {
        var hasMore = false
        var getEnvironmentsForCwdDisplayCalls = 0
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage =
                    AgentCatalogPage(items = emptyList(), hasMore = hasMore)

                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> {
                    getEnvironmentsForCwdDisplayCalls += 1
                    error("getEnvironmentsForCwdDisplay must not be called for empty pages")
                }
            })
        })

        val first = engine.runEnvelope("agent", "list")
        assertEquals(JsonPrimitive(false), first["has_more"])
        assertEquals(emptyList(), first.getValue("items").jsonArray.toList())
        assertEquals(0, getEnvironmentsForCwdDisplayCalls)

        hasMore = true
        val second = engine.runEnvelope("agent", "list", "--offset=20")
        assertEquals(JsonPrimitive(true), second["has_more"])
        assertEquals(emptyList(), second.getValue("items").jsonArray.toList())
        assertEquals(0, getEnvironmentsForCwdDisplayCalls)
    }

    @Test
    fun listRefreshesEnvironmentNamesAcrossSeparateRequests() = runBlocking {
        val firstInventory = CountingEnvironmentList(
            listOf(descriptor("env-1", "before-rename")),
        )
        val secondInventory = CountingEnvironmentList(
            listOf(
                descriptor("env-1", "after-rename"),
                descriptor("env-2", "newly-added"),
            ),
        )
        var currentInventory = firstInventory
        var getEnvironmentsForCwdDisplayCalls = 0
        val items = listOf(
            catalogItem(id = 1, cwd = AgentCwd("env-1", "/repo/a")),
            catalogItem(id = 2, cwd = AgentCwd("env-1", "/repo/b")),
            catalogItem(id = 3, cwd = AgentCwd("env-2", "/repo/c")),
        )
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage =
                    AgentCatalogPage(items = items, hasMore = false)

                override suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor> {
                    getEnvironmentsForCwdDisplayCalls += 1
                    return currentInventory
                }
            })
        })

        val first = engine.runEnvelope("agent", "list")
        assertEquals(
            listOf("before-rename:/repo/a", "before-rename:/repo/b", "<unavailable environment>:/repo/c"),
            first.getValue("items").jsonArray.map { it.jsonObject.getValue("cwd").jsonPrimitive.content },
        )
        assertEquals(1, getEnvironmentsForCwdDisplayCalls)
        assertEquals(2, firstInventory.iteratorCalls)

        currentInventory = secondInventory
        val second = engine.runEnvelope("agent", "list")
        assertEquals(
            listOf("after-rename:/repo/a", "after-rename:/repo/b", "newly-added:/repo/c"),
            second.getValue("items").jsonArray.map { it.jsonObject.getValue("cwd").jsonPrimitive.content },
        )
        assertEquals(2, getEnvironmentsForCwdDisplayCalls)
        assertEquals(2, secondInventory.iteratorCalls)
    }

    @Test
    fun resolveAgentCwdPrefixCoversTombstoneStatusDuplicatesSameNameAndInvalidNames() {
        // 1 tombstone + 1 valid match -> returns valid display name regardless of ordering.
        val tombstone = descriptor("env-reborn", "env-reborn", status = EnvironmentStatus.Revoked, hostname = "old-host")
        val rebornValid = descriptor("env-reborn", "reborn-box", status = EnvironmentStatus.Online, hostname = "new-host")
        assertEquals("reborn-box", resolveAgentCwdPrefix(listOf(tombstone, rebornValid), "env-reborn"))
        assertEquals("reborn-box", resolveAgentCwdPrefix(listOf(rebornValid, tombstone), "env-reborn"))

        // Single Offline (including displayName == environmentId) or non-tombstone Revoked -> returns display name.
        assertEquals(
            "offline-box",
            resolveAgentCwdPrefix(listOf(descriptor("env-off", "offline-box", status = EnvironmentStatus.Offline)), "env-off"),
        )
        assertEquals(
            "env-off-same",
            resolveAgentCwdPrefix(listOf(descriptor("env-off-same", "env-off-same", status = EnvironmentStatus.Offline)), "env-off-same"),
        )
        assertEquals(
            "revoked-named",
            resolveAgentCwdPrefix(listOf(descriptor("env-rev", "revoked-named", status = EnvironmentStatus.Revoked)), "env-rev"),
        )

        // Duplicate non-tombstone entries with same ID always degrade, even if identical name, invalid name, or 3+ entries.
        assertEquals(
            "<unavailable environment>",
            resolveAgentCwdPrefix(
                listOf(descriptor("env-dup", "box-a"), descriptor("env-dup", "box-b")),
                "env-dup",
            ),
        )
        assertEquals(
            "<unavailable environment>",
            resolveAgentCwdPrefix(
                listOf(descriptor("env-dup", "same-box"), descriptor("env-dup", "same-box")),
                "env-dup",
            ),
        )
        assertEquals(
            "<unavailable environment>",
            resolveAgentCwdPrefix(
                listOf(descriptor("env-dup", "valid-box"), descriptor("env-dup", "   ")),
                "env-dup",
            ),
        )
        assertEquals(
            "<unavailable environment>",
            resolveAgentCwdPrefix(
                listOf(descriptor("env-dup", "bad:box"), descriptor("env-dup", "valid-box")),
                "env-dup",
            ),
        )
        assertEquals(
            "<unavailable environment>",
            resolveAgentCwdPrefix(
                listOf(
                    descriptor("env-dup", "valid-box", status = EnvironmentStatus.Online),
                    descriptor("env-dup", "revoked-box", status = EnvironmentStatus.Revoked),
                ),
                "env-dup",
            ),
        )
        val tripleList = CountingEnvironmentList(
            listOf(
                descriptor("env-dup3", "first-box"),
                descriptor("env-dup3", "second:bad"),
                descriptor("env-dup3", "third-box"),
            ),
        )
        assertEquals("<unavailable environment>", resolveAgentCwdPrefix(tripleList, "env-dup3"))
        assertEquals(1, tripleList.iteratorCalls)
        assertEquals(2, tripleList.elementReads)

        // Different IDs sharing the same display name remain independent.
        val sharedNameInventory = listOf(
            descriptor("env-x", "shared-name"),
            descriptor("env-y", "shared-name"),
        )
        assertEquals("shared-name", resolveAgentCwdPrefix(sharedNameInventory, "env-x"))
        assertEquals("shared-name", resolveAgentCwdPrefix(sharedNameInventory, "env-y"))

        // Missing, tombstone-only, blank, and colon names degrade without falling back to environmentId or hostname.
        val fallbackInventory = listOf(
            descriptor("env-host-match", "other-box", hostname = "env-missing"),
            descriptor("env-tomb-only", "env-tomb-only", status = EnvironmentStatus.Revoked, hostname = "tomb-hostname"),
            descriptor("env-empty", "", hostname = "empty-hostname"),
            descriptor("env-blank", " \t ", hostname = "blank-hostname"),
            descriptor("env-colon-mid", "host:1", hostname = "colon-hostname"),
            descriptor("env-colon-lead", ":lead", hostname = "lead-hostname"),
            descriptor("env-colon-trail", "trail:", hostname = "trail-hostname"),
        )
        for (id in listOf("env-missing", "env-tomb-only", "env-empty", "env-blank", "env-colon-mid", "env-colon-lead", "env-colon-trail")) {
            assertEquals("<unavailable environment>", resolveAgentCwdPrefix(fallbackInventory, id), id)
        }
    }

    @Test
    fun agentStatusAndConfigGetApplySamePrefixResolutionRules() = runBlocking {
        val inventory = listOf(
            descriptor("env-reborn", "env-reborn", status = EnvironmentStatus.Revoked, hostname = "old-host"),
            descriptor("env-reborn", "reborn-box", status = EnvironmentStatus.Online, hostname = "new-host"),
            descriptor("env-offline", "offline-box", status = EnvironmentStatus.Offline, hostname = "off-host"),
            descriptor("env-revoked-named", "revoked-named", status = EnvironmentStatus.Revoked, hostname = "rev-host"),
            descriptor("env-dup-mixed", "valid-box", status = EnvironmentStatus.Online),
            descriptor("env-dup-mixed", "bad:box", status = EnvironmentStatus.Online),
            descriptor("env-dup-triple", "one", status = EnvironmentStatus.Online),
            descriptor("env-dup-triple", "two", status = EnvironmentStatus.Online),
            descriptor("env-dup-triple", "three", status = EnvironmentStatus.Online),
            descriptor("env-same-a", "shared-box", status = EnvironmentStatus.Online),
            descriptor("env-same-b", "shared-box", status = EnvironmentStatus.Online),
            descriptor("env-tomb-only", "env-tomb-only", status = EnvironmentStatus.Revoked, hostname = "tomb-host"),
            descriptor("env-blank", "   ", status = EnvironmentStatus.Online, hostname = "blank-host"),
            descriptor("env-colon", "box:1", status = EnvironmentStatus.Online, hostname = "colon-host"),
        )
        val cases = listOf(
            AgentCwd("env-reborn", "C:\\repo\\a:b") to "reborn-box:C:\\repo\\a:b",
            AgentCwd("env-offline", "/home/offline") to "offline-box:/home/offline",
            AgentCwd("env-revoked-named", "/srv/revoked") to "revoked-named:/srv/revoked",
            AgentCwd("env-dup-mixed", "/srv/dup") to "<unavailable environment>:/srv/dup",
            AgentCwd("env-dup-triple", "/srv/triple") to "<unavailable environment>:/srv/triple",
            AgentCwd("env-same-a", "/srv/a") to "shared-box:/srv/a",
            AgentCwd("env-same-b", "/srv/b") to "shared-box:/srv/b",
            AgentCwd("env-missing", "/srv/missing") to "<unavailable environment>:/srv/missing",
            AgentCwd("env-tomb-only", "/srv/tomb") to "<unavailable environment>:/srv/tomb",
            AgentCwd("env-blank", "/srv/blank") to "<unavailable environment>:/srv/blank",
            AgentCwd("env-colon", "/srv/colon") to "<unavailable environment>:/srv/colon",
        )

        var currentCwd = cases.first().first
        val engine = CliEngine(CliHandlers().apply {
            registerCoreSessionAndAgentCommands(object : CliCoreBackend by unusedPorts {
                override val clock: Clock get() = fixedClock

                override suspend fun getEnvironments(): List<EnvironmentDescriptor> = inventory

                override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot {
                    assertEquals(AgentId(7), agentId)
                    return CliAgentSnapshot(
                        latestIndex = 1L,
                        settings = KodexAgentSettings(
                            cwd = currentCwd,
                            runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-1")),
                        ),
                        state = AgentStateValue.Completed.Success,
                    )
                }
            })
        })

        for ((cwd, expectedDisplay) in cases) {
            currentCwd = cwd
            val status = engine.runEnvelope("agent", "status", "--agent=7")
            assertEquals(expectedDisplay, status.getValue("cwd").jsonPrimitive.content, "agent status for $cwd")

            val config = engine.runJson("agent", "config", "get", "--agent=7")
            assertEquals(expectedDisplay, config.getValue("cwd").jsonPrimitive.content, "agent config get for $cwd")
        }
    }
}
