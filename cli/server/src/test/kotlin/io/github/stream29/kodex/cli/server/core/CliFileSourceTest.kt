package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.CliParseResult

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class CliFileSourceTest {
    private val linux = EnvironmentDescriptor(EnvironmentId("env-linux"), "linux", OsPlatform.Linux, "host", EnvironmentStatus.Online)
    private val windows = EnvironmentDescriptor(EnvironmentId("env-win"), "win", OsPlatform.Windows, "host", EnvironmentStatus.Online)
    private val offline = linux.copy(environmentId = EnvironmentId("env-offline"), displayName = "away", status = EnvironmentStatus.Offline)
    private var environments = listOf(linux, windows, offline)
    private val reads = mutableListOf<Pair<CliMediaTarget, String>>()
    private var bytes = " text\r\n".encodeToByteArray()
    private val gateway = CliMediaGateway(
        Proxy.newProxyInstance(CliCoreBackend::class.java.classLoader, arrayOf(CliCoreBackend::class.java)) { _, method, _ ->
            check(method.name == "getEnvironments") { "Unexpected backend call: ${method.name}" }
            environments
        } as CliCoreBackend,
        object : CliMediaFiles {
            override suspend fun read(target: CliMediaTarget, path: String, maxBytes: Long): ByteArray? {
                reads += target to path
                return bytes.takeIf { it.size <= maxBytes }
            }

            override suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String = error("unexpected write")
        },
    )

    @Test
    fun selectorOverridesMissingOrOfflineDefaultBeforeItIsEvaluated() = runBlocking {
        assertEquals(" text\r\n", gateway.readText(null, "/ignored", "linux: query.sql ", 64))
        gateway.readText(offline.environmentId, null, "win:C:\\query.sql", 64)
        gateway.readReference(CliMediaTarget(offline.environmentId), "linux:preview.png", 64)
        assertEquals(listOf(
            CliMediaTarget(linux.environmentId) to " query.sql ",
            CliMediaTarget(windows.environmentId) to "C:\\query.sql",
            CliMediaTarget(linux.environmentId) to "preview.png",
        ), reads)
    }

    @Test
    fun unqualifiedPathsUseOnlyTheVerifiedHostAndProcessCwd() = runBlocking {
        environments = emptyList()
        gateway.readText(linux.environmentId, "/process", "./a:b", 64)
        assertEquals(CliMediaTarget(linux.environmentId, "/process") to "./a:b", reads.single())
        assertFailsWith<CliUsageException> { gateway.readText(linux.environmentId, null, "relative", 64) }
        assertFailsWith<CliUsageException> { gateway.readText(null, "/ignored", "/absolute", 64) }
        environments = listOf(windows)
        assertFailsWith<CliUsageException> { gateway.readText(null, "/ignored", "relative", 64) }
        gateway.readText(null, null, "C:\\dir\\file", 64)
        assertEquals(CliMediaTarget(windows.environmentId) to "C:\\dir\\file", reads.last())
    }

    @Test
    fun invalidSourcesFailBeforeIoAndOfflineIsDistinctFromUnknown() = runBlocking {
        for (path in listOf(" ", ":x", "linux:", " :x", "/ambiguous", "unregistered:x")) {
            assertFailsWith<CliUsageException> { gateway.readText(null, null, path, 64) }
        }
        val failure = assertFailsWith<CliMediaFailure> { gateway.readText(null, null, "away:x", 64) }
        assertContains(failure.message.orEmpty(), "offline")
        assertEquals(0, reads.size)
    }

    @Test
    fun commitReadsOnlyTheTodoFromTheDaemon() = runBlocking {
        bytes = "[]".encodeToByteArray()
        val parsed = CliContract.parse(listOf("agent", "commit", "-m", "done", "--file=linux:todo")) as CliParseResult.ParsedCommand
        val args = CliArguments(parsed.arguments) { path, limit -> gateway.readText(null, null, path, limit) }
        assertEquals("done", args.option("--message"))
        assertEquals("[]", args.textInput("--todo", required = false, maxBytes = 64 * 1024))
        assertEquals("todo", reads.single().second)
    }

    @Test
    fun byteLimitPrecedesStrictDecodingAndEmptyIsNotAbsent() = runBlocking {
        bytes = "界".encodeToByteArray()
        assertFailsWith<CliUsageException> { gateway.readText(null, null, "linux:f", 2) }
        bytes = byteArrayOf(-1)
        assertFailsWith<CliUsageException> { gateway.readText(null, null, "linux:f", 2) }
        bytes = byteArrayOf()
        assertEquals("", gateway.readText(null, null, "linux:f", 2))
    }
}
