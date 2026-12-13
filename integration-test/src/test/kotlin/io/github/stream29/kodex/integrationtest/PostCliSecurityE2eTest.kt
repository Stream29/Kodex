package io.github.stream29.kodex.integrationtest

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliWireProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val CliHelp = CliWireProtocol.encodeRequest(CliInvocation.Command(listOf("--help"), tty = false)).decodeToString()
private val InternalTables = listOf("pg_wakeup_outbox", "sessions", "schedules")

val PostCliSecurityE2eTest by testSuite {
    test("the native CLI accepts a device bearer at the default backend origin") {
        T21bBackendFixture().use { fixture ->
            assertTrue(fixture.cli("environment", "list", env = mapOf("KODEX_BACKEND_URL" to fixture.baseUrl)).ok().isNotBlank())
        }
    }

    test("POST /cli rejects a missing or stale protocol before authentication and body decoding") {
        T21bBackendFixture().use { fixture ->
            for (version in listOf(null, "0.0.0")) {
                val request = fixture.requestBuilder("/api/cli", token = null, version = version)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("not-json")).build()
                val response = fixture.client.send(request, HttpResponse.BodyHandlers.ofString())
                assertEquals(426, response.statusCode(), response.body())
                assertContains(response.body(), fixture.protocolVersion)
            }
            val discovery = fixture.request(
                "POST", "/api/cli", CliWireProtocol.encodeRequest(CliInvocation.DiscoverDynamicCommands).decodeToString(),
            )
            assertEquals(200, discovery.statusCode(), discovery.body())
            assertEquals(emptyList(), CliWireProtocol.decodeDynamicCommands(discovery.body()))
        }
    }

    test("the mounted CLI route denies an authenticated operator cookie and environment bearer") {
        T21bBackendFixture().use { fixture ->
            assertEquals(200, fixture.request("POST", "/api/cli", CliHelp).statusCode())
            val password = "t21b-test-${UUID.randomUUID()}"
            fixture.initAdmin(password)
            val origin = mapOf("Origin" to fixture.baseUrl)
            val login = fixture.request(
                "POST", "/api/v1/auth/login/password", """{"username":"admin","password":"$password"}""",
                token = null, headers = origin,
            )
            assertEquals(200, login.statusCode(), login.body())
            val cookie = assertNotNull(login.headers().allValues("set-cookie").firstOrNull()).substringBefore(';')
            val session = fixture.request("GET", "/api/v1/auth/session", token = null, cookie = cookie)
            assertEquals(200, session.statusCode(), session.body())
            val deniedCookie = fixture.request(
                "POST", "/api/cli", CliHelp, token = null, cookie = cookie, headers = origin,
            )
            assertEquals(403, deniedCookie.statusCode(), deniedCookie.body())

            val environmentToken = fixture.issueToken("agent", UUID.randomUUID().toString())
            val deniedEnvironment = fixture.request("POST", "/api/cli", CliHelp, token = environmentToken)
            assertEquals(403, deniedEnvironment.statusCode(), deniedEnvironment.body())
            assertEquals(401, fixture.request("POST", "/api/cli", CliHelp, token = null).statusCode())
        }
    }

    test("the desktop relay forbids /api/cli before its authenticated upstream can serve it") {
        T21bBackendFixture().use { fixture ->
            val direct = fixture.request("POST", "/api/cli", CliHelp)
            assertEquals(200, direct.statusCode(), direct.body())
            val launcherDir = Files.createDirectory(fixture.scratch.resolve("headless-launcher"))
            val location = launcherDir.resolve("location")
            // Replace only the OS opener. The thin client still starts its real desktop HTTP host.
            val opener = if (System.getProperty("os.name").startsWith("Mac")) "open" else "xdg-open"
            launcherDir.resolve(opener).toFile().apply {
                writeText("#!/bin/sh\nprintf '%s\\n' \"\$1\" > '${location}'\n")
                check(setExecutable(true))
            }
            val desktop = fixture.startCli("web", pathPrefix = launcherDir)
            try {
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while ((!Files.isRegularFile(location) || Files.size(location) == 0L) &&
                    desktop.isAlive && System.nanoTime() < limit
                ) Thread.sleep(50)
                assertTrue(Files.isRegularFile(location), "Desktop host did not hand a URL to its opener")
                val desktopUrl = URI.create(location.readText().trim())
                assertTrue(desktopUrl.host == "127.0.0.1" || desktopUrl.host == "localhost", "Expected loopback host")
                assertNotEquals(URI.create(fixture.baseUrl).port, desktopUrl.port)
                val response = fixture.client.send(
                    HttpRequest.newBuilder(desktopUrl.resolve("/api/cli")).timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json").header(BusinessProtocolHeader, fixture.protocolVersion)
                        .POST(HttpRequest.BodyPublishers.ofString(CliHelp)).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(403, response.statusCode(), response.body())
            } finally {
                if (desktop.isAlive) desktop.destroy()
                if (!desktop.waitFor(5, TimeUnit.SECONDS)) {
                    desktop.destroyForcibly()
                    assertTrue(desktop.waitFor(5, TimeUnit.SECONDS), "Desktop host not reaped")
                }
            }
        }
    }

    test("agent sql exposes public history but the real SQL role cannot read internal tables") {
        T21bBackendFixture().use { fixture ->
            fun query(statement: String) = fixture.cli(
                "agent", "sql", "--stdin", stdin = statement, env = mapOf("KODEX_BACKEND_URL" to fixture.baseUrl),
            )
            for (table in InternalTables) {
                val denial = fixture.sqlResult("SELECT count(*) FROM kodex.$table;", "kodex_sql_ro")
                assertNotEquals(0, denial.exitCode, "$table unexpectedly readable")
                assertContains(denial.stderr, "42501", message = "PostgreSQL must reject the grant, not miss the relation")
            }
            val public = query("SELECT current_user AS sql_role, count(*) AS commits FROM kodex.agent_commits")
            val result = Json.parseToJsonElement(public.ok()).jsonObject
            assertContains(result.getValue("rows").jsonArray.toString(), "kodex_sql_ro")
            // Verify the same private relations are denied when reached through the CLI.
            for (table in InternalTables) {
                val denial = query("SELECT count(*) FROM kodex.$table")
                assertNotEquals(0, denial.exitCode, "$table unexpectedly readable through the CLI")
                val diagnostic = Json.parseToJsonElement(denial.stderr).jsonObject
                assertTrue(diagnostic.values.any { it.toString().contains("permission", ignoreCase = true) ||
                    it.toString().contains("denied", ignoreCase = true) }, diagnostic.toString())
            }
        }
    }
}
