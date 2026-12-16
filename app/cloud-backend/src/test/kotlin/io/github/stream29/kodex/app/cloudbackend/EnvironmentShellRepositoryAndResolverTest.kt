@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ResolvedShellHop
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val environmentShellRepositoryAndResolverTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val envId = EnvironmentId("env-shell-unit")
    val autoBash = AutoDetectedShell("bash", ShellKind.Bash, "/bin/bash", version = "5.2.26")
    val autoPython = AutoDetectedShell("python", ShellKind.Python, "/usr/bin/python3", version = "3.12.3")

    test("resolver expands direct, multi-hop derived, and python-to-python chains strictly") {
        val state = EnvironmentShellState(
            environmentId = envId,
            osPlatform = OsPlatform.Linux,
            autoDetected = listOf(autoBash, autoPython),
            hostDefaultShell = "bash",
            registered = listOf(
                RegisteredEnvironmentShell(
                    name = "ml-env",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived(base = "bash", script = "source /opt/ml/activate"),
                    description = "ML bash env",
                ),
                RegisteredEnvironmentShell(
                    name = "ml-py",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived(base = "ml-env", script = "exec python3 -q"),
                    description = "ML python",
                ),
                RegisteredEnvironmentShell(
                    name = "py-preloaded",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived(base = "python", script = "import math"),
                    description = "Preloaded math module",
                ),
                RegisteredEnvironmentShell(
                    name = "custom-bash",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Direct(
                        executable = "/usr/local/bin/bash",
                        args = listOf("--norc"),
                        env = mapOf("APP_ENV" to "dev"),
                        login = false,
                    ),
                ),
            ),
        )

        assertEquals(
            ResolvedShellSpec(
                name = "bash",
                kind = ShellKind.Bash,
                baseKind = ShellKind.Bash,
                baseExecutable = "/bin/bash",
            ),
            EnvironmentShellResolver.resolve(state, requestedShell = null),
        )

        assertEquals(
            ResolvedShellSpec(
                name = "ml-py",
                kind = ShellKind.Python,
                baseKind = ShellKind.Bash,
                baseExecutable = "/bin/bash",
                hops = listOf(
                    ResolvedShellHop(ShellKind.Bash, "source /opt/ml/activate"),
                    ResolvedShellHop(ShellKind.Python, "exec python3 -q"),
                ),
            ),
            EnvironmentShellResolver.resolve(state, requestedShell = "ml-py"),
        )

        assertEquals(
            ResolvedShellSpec(
                name = "py-preloaded",
                kind = ShellKind.Python,
                baseKind = ShellKind.Python,
                baseExecutable = "/usr/bin/python3",
                hops = listOf(ResolvedShellHop(ShellKind.Python, "import math")),
            ),
            EnvironmentShellResolver.resolve(state, requestedShell = "py-preloaded"),
        )

        assertEquals(
            ResolvedShellSpec(
                name = "custom-bash",
                kind = ShellKind.Bash,
                baseKind = ShellKind.Bash,
                baseExecutable = "/usr/local/bin/bash",
                baseArgs = listOf("--norc"),
                baseEnv = mapOf("APP_ENV" to "dev"),
                baseLogin = false,
            ),
            EnvironmentShellResolver.resolve(state, requestedShell = "custom-bash"),
        )
    }

    test("resolver enforces max derived depth of 16, cycle detection, python closure, and reserved KODEX env keys") {
        val baseState = EnvironmentShellState(
            environmentId = envId,
            osPlatform = OsPlatform.Linux,
            autoDetected = listOf(autoBash, autoPython),
            hostDefaultShell = "bash",
        )

        // Build chain of depth 16: bash -> hop1 -> ... -> hop16 (allowed)
        var chainState = baseState
        var previous = "bash"
        for (index in 1..16) {
            val next = "hop$index"
            val req = UpsertEnvironmentShellRequest(
                environmentId = envId,
                name = next,
                kind = ShellKind.Bash,
                spec = ShellLaunchSpec.Derived(base = previous, script = "export HOP=$index"),
                mode = UpsertEnvironmentShellMode.CreateOnly,
            )
            val validated = EnvironmentShellResolver.validateUpsert(chainState, req)
            chainState = chainState.copy(registered = chainState.registered + validated)
            previous = next
        }
        assertEquals(16, EnvironmentShellResolver.resolve(chainState, "hop16").hops.size)

        // Depth 17 must be rejected.
        val depth17 = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.validateUpsert(
                chainState,
                UpsertEnvironmentShellRequest(
                    environmentId = envId,
                    name = "hop17",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived(base = "hop16", script = "export HOP=17"),
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, depth17.code)
        assertContains(depth17.message.orEmpty(), "16")

        // Cycle on update must be rejected (a -> b, then update a -> derived from b).
        val cycleBase = baseState.copy(
            registered = listOf(
                RegisteredEnvironmentShell("a", ShellKind.Bash, ShellLaunchSpec.Derived("bash", "echo a")),
                RegisteredEnvironmentShell("b", ShellKind.Bash, ShellLaunchSpec.Derived("a", "echo b")),
            ),
        )
        val cycleErr = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.validateUpsert(
                cycleBase,
                UpsertEnvironmentShellRequest(
                    environmentId = envId,
                    name = "a",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived("b", "echo cycle"),
                    mode = UpsertEnvironmentShellMode.UpdateOnly,
                ),
            )
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, cycleErr.code)
        assertContains(cycleErr.message.orEmpty().lowercase(), "cycle")

        // Python -> Bash directly rejected.
        val pyToBash = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.validateUpsert(
                baseState,
                UpsertEnvironmentShellRequest(
                    environmentId = envId,
                    name = "bad-py-child",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived("python", "import os"),
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, pyToBash.code)
        assertContains(pyToBash.message.orEmpty(), "Python")

        // Updating a base shell to Python when a Bash child depends on it must also be rejected!
        val parentChangedToPy = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.validateUpsert(
                cycleBase,
                UpsertEnvironmentShellRequest(
                    environmentId = envId,
                    name = "a",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived("bash", "exec python3"),
                    mode = UpsertEnvironmentShellMode.UpdateOnly,
                ),
            )
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, parentChangedToPy.code)
        assertContains(parentChangedToPy.message.orEmpty(), "Python")

        // Reserved KODEX_* / _KODEX_* env keys (case-insensitive) are rejected.
        for (reservedKey in listOf("KODEX_BACKEND_TOKEN", "kodex_agent_id", "_KODEX_INTERNAL", "_kodex_foo")) {
            assertFailsWith<IllegalArgumentException> {
                ShellLaunchSpec.Direct(executable = "/bin/bash", env = mapOf(reservedKey to "1"))
            }
        }
    }

    test("resolver never silently falls back on broken default override and lists available shells on unknown name") {
        val brokenState = EnvironmentShellState(
            environmentId = envId,
            osPlatform = OsPlatform.Linux,
            autoDetected = listOf(autoBash),
            hostDefaultShell = "bash",
            defaultShellOverride = "broken-py",
            registered = listOf(
                RegisteredEnvironmentShell(
                    name = "broken-py",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived(base = "python", script = "import sys"),
                ),
            ),
        )

        val brokenDefaultErr = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.resolve(brokenState, requestedShell = null)
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, brokenDefaultErr.code)
        assertContains(brokenDefaultErr.message.orEmpty(), "broken-py")
        assertContains(brokenDefaultErr.message.orEmpty(), "python")

        val unknownErr = assertFailsWith<BusinessRejected> {
            EnvironmentShellResolver.resolve(brokenState, requestedShell = "nonexistent")
        }
        assertEquals(BusinessErrorCode.SHELL_NOT_REGISTERED, unknownErr.code)
        assertContains(unknownErr.message.orEmpty(), "nonexistent")
        assertContains(unknownErr.message.orEmpty(), "bash")

        val catalog = EnvironmentShellResolver.buildCatalog(brokenState)
        val brokenDescriptor = catalog.shells.single { it.name == "broken-py" }
        assertFalse(brokenDescriptor.available)
        assertNotNull(brokenDescriptor.unavailableReason)
        assertTrue(brokenDescriptor.isDefault)
    }

    test("PG repository linearizes FOR UPDATE CRUD, conflict-safe sync, dependency checks, default clearing, and kodex_sql_ro isolation") {
        withIsolatedCloudPostgresSchema(adminPool(), schemaPrefix = "env_shell", enableReadOnlyPool = true) { db, _ ->
            val tokenStore = PostgresDeviceTokenStore(db)
            val repo = EnvironmentShellRepository(db)
            val targetEnv = EnvironmentId("env-pg-shells")
            tokenStore.upsertEnvironment(
                environmentId = targetEnv,
                displayName = "PG Shells Box",
                osPlatform = OsPlatform.Linux,
                hostname = "pg-box",
            )

            // 1. Initial host handshake sync
            val synced = repo.syncAutoDetectedShells(
                environmentId = targetEnv,
                discoveredShells = listOf(autoBash, autoPython),
                hostDefaultShell = "bash",
            )
            assertEquals("bash", synced.defaultShell)
            assertEquals("bash", synced.hostDefaultShell)
            assertNull(synced.defaultShellOverride)
            assertEquals(listOf("bash", "python"), synced.shells.map { it.name })
            assertTrue(synced.shells.all { it.source == EnvironmentShellSource.AutoDetected })

            // 2. Anti-shadowing rejects CreateOnly with auto-detected name
            val shadowErr = assertFailsWith<BusinessRejected> {
                repo.upsertShell(
                    UpsertEnvironmentShellRequest(
                        environmentId = targetEnv,
                        name = "bash",
                        kind = ShellKind.Bash,
                        spec = ShellLaunchSpec.Direct("/usr/local/bin/bash"),
                        mode = UpsertEnvironmentShellMode.CreateOnly,
                    ),
                )
            }
            assertEquals(BusinessErrorCode.INVALID_REQUEST, shadowErr.code)

            // 3. CreateOnly direct + derived shells, UpdateOnly updates in place
            repo.upsertShell(
                UpsertEnvironmentShellRequest(
                    environmentId = targetEnv,
                    name = "ml-env",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived(base = "bash", script = "export ML=1"),
                    description = "ML bash",
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
            val createdChild = repo.upsertShell(
                UpsertEnvironmentShellRequest(
                    environmentId = targetEnv,
                    name = "ml-py",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived(base = "ml-env", script = "exec python3"),
                    description = "ML python",
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
            assertEquals(listOf("bash", "python", "ml-env", "ml-py"), createdChild.shells.map { it.name })

            // Duplicate CreateOnly fails
            assertFailsWith<BusinessRejected> {
                repo.upsertShell(
                    UpsertEnvironmentShellRequest(
                        environmentId = targetEnv,
                        name = "ml-env",
                        kind = ShellKind.Bash,
                        spec = ShellLaunchSpec.Derived(base = "bash", script = "export ML=2"),
                        mode = UpsertEnvironmentShellMode.CreateOnly,
                    ),
                )
            }

            // UpdateOnly on missing fails with SHELL_NOT_REGISTERED
            val missingUpdate = assertFailsWith<BusinessRejected> {
                repo.upsertShell(
                    UpsertEnvironmentShellRequest(
                        environmentId = targetEnv,
                        name = "missing",
                        kind = ShellKind.Bash,
                        spec = ShellLaunchSpec.Direct("/bin/bash"),
                        mode = UpsertEnvironmentShellMode.UpdateOnly,
                    ),
                )
            }
            assertEquals(BusinessErrorCode.SHELL_NOT_REGISTERED, missingUpdate.code)

            // 4. Delete dependency check prevents removing ml-env while ml-py depends on it
            val depErr = assertFailsWith<BusinessRejected> {
                repo.deleteShell(DeleteEnvironmentShellRequest(targetEnv, "ml-env"))
            }
            assertEquals(BusinessErrorCode.INVALID_REQUEST, depErr.code)
            assertContains(depErr.message.orEmpty(), "ml-py")

            // 5. Set default override to ml-py, then delete ml-py clears default_shell_override back to host default
            val withOverride = repo.setDefaultShell(SetEnvironmentDefaultShellRequest(targetEnv, "ml-py"))
            assertEquals("ml-py", withOverride.defaultShell)
            assertEquals("ml-py", withOverride.defaultShellOverride)
            assertTrue(withOverride.shells.single { it.name == "ml-py" }.isDefault)

            val afterDeleteChild = repo.deleteShell(DeleteEnvironmentShellRequest(targetEnv, "ml-py"))
            assertNull(afterDeleteChild.defaultShellOverride)
            assertEquals("bash", afterDeleteChild.defaultShell)
            assertTrue(afterDeleteChild.shells.none { it.name == "ml-py" })

            // 6. Conflict-safe host sync skips auto-detected shells matching user-registered names
            repo.upsertShell(
                UpsertEnvironmentShellRequest(
                    environmentId = targetEnv,
                    name = "fish",
                    kind = ShellKind.Fish,
                    spec = ShellLaunchSpec.Direct("/opt/custom/fish"),
                    description = "User fish",
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
            val resynced = repo.syncAutoDetectedShells(
                environmentId = targetEnv,
                discoveredShells = listOf(
                    autoBash,
                    AutoDetectedShell("fish", ShellKind.Fish, "/usr/bin/fish", version = "3.7.0"),
                ),
                hostDefaultShell = "fish",
            )
            val fishDescriptor = resynced.shells.single { it.name == "fish" }
            assertEquals(EnvironmentShellSource.Registered, fishDescriptor.source)
            assertEquals("User fish", fishDescriptor.description)
            // Host default fell back to surviving auto-detected shell 'bash' because auto 'fish' was skipped
            assertEquals("bash", resynced.hostDefaultShell)

            // 7. Concurrent FOR UPDATE mutations serialize cleanly without errors or lost updates
            coroutineScope {
                val jobs = (1..8).map { idx ->
                    async {
                        if (idx % 2 == 0) {
                            repo.upsertShell(
                                UpsertEnvironmentShellRequest(
                                    environmentId = targetEnv,
                                    name = "worker-$idx",
                                    kind = ShellKind.Bash,
                                    spec = ShellLaunchSpec.Derived("bash", "export WORKER=$idx"),
                                    mode = UpsertEnvironmentShellMode.CreateOnly,
                                ),
                            )
                        } else {
                            repo.syncAutoDetectedShells(
                                environmentId = targetEnv,
                                discoveredShells = listOf(autoBash, autoPython),
                                hostDefaultShell = "bash",
                            )
                        }
                    }
                }
                jobs.awaitAll()
            }
            val finalCatalog = repo.getCatalog(targetEnv)
            for (idx in listOf(2, 4, 6, 8)) {
                assertTrue(finalCatalog.shells.any { it.name == "worker-$idx" })
            }

            // 8. kodex_sql_ro read-only SQL role cannot read cloud_environment_shells
            val roQuery = PostgresAgentSql(db).query("SELECT * FROM cloud_environment_shells")
            assertNotNull(roQuery.error)
            assertNull(roQuery.rows)
        }
    }

    test("availableShellsProvider injects only available shells sorted without ProbeShells RPC and returns empty for missing or revoked environments") {
        withIsolatedCloudPostgresSchema(adminPool(), schemaPrefix = "env_shell_inject") { db, _ ->
            val tokenStore = PostgresDeviceTokenStore(db)
            val repo = EnvironmentShellRepository(db)
            val targetEnv = EnvironmentId("env-shells-inject")
            tokenStore.upsertEnvironment(
                environmentId = targetEnv,
                displayName = "Shell Inject Box",
                osPlatform = OsPlatform.Linux,
                hostname = "inject-box",
            )
            repo.syncAutoDetectedShells(
                environmentId = targetEnv,
                discoveredShells = listOf(autoBash, autoPython),
                hostDefaultShell = "bash",
            )
            repo.upsertShell(
                UpsertEnvironmentShellRequest(
                    environmentId = targetEnv,
                    name = "alpha-bash",
                    kind = ShellKind.Bash,
                    spec = ShellLaunchSpec.Derived(base = "bash", script = "export ALPHA=1"),
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
            repo.upsertShell(
                UpsertEnvironmentShellRequest(
                    environmentId = targetEnv,
                    name = "broken-py",
                    kind = ShellKind.Python,
                    spec = ShellLaunchSpec.Derived(base = "python", script = "import sys"),
                    mode = UpsertEnvironmentShellMode.CreateOnly,
                ),
            )
            // Removing python leaves broken-py registered but available == false.
            repo.syncAutoDetectedShells(
                environmentId = targetEnv,
                discoveredShells = listOf(autoBash),
                hostDefaultShell = "bash",
            )

            assertEquals(listOf("alpha-bash", "bash"), readAvailableShellNames(repo, targetEnv.value))
            assertEquals(emptyList(), readAvailableShellNames(repo, "missing-env"))
            assertEquals(emptyList(), readAvailableShellNames(repo, "   "))

            val requests = mutableListOf<ResponsesApiRequest>()
            coroutineScope {
                InMemoryTurnStore().use { turnStore ->
                    mockOpenAiClient {
                        fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
                        createResponse { req ->
                            requests += req
                            flowOf(ResponsesStreamEvent.Completed(Response(id = "resp-${requests.size}", endTurn = true)))
                        }
                    }.use { client ->
                        val provider = ProviderExecutionTarget(
                            "test-provider", ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2,
                        )
                        val config = ProviderCatalogConfig(provider.providerId, provider.target)
                        ownedProviderModelCatalog(client, config = config).use { catalog ->
                            val baseDeps = KodexAgentDependencies(
                                client = client,
                                modelCatalog = catalog,
                                providerResolver = { id -> provider.takeIf { it.providerId == id } },
                                contextSettings = TestAgentContextSettings,
                                turnStore = turnStore,
                                remoteContextProvider = { _, _, _ -> RemoteContextScan.Available(emptyList()) },
                            )
                            // environmentHub = null proves zero ProbeShells daemon RPC is issued.
                            val persistence = createPostgresBackendPersistence(
                                owner = this,
                                database = db,
                                dependencies = baseDeps,
                                environmentHub = null,
                            )
                            try {
                                val sessions = persistence.sessionRepository as PostgresKodexSessionRepository
                                val providerCfg = AgentProviderConfig.Responses(provider.providerId, OpenAiModelId("test-model"))
                                val cwd = AgentCwd(targetEnv.value, "/work")
                                val agentId = sessions.create(cwd, providerCfg)
                                val storage = checkNotNull(sessions.getAgentStorage(agentId)) as MutableKodexAgentStorage
                                storage.initialize(KodexAgentSettings(cwd = cwd, runner = AgentRunnerSettings.fresh(providerCfg)))

                                turnStore.enqueueControl(
                                    agentId,
                                    TurnControl.Steer("turn-1", events = listOf(StableUserMessage(listOf(ContentItem.InputText("hello"))))),
                                )
                                checkNotNull(sessions.newRuntime(agentId)).drainControls()

                                assertTrue(tokenStore.revokeEnvironment(targetEnv))
                                assertEquals(emptyList(), readAvailableShellNames(repo, targetEnv.value))

                                turnStore.enqueueControl(
                                    agentId,
                                    TurnControl.Steer("turn-2", events = listOf(StableUserMessage(listOf(ContentItem.InputText("after revoke"))))),
                                )
                                checkNotNull(sessions.newRuntime(agentId)).drainControls()
                            } finally {
                                persistence.closeAndDrain()
                            }
                        }
                    }
                }
            }

            assertEquals(2, requests.size)
            fun environmentContextText(req: ResponsesApiRequest): String = req.input
                .filterIsInstance<ResponseItem.Message>()
                .first { it.role == MessageRole.User }
                .content.filterIsInstance<ContentItem.InputText>()
                .joinToString("\n") { it.text }

            val firstEnv = environmentContextText(requests[0])
            assertContains(
                firstEnv,
                """
                <shells>
                  <shell>alpha-bash</shell>
                  <shell>bash</shell>
                </shells>
                """.trimIndent().prependIndent("  "),
            )
            assertFalse("broken-py" in firstEnv)

            val secondEnv = environmentContextText(requests[1])
            assertFalse("<shells>" in secondEnv)
            assertFalse("<shell>" in secondEnv)
        }
    }
}
