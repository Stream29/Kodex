@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.TerminalRecord
import io.lettuce.core.KeyValue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val ExpectedLivenessFields = listOf(
    "status",
    "environmentId",
    "agentId",
)

private val ExpectedRecordFields = listOf(
    "ref",
    "environmentId",
    "agentId",
    "name",
    "command",
    "cwd",
    "shell",
    "status",
    "exitCode",
    "totalByteCount",
    "retainedStartOffset",
    "createdAtMs",
    "updatedAtMs",
    "expiresAtMs",
    "hardDeadlineMs",
)

private val ExcludedInternalFields = listOf(
    "dispatchTicket",
    "rootAgentId",
    "headEnd",
    "tailStart",
    "notifyOnExit",
)

private val FullRedisHashFields = (ExpectedRecordFields + ExcludedInternalFields).toSet()

private fun simulateHmget(
    fullHash: Map<String, ByteArray>,
    projection: TerminalMetaProjection,
): List<KeyValue<ByteArray, ByteArray>> =
    projection.fields.indices.map { index ->
        val field = projection.fields[index]
        val keyBytes = projection.encodedKeys[index]
        val value = fullHash[field]
        if (value != null) KeyValue.just(keyBytes, value) else KeyValue.empty(keyBytes)
    }

private fun decodeFullHashReference(fullHash: Map<String, ByteArray>): Map<String, String> =
    fullHash.mapValues { (_, bytes) -> bytes.decodeToString() }

private fun baseFullMetaHash(
    ref: EnvironmentTerminalRef = EnvironmentTerminalRef.forAgent(7, 3),
    overrides: Map<String, String?> = emptyMap(),
): Map<String, ByteArray> {
    val entries = linkedMapOf(
        "ref" to ref.value,
        "dispatchTicket" to "ticket-001",
        "environmentId" to "env-main",
        "agentId" to "7",
        "rootAgentId" to "1",
        "name" to "Build project",
        "command" to "./gradlew test",
        "cwd" to "/workspace/kodex",
        "shell" to "zsh",
        "status" to "running",
        "exitCode" to "",
        "totalByteCount" to "4096",
        "headEnd" to "2048",
        "tailStart" to "3072",
        "retainedStartOffset" to "1024",
        "createdAtMs" to "1700000000000",
        "updatedAtMs" to "1700000005000",
        "expiresAtMs" to "1700000065000",
        "hardDeadlineMs" to "1700000300000",
        "notifyOnExit" to "1",
    )
    for ((key, value) in overrides) {
        if (value == null) entries.remove(key) else entries[key] = value
    }
    return entries.mapValues { (_, v) -> v.encodeToByteArray() }
}

private fun resolveTestEnvName(envId: String): String = when (envId) {
    "env-main" -> "MacBook Pro"
    "env-linux" -> "Linux Build Box"
    else -> envId
}

private fun expectedDetails(record: TerminalRecord): EnvironmentTerminalDetails =
    EnvironmentTerminalDetails(
        ref = record.summary.ref,
        environmentId = record.summary.environmentId,
        environmentName = record.summary.environmentName,
        agentId = record.summary.agentId,
        name = record.summary.name,
        command = record.summary.command,
        cwd = record.summary.cwd,
        shell = record.summary.shell,
        lifecycle = record.summary.lifecycle,
        createdAt = record.summary.createdAt,
        updatedAt = record.updatedAt,
        totalByteCount = record.totalByteCount,
        retainedStartOffset = record.retainedStartOffset,
        hardDeadlineAt = record.summary.hardDeadlineAt,
    )

