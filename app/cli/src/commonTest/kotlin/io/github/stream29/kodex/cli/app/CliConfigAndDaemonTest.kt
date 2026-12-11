package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.KodexAuthConfigEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

val cliConfigAndDaemonTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("config status reports the auth YAML syntax location without exposing either token") {
        withCliSandbox { root ->
            val fs = SystemCoroutineFileSystem
            val auth = Path(root, "auth.yml")
            val yaml = """
                backend_url: https://example.test
                client_token: client-fixture-secret
                daemon:
                  token: daemon-fixture-secret
                  environment_id: [runner
            """.trimIndent()
            fs.writeString(auth, yaml)
            val stderr = mutableListOf<String>()
            val exit = dispatchCli(listOf("config", "status"), { text, _ -> fail(text) }, forward = { fail("Not local") }) {
                runCliSafely({}, stderr::add) {
                    executeCliConfigCommand(
                        assertIs<ConfigLeafCommand>(it), env = { null }, defaultHome = { root }, fileSystem = fs,
                        writeStdout = { fail("Invalid auth cannot produce a status receipt") },
                    )
                }
            }
            assertEquals(1, exit)
            val diagnostic = stderr.single()
            for (detail in listOf(auth.toString(), "line ", "column ", "Caused by:")) {
                assertContains(diagnostic, detail)
            }
            assertFalse("client-fixture-secret" in diagnostic || "daemon-fixture-secret" in diagnostic)
            assertEquals(yaml, fs.readString(auth))
        }
    }

    test("config login, status, and logout manage local auth without printing the bearer") {
        withCliSandbox { root ->
            val fs = SystemCoroutineFileSystem
            val auth = Path(root, "auth.yml")
            val url = "https://example.test/edge"
            val token = "local-secret"
            suspend fun config(vararg args: String): String {
                val output = mutableListOf<String>()
                val exit = dispatchCli(listOf("config") + args, { text, _ -> fail(text) }, forward = { fail("Not local") }) {
                    executeCliConfigCommand(
                        assertIs<ConfigLeafCommand>(it), env = { null }, defaultHome = { root }, fileSystem = fs,
                        verifyConnection = { backend, credential ->
                            assertEquals(url, backend)
                            assertEquals(token, credential)
                        },
                        writeStdout = output::add,
                    )
                }
                assertEquals(0, exit)
                return output.single().also { assertFalse(token in it) }
            }

            fun status(text: String) = Json.decodeFromString(CliConfigStatusOutput.serializer(), text)
            assertFalse(status(config("status")).configured)
            config("login", "--backend-url", "$url/", "--token", token)
            assertEquals(PartialClientConfig(url, token), ClientConfigStore.load(auth))
            assertTrue(status(config("status")).configured)
            assertTrue(Json.decodeFromString(CliConfigLogoutOutput.serializer(), config("logout")).removed)
            assertFalse(fs.exists(auth))
            assertFalse(Json.decodeFromString(CliConfigLogoutOutput.serializer(), config("logout")).removed)
        }
    }

    test("daemon registration stays local and client logout preserves daemon auth") {
        withCliSandbox { root ->
            val auth = Path(root, "auth.yml")
            val env = mapOf(KodexAuthConfigEnvironmentVariable to auth.toString())
            val token = "local-daemon-secret"
            val messages = mutableListOf<Pair<String, Boolean>>()
            val args = listOf(
                "daemon", "register", "--backend-url", "https://example.test:8443", "--token", token,
                "--env-id", "env-workstation-01", "--name", "Workstation 01", "--backend-id", "backend-main",
                "--hostname", "ws01.local", "--reconnect-delay-ms", "2500",
            )
            val registered = dispatchCli(args, { text, _ -> fail(text) }, forward = { fail("Not local") }) {
                executeCliDaemonCommand(assertIs<DaemonRegisterCommand>(it), { text, error -> messages += text to error }, env::get)
            }
            assertEquals(0, registered)
            assertTrue(messages.none { (text, _) -> token in text })
            val loaded = ClientAgentConfigStore.load(auth)
            assertEquals(token, loaded.token)
            assertEquals(EnvironmentId("env-workstation-01"), loaded.environmentId)
            assertEquals(BackendInstanceId("backend-main"), loaded.expectedBackendInstanceId)
            assertEquals("ws01.local", loaded.hostname)
            assertEquals(2500L, loaded.reconnectDelayMillis)

            ClientConfigStore.save(auth, "https://example.test:8443", "client-secret")
            assertEquals(0, dispatchCli(listOf("config", "logout"), { text, _ -> fail(text) }, forward = { fail("Not local") }) {
                executeCliConfigCommand(assertIs<ConfigLogoutCommand>(it), env = env::get, writeStdout = {})
            })
            assertNull(ClientAgentConfigStore.loadAuth(auth)?.clientToken)
            assertEquals(loaded.environmentId, ClientAgentConfigStore.loadAuth(auth)?.daemon?.environmentId)

            val missing = Path(root, "missing.yml")
            messages.clear()
            val exit = dispatchCli(listOf("daemon", "run", "--config", missing.toString()), { text, _ -> fail(text) },
                forward = { fail("Not local") }) {
                executeCliDaemonCommand(assertIs<DaemonRunCommand>(it), { text, error -> messages += text to error }, env::get)
            }
            assertNotEquals(0, exit)
            assertTrue(messages.single().second)
            assertContains(messages.single().first, "does not exist")
        }
    }
}
