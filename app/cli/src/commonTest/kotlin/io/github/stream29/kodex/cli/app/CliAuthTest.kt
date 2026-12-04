@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.faketest.fakeDefaultBackendSettings
import io.github.stream29.kodex.app.faketest.fakeDeleteTestDirectory
import io.github.stream29.kodex.app.faketest.withFakeBackendServices
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.registerService
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant

val cliAuthTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("auth is a reserved top-level CLI domain") {
        assertTrue("auth" in ReservedMcpServerNames)
    }

    test("auth login rejects combining --label with --relogin at parse time") {
        val errors = mutableListOf<String>()
        val code = dispatchCli(
            arguments = listOf("auth", "login", "--label", "work", "--relogin", "cred-1"),
            output = { message, error ->
                assertTrue(error)
                errors += message
            },
            withMcpDomains = { _, _ -> fail("auth is built-in") },
        ) { fail("Invalid usage must not execute") }
        assertTrue(code != 0)
        assertContains(errors.single(), "--label")
    }

    test("auth list, login, use, rename, and delete operate against GlobalBusiness") {
        val home = Path(SystemTemporaryDirectory, "kodex-cli-auth-${Random.nextLong()}")
        val now = Instant.fromEpochSeconds(1_700_000_000)
        val settingsFlow = MutableStateFlow(fakeDefaultBackendSettings())
        val credentials = mutableListOf(
            CloudOpenAiCredentialSummary(
                id = "cred-1",
                label = "Work",
                authMode = "chatgpt",
                email = "work@example.test",
                status = CloudOpenAiCredentialStatus.Active,
                lastRefreshAt = now,
                updatedAt = now,
            ),
        )
        val startedTargets = mutableListOf<OAuthTarget>()
        val deletedIds = mutableListOf<String>()
        try {
            withFakeBackendServices(home = home) { backend ->
                val rpcProbe = object : GlobalRpc by backend.global {
                    override suspend fun getSettings(): BackendSettings = settingsFlow.value
                    override fun getSettingsFlow(): Flow<BackendSettings> = settingsFlow.asStateFlow()
                    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
                        if (settingsFlow.value != expect) return false
                        settingsFlow.value = update
                        return true
                    }
                    override suspend fun listOpenAiCredentials(): List<CloudOpenAiCredentialSummary> = credentials.toList()
                    override suspend fun renameOpenAiCredential(id: String, label: String): CloudOpenAiCredentialSummary {
                        val idx = credentials.indexOfFirst { it.id == id }
                        val updated = credentials[idx].copy(label = label)
                        credentials[idx] = updated
                        return updated
                    }
                    override suspend fun removeAuthentication(credentialId: String) {
                        deletedIds += credentialId
                        credentials.removeAll { it.id == credentialId }
                    }
                }
                withInMemoryRpc(registerServices = { registerService<GlobalRpc> { rpcProbe } }) { raw ->
                    val base = RpcServices(RestoringRpcClient(raw)).asFrontendBusiness()
                    val globalWithOAuth = object : GlobalBusiness by base.global {
                        override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted {
                            startedTargets += target
                            return OAuthAttemptStarted(
                                AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
                                OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "CLI-9988"),
                            )
                        }
                        override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> =
                            flowOf(OAuthAttemptState.WaitingForCallback, OAuthAttemptState.Committed)
                    }
                    val services = object : FrontendBusiness {
                        override val global: GlobalBusiness = globalWithOAuth
                        override val agent: AgentBusiness = base.agent
                    }

                    suspend fun runAuth(vararg args: String): Triple<Int, List<String>, List<String>> {
                        val out = mutableListOf<String>()
                        val err = mutableListOf<String>()
                        val code = dispatchCliWithToolRpc(
                            arguments = listOf("auth") + args,
                            output = { msg, isErr -> (if (isErr) err else out) += msg },
                            resolveBackend = { CloudBackendConfig("https://kodex.example.test", "fixture-token") },
                            openServices = { _, use -> use(services) },
                        ) { leaf, invokeTool -> invokeTool(leaf as KodexToolLeafCommand) }
                        return Triple(code, out, err)
                    }

                    val (loginCode, loginOut, loginErr) = runAuth("login", "--label", "Personal")
                    assertEquals(0, loginCode, loginErr.joinToString())
                    assertEquals(listOf<OAuthTarget>(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("Personal"))), startedTargets)
                    assertContains(loginErr.single(), "https://auth.openai.com/codex/device")
                    assertContains(loginErr.single(), "CLI-9988")
                    val loginParsed = CliToolJson.decodeFromString(CliAuthLoginOutput.serializer(), loginOut.single())
                    assertEquals("committed", loginParsed.status)

                    val (missingUseCode, _, missingUseErr) = runAuth("use", "does-not-exist")
                    assertTrue(missingUseCode != 0)
                    assertContains(missingUseErr.single(), "not found")

                    val (useCode, _, useErr) = runAuth("use", "cred-1")
                    assertEquals(0, useCode, useErr.joinToString())
                    assertEquals("cred-1", settingsFlow.value.activeCredentialId)

                    val (listCode, listOut, _) = runAuth("list")
                    assertEquals(0, listCode)
                    val listed = CliToolJson.decodeFromString(CliAuthListOutput.serializer(), listOut.single())
                    assertEquals("cred-1", listed.activeCredentialId)
                    assertEquals(listOf("cred-1"), listed.credentials.map { it.id })

                    val (useNoneCode, _, _) = runAuth("use", "none")
                    assertEquals(0, useNoneCode)
                    assertNull(settingsFlow.value.activeCredentialId)

                    val (renameCode, renameOut, _) = runAuth("rename", "cred-1", "Work-Renamed")
                    assertEquals(0, renameCode)
                    val renamed = CliToolJson.decodeFromString(CloudOpenAiCredentialSummary.serializer(), renameOut.single())
                    assertEquals("Work-Renamed", renamed.label)

                    val (delCode, _, _) = runAuth("delete", "cred-1")
                    assertEquals(0, delCode)
                    assertEquals(listOf("cred-1"), deletedIds)
                    assertTrue(credentials.isEmpty())
                }
            }
        } finally {
            fakeDeleteTestDirectory(home)
        }
    }
}