val redisEnvironmentTerminalMetaProjectionTest by testSuite {
    test("projections define exact field sets, exclude internal fields, and pre-encode matching UTF-8 keys") {
        assertEquals(ExpectedLivenessFields, TerminalMetaProjection.Liveness.fields)
        assertEquals(3, TerminalMetaProjection.Liveness.fields.size)

        assertEquals(ExpectedRecordFields, TerminalMetaProjection.Record.fields)
        assertEquals(15, TerminalMetaProjection.Record.fields.size)

        val livenessSet = TerminalMetaProjection.Liveness.fields.toSet()
        val recordSet = TerminalMetaProjection.Record.fields.toSet()
        assertEquals(3, livenessSet.size)
        assertEquals(15, recordSet.size)
        assertTrue(recordSet.containsAll(livenessSet))

        for (excluded in ExcludedInternalFields) {
            assertFalse(excluded in livenessSet, "Liveness must exclude $excluded")
            assertFalse(excluded in recordSet, "Record must exclude $excluded")
        }
        assertEquals(20, FullRedisHashFields.size)
        assertEquals(FullRedisHashFields, recordSet + ExcludedInternalFields)

        for (projection in TerminalMetaProjection.entries) {
            assertEquals(projection.fields.size, projection.encodedKeys.size)
            for (index in projection.fields.indices) {
                assertTrue(
                    projection.fields[index].encodeToByteArray().contentEquals(projection.encodedKeys[index]),
                    "Encoded key mismatch at slot $index for ${projection.name}",
                )
            }
        }
    }

    test("decodeTerminalMeta aligns strictly by slot index, preserves empty strings, round-trips UTF-8, and fails closed on length mismatch") {
        val fields = listOf("first", "second", "third", "fourth")
        fun kv(name: String, value: String?): KeyValue<ByteArray, ByteArray> {
            val keyBytes = name.encodeToByteArray()
            return if (value == null) KeyValue.empty(keyBytes) else KeyValue.just(keyBytes, value.encodeToByteArray())
        }

        // Leading and middle missing slots must not shift subsequent fields.
        val sparse = decodeTerminalMeta(
            fields = fields,
            values = listOf(
                kv("first", null),
                kv("second", "v2"),
                kv("third", null),
                kv("fourth", "v4"),
            ),
        )
        assertEquals(mapOf("second" to "v2", "fourth" to "v4"), sparse)
        assertFalse("first" in sparse)
        assertFalse("third" in sparse)

        // Trailing missing slot preserves earlier entries.
        val trailingMissing = decodeTerminalMeta(
            fields = fields,
            values = listOf(
                kv("first", "v1"),
                kv("second", "v2"),
                kv("third", "v3"),
                kv("fourth", null),
            ),
        )
        assertEquals(mapOf("first" to "v1", "second" to "v2", "third" to "v3"), trailingMissing)

        // All missing slots decode to empty map.
        val allMissing = decodeTerminalMeta(
            fields = fields,
            values = fields.map { kv(it, null) },
        )
        assertEquals(emptyMap(), allMissing)

        // Present empty byte array decodes to "" and stays distinct from a missing slot.
        val emptyVsMissing = decodeTerminalMeta(
            fields = listOf("cwd", "shell", "command"),
            values = listOf(
                KeyValue.just("cwd".encodeToByteArray(), byteArrayOf()),
                KeyValue.empty("shell".encodeToByteArray()),
                KeyValue.just("command".encodeToByteArray(), byteArrayOf()),
            ),
        )
        assertTrue("cwd" in emptyVsMissing)
        assertEquals("", emptyVsMissing["cwd"])
        assertFalse("shell" in emptyVsMissing)
        assertNull(emptyVsMissing["shell"])
        assertTrue("command" in emptyVsMissing)
        assertEquals("", emptyVsMissing["command"])

        // Slot alignment relies on positional index rather than KeyValue.key bytes.
        val positional = decodeTerminalMeta(
            fields = listOf("status", "environmentId", "agentId"),
            values = listOf(
                KeyValue.empty("ignored-0".encodeToByteArray()),
                KeyValue.just("ignored-1".encodeToByteArray(), "env-a".encodeToByteArray()),
                KeyValue.just("ignored-2".encodeToByteArray(), "42".encodeToByteArray()),
            ),
        )
        assertEquals(mapOf("environmentId" to "env-a", "agentId" to "42"), positional)

        // Multi-byte UTF-8 values (CJK, emoji, symbols) round-trip verbatim.
        val utf8Command = "echo '终端输出测试 🚀 café αβγ' && printf ''"
        val utf8Cwd = "/tmp/工作区/测试-目录"
        val utf8Decoded = decodeTerminalMeta(
            fields = listOf("command", "cwd", "name"),
            values = listOf(
                kv("command", utf8Command),
                kv("cwd", utf8Cwd),
                kv("name", ""),
            ),
        )
        assertEquals(
            mapOf("command" to utf8Command, "cwd" to utf8Cwd, "name" to ""),
            utf8Decoded,
        )

        // Mismatched lengths (empty, truncated, oversized) fail closed to emptyMap().
        assertEquals(emptyMap(), decodeTerminalMeta(fields, emptyList()))
        assertEquals(
            emptyMap(),
            decodeTerminalMeta(fields, listOf(kv("first", "v1"), kv("second", "v2"))),
        )
        assertEquals(
            emptyMap(),
            decodeTerminalMeta(
                fields,
                listOf(
                    kv("first", "v1"),
                    kv("second", "v2"),
                    kv("third", "v3"),
                    kv("fourth", "v4"),
                    kv("extra", "v5"),
                ),
            ),
        )
    }

    test("isTerminalRunningMeta over 3-field HMGET projection matches 20-field full hash across truth table and large payloads") {
        val statuses = listOf("running", "exited", "killed", "", "unknown", null)
        val envValues = listOf("env-main", "env-other", "", null)
        val agentFieldValues = listOf("42", "99", "", "non-numeric", null)
        val queryEnvs = listOf(EnvironmentId("env-main"), EnvironmentId("env-other"))
        val queryAgents = listOf(null, AgentId(42), AgentId(99))
        val hugeCommand = "echo " + "命令载荷-".repeat(8192)
        val hugeCwd = "/workspace/" + "nested/".repeat(512)

        for (status in statuses) {
            for (envValue in envValues) {
                for (agentField in agentFieldValues) {
                    val fullHash = baseFullMetaHash(
                        overrides = mapOf(
                            "status" to status,
                            "environmentId" to envValue,
                            "agentId" to agentField,
                            "command" to hugeCommand,
                            "cwd" to hugeCwd,
                            "dispatchTicket" to "ticket-${status ?: "none"}",
                            "rootAgentId" to "999",
                            "headEnd" to "131072",
                            "tailStart" to "262144",
                            "notifyOnExit" to "0",
                        ),
                    )
                    val fullMap = decodeFullHashReference(fullHash)
                    val projectedMap = decodeTerminalMeta(
                        TerminalMetaProjection.Liveness.fields,
                        simulateHmget(fullHash, TerminalMetaProjection.Liveness),
                    )

                    for (queryEnv in queryEnvs) {
                        for (queryAgent in queryAgents) {
                            val contractExpected =
                                status == "running" &&
                                    envValue == queryEnv.value &&
                                    (queryAgent == null || agentField == queryAgent.value.toString())

                            val fullResult = isTerminalRunningMeta(fullMap, queryEnv, queryAgent)
                            val projectedResult = isTerminalRunningMeta(projectedMap, queryEnv, queryAgent)

                            assertEquals(
                                contractExpected,
                                fullResult,
                                "Full hash mismatch for status=$status env=$envValue agent=$agentField query=($queryEnv,$queryAgent)",
                            )
                            assertEquals(
                                fullResult,
                                projectedResult,
                                "Projection mismatch for status=$status env=$envValue agent=$agentField query=($queryEnv,$queryAgent)",
                            )
                        }
                    }
                }
            }
        }

        // Absent Redis key yields all-empty HMGET slots and rejects liveness.
        val missingKeyProjected = decodeTerminalMeta(
            TerminalMetaProjection.Liveness.fields,
            simulateHmget(emptyMap(), TerminalMetaProjection.Liveness),
        )
        assertFalse(isTerminalRunningMeta(missingKeyProjected, EnvironmentId("env-main"), null))
        assertFalse(isTerminalRunningMeta(missingKeyProjected, EnvironmentId("env-main"), AgentId(42)))
    }

    test("parseTerminalMeta over 15-field HMGET projection matches 20-field full hash across lifecycles, defaults, failures, and excluded-field variations") {
        val agentRef = EnvironmentTerminalRef.forAgent(7, 3)
        val cliRef = EnvironmentTerminalRef.forCli(9)
        val seqRef = EnvironmentTerminalRef.fromSequence(42L)

        data class ParseCase(
            val label: String,
            val fullHash: Map<String, ByteArray>,
            val expected: TerminalRecord?,
        )

        val cases = listOf(
            ParseCase(
                label = "running terminal with full fields",
                fullHash = baseFullMetaHash(ref = agentRef),
                expected = TerminalRecord(
                    summary = EnvironmentTerminalSummary(
                        ref = agentRef,
                        environmentId = "env-main",
                        environmentName = "MacBook Pro",
                        agentId = AgentId(7),
                        name = "Build project",
                        command = "./gradlew test",
                        cwd = "/workspace/kodex",
                        shell = "zsh",
                        lifecycle = TerminalLifecycle.Running,
                        createdAt = Instant.fromEpochMilliseconds(1700000000000L),
                        hardDeadlineAt = Instant.fromEpochMilliseconds(1700000300000L),
                    ),
                    totalByteCount = 4096uL,
                    retainedStartOffset = 1024uL,
                    updatedAt = Instant.fromEpochMilliseconds(1700000005000L),
                    storageExpireAt = Instant.fromEpochMilliseconds(1700000065000L),
                ),
            ),
            ParseCase(
                label = "exited with code 0",
                fullHash = baseFullMetaHash(
                    ref = cliRef,
                    overrides = mapOf(
                        "environmentId" to "env-linux",
                        "agentId" to "",
                        "status" to "exited",
                        "exitCode" to "0",
                        "totalByteCount" to "5000000000",
                        "retainedStartOffset" to "1000000000",
                    ),
                ),
                expected = TerminalRecord(
                    summary = EnvironmentTerminalSummary(
                        ref = cliRef,
                        environmentId = "env-linux",
                        environmentName = "Linux Build Box",
                        agentId = null,
                        name = "Build project",
                        command = "./gradlew test",
                        cwd = "/workspace/kodex",
                        shell = "zsh",
                        lifecycle = TerminalLifecycle.Exited(0),
                        createdAt = Instant.fromEpochMilliseconds(1700000000000L),
                        hardDeadlineAt = Instant.fromEpochMilliseconds(1700000300000L),
                    ),
                    totalByteCount = 5_000_000_000uL,
                    retainedStartOffset = 1_000_000_000uL,
                    updatedAt = Instant.fromEpochMilliseconds(1700000005000L),
                    storageExpireAt = Instant.fromEpochMilliseconds(1700000065000L),
                ),
            ),
            ParseCase(
                label = "exited with code 137",
                fullHash = baseFullMetaHash(
                    ref = seqRef,
                    overrides = mapOf(
                        "environmentId" to "env-unknown",
                        "status" to "exited",
                        "exitCode" to "137",
                    ),
                ),
                expected = TerminalRecord(
                    summary = EnvironmentTerminalSummary(
                        ref = seqRef,
                        environmentId = "env-unknown",
                        environmentName = "env-unknown",
                        agentId = AgentId(7),
                        name = "Build project",
                        command = "./gradlew test",
                        cwd = "/workspace/kodex",
                        shell = "zsh",
                        lifecycle = TerminalLifecycle.Exited(137),
                        createdAt = Instant.fromEpochMilliseconds(1700000000000L),
                        hardDeadlineAt = Instant.fromEpochMilliseconds(1700000300000L),
                    ),
                    totalByteCount = 4096uL,
                    retainedStartOffset = 1024uL,
                    updatedAt = Instant.fromEpochMilliseconds(1700000005000L),
                    storageExpireAt = Instant.fromEpochMilliseconds(1700000065000L),
                ),
            ),
            ParseCase(
                label = "killed terminal",
                fullHash = baseFullMetaHash(
                    ref = agentRef,
                    overrides = mapOf(
                        "status" to "killed",
                        "exitCode" to "",
                    ),
                ),
                expected = TerminalRecord(
                    summary = EnvironmentTerminalSummary(
                        ref = agentRef,
                        environmentId = "env-main",
                        environmentName = "MacBook Pro",
                        agentId = AgentId(7),
                        name = "Build project",
                        command = "./gradlew test",
                        cwd = "/workspace/kodex",
                        shell = "zsh",
                        lifecycle = TerminalLifecycle.Killed,
                        createdAt = Instant.fromEpochMilliseconds(1700000000000L),
                        hardDeadlineAt = Instant.fromEpochMilliseconds(1700000300000L),
                    ),
                    totalByteCount = 4096uL,
                    retainedStartOffset = 1024uL,
                    updatedAt = Instant.fromEpochMilliseconds(1700000005000L),
                    storageExpireAt = Instant.fromEpochMilliseconds(1700000065000L),
                ),
            ),
            ParseCase(
                label = "empty name falls back to command, empty cwd stays empty string, empty optional fields become null",
                fullHash = baseFullMetaHash(
                    ref = agentRef,
                    overrides = mapOf(
                        "name" to "",
                        "command" to "printf '中文命令'",
                        "cwd" to "",
                        "shell" to "",
                        "agentId" to "",
                        "hardDeadlineMs" to "",
                    ),
                ),
                expected = TerminalRecord(
                    summary = EnvironmentTerminalSummary(
                        ref = agentRef,
                        environmentId = "env-main",
                        environmentName = "MacBook Pro",
                        agentId = null,
                        name = "printf '中文命令'",
                        command = "printf '中文命令'",
                        cwd = "",
                        shell = null,
                        lifecycle = TerminalLifecycle.Running,
                        createdAt = Instant.fromEpochMilliseconds(1700000000000L),
                        hardDeadlineAt = null,
                    ),
                    totalByteCount = 4096uL,
                    retainedStartOffset = 1024uL,
                    updatedAt = Instant.fromEpochMilliseconds(1700000005000L),
                    storageExpireAt = Instant.fromEpochMilliseconds(1700000065000L),
                ),
            ),
            ParseCase(
                label = "missing cwd falls back to tilde, missing optional and numeric fields use defaults",
                fullHash = baseFullMetaHash(
                    ref = agentRef,
                    overrides = mapOf(
                        "name" to null,
                        "command" to "ls -la",
                        "cwd" to null,
                        "shell" to null,
                        "agentId" to null,
                        "hardDeadlineMs" to null,
                        "createdAtMs" to null,
                        "updatedAtMs" to "not-a-timestamp",
                        "totalByteCount" to null,
                        "retainedStartOffset" to "bad-uint",
                    ),
                ),
                expected = TerminalRecord(
                    summary = EnvironmentTerminalSummary(
                        ref = agentRef,
                        environmentId = "env-main",
                        environmentName = "MacBook Pro",
                        agentId = null,
                        name = "ls -la",
                        command = "ls -la",
                        cwd = "~",
                        shell = null,
                        lifecycle = TerminalLifecycle.Running,
                        createdAt = Instant.fromEpochMilliseconds(0L),
                        hardDeadlineAt = null,
                    ),
                    totalByteCount = 0uL,
                    retainedStartOffset = 0uL,
                    updatedAt = Instant.fromEpochMilliseconds(0L),
                    storageExpireAt = Instant.fromEpochMilliseconds(1700000065000L),
                ),
            ),
            ParseCase(
                label = "missing command defaults both name and command to empty string",
                fullHash = baseFullMetaHash(
                    ref = agentRef,
                    overrides = mapOf("name" to null, "command" to null),
                ),
                expected = TerminalRecord(
                    summary = EnvironmentTerminalSummary(
                        ref = agentRef,
                        environmentId = "env-main",
                        environmentName = "MacBook Pro",
                        agentId = AgentId(7),
                        name = "",
                        command = "",
                        cwd = "/workspace/kodex",
                        shell = "zsh",
                        lifecycle = TerminalLifecycle.Running,
                        createdAt = Instant.fromEpochMilliseconds(1700000000000L),
                        hardDeadlineAt = Instant.fromEpochMilliseconds(1700000300000L),
                    ),
                    totalByteCount = 4096uL,
                    retainedStartOffset = 1024uL,
                    updatedAt = Instant.fromEpochMilliseconds(1700000005000L),
                    storageExpireAt = Instant.fromEpochMilliseconds(1700000065000L),
                ),
            ),
            ParseCase(
                label = "exited missing exitCode returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("status" to "exited", "exitCode" to null)),
                expected = null,
            ),
            ParseCase(
                label = "exited empty exitCode returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("status" to "exited", "exitCode" to "")),
                expected = null,
            ),
            ParseCase(
                label = "exited invalid exitCode returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("status" to "exited", "exitCode" to "abc")),
                expected = null,
            ),
            ParseCase(
                label = "missing ref returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("ref" to null)),
                expected = null,
            ),
            ParseCase(
                label = "invalid ref returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("ref" to "invalid ref!")),
                expected = null,
            ),
            ParseCase(
                label = "missing environmentId returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("environmentId" to null)),
                expected = null,
            ),
            ParseCase(
                label = "missing expiresAtMs returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("expiresAtMs" to null)),
                expected = null,
            ),
            ParseCase(
                label = "invalid expiresAtMs returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("expiresAtMs" to "not-a-number")),
                expected = null,
            ),
            ParseCase(
                label = "missing status returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("status" to null)),
                expected = null,
            ),
            ParseCase(
                label = "invalid status returns null",
                fullHash = baseFullMetaHash(overrides = mapOf("status" to "disconnected")),
                expected = null,
            ),
            ParseCase(
                label = "absent key returns null",
                fullHash = emptyMap(),
                expected = null,
            ),
        )

        val excludedVariants: List<Map<String, String?>> = listOf(
            emptyMap(),
            mapOf(
                "dispatchTicket" to null,
                "rootAgentId" to null,
                "headEnd" to null,
                "tailStart" to null,
                "notifyOnExit" to null,
            ),
            mapOf(
                "dispatchTicket" to "alt-ticket-🎉-" + "x".repeat(256),
                "rootAgentId" to "88888",
                "headEnd" to "999999",
                "tailStart" to "1234567",
                "notifyOnExit" to "0",
            ),
        )

        for (case in cases) {
            for ((variantIndex, excludedPatch) in excludedVariants.withIndex()) {
                val hashWithVariant = case.fullHash.toMutableMap().apply {
                    for ((key, value) in excludedPatch) {
                        if (case.fullHash.isEmpty()) continue
                        if (value == null) remove(key) else put(key, value.encodeToByteArray())
                    }
                }
                val fullRecord = parseTerminalMeta(
                    decodeFullHashReference(hashWithVariant),
                    ::resolveTestEnvName,
                )
                val projectedRecord = parseTerminalMeta(
                    decodeTerminalMeta(
                        TerminalMetaProjection.Record.fields,
                        simulateHmget(hashWithVariant, TerminalMetaProjection.Record),
                    ),
                    ::resolveTestEnvName,
                )

                assertEquals(
                    case.expected,
                    fullRecord,
                    "Full hash record mismatch for '${case.label}' (variant $variantIndex)",
                )
                assertEquals(
                    fullRecord,
                    projectedRecord,
                    "Projected record mismatch for '${case.label}' (variant $variantIndex)",
                )
                assertEquals(
                    case.expected?.summary,
                    projectedRecord?.summary,
                    "Projected summary mismatch for '${case.label}' (variant $variantIndex)",
                )
                if (case.expected != null) {
                    val actual = assertNotNull(projectedRecord)
                    val full = assertNotNull(fullRecord)
                    assertEquals(expectedDetails(case.expected), actual.toDetails())
                    assertEquals(full.toDetails(), actual.toDetails())
                } else {
                    assertNull(projectedRecord)
                }
            }
        }
    }
}
