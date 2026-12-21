package io.github.stream29.kodex.terminal

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Instant

private fun assertProjectionMatches(record: TerminalRecord, details: EnvironmentTerminalDetails) {
    assertEquals(record.summary.ref, details.ref)
    assertEquals(record.summary.environmentId, details.environmentId)
    assertEquals(record.summary.environmentName, details.environmentName)
    assertEquals(record.summary.agentId, details.agentId)
    assertEquals(record.summary.name, details.name)
    assertEquals(record.summary.command, details.command)
    assertEquals(record.summary.cwd, details.cwd)
    assertEquals(record.summary.shell, details.shell)
    assertEquals(record.summary.lifecycle, details.lifecycle)
    assertEquals(record.summary.createdAt, details.createdAt)
    assertEquals(record.updatedAt, details.updatedAt)
    assertEquals(record.totalByteCount, details.totalByteCount)
    assertEquals(record.retainedStartOffset, details.retainedStartOffset)
    assertEquals(record.summary.hardDeadlineAt, details.hardDeadlineAt)
    assertEquals(record.summary.exitedEventId, details.exitedEventId)
}

val terminalRecordDetailsTest by testSuite {
    test("default exitedEventId projection reuses summary reference and preserves all projected fields") {
        val records = listOf(
            TerminalRecord(
                summary = EnvironmentTerminalSummary(
                    ref = EnvironmentTerminalRef.forAgent(agentId = 42, sequence = 7L),
                    environmentId = "env-mac",
                    environmentName = "MacBook",
                    agentId = AgentId(42),
                    name = "build-watch",
                    command = "echo ok",
                    cwd = "/workspace",
                    shell = "zsh",
                    lifecycle = TerminalLifecycle.Running,
                    createdAt = Instant.parse("2026-12-21T01:00:00Z"),
                    hardDeadlineAt = Instant.parse("2026-12-21T03:00:00Z"),
                ),
                totalByteCount = 4096uL,
                retainedStartOffset = 512uL,
                updatedAt = Instant.parse("2026-12-21T01:05:00Z"),
                storageExpireAt = Instant.parse("2026-12-21T02:00:00Z"),
            ),
            TerminalRecord(
                summary = EnvironmentTerminalSummary(
                    ref = EnvironmentTerminalRef.forCli(sequence = 3L),
                    environmentId = "env-linux",
                    environmentName = "Linux",
                    command = "false",
                    cwd = "~",
                    lifecycle = TerminalLifecycle.Exited(exitCode = 17),
                    createdAt = Instant.parse("2026-12-21T04:00:00Z"),
                ),
                totalByteCount = 0uL,
                retainedStartOffset = 0uL,
                updatedAt = Instant.parse("2026-12-21T04:00:10Z"),
                storageExpireAt = Instant.parse("2026-12-21T04:01:10Z"),
            ),
            TerminalRecord(
                summary = EnvironmentTerminalSummary(
                    ref = EnvironmentTerminalRef.fromSequence(9L),
                    environmentId = "env-ci",
                    environmentName = "CI",
                    agentId = AgentId(99),
                    name = "worker",
                    command = "sleep 60",
                    cwd = "/tmp",
                    shell = "bash",
                    lifecycle = TerminalLifecycle.Killed,
                    createdAt = Instant.parse("2026-12-21T05:00:00Z"),
                ),
                totalByteCount = 1024uL,
                retainedStartOffset = 128uL,
                updatedAt = Instant.parse("2026-12-21T05:00:30Z"),
                storageExpireAt = Instant.parse("2026-12-21T05:01:30Z"),
            ),
        )

        for (record in records) {
            val details = record.toDetails()
            assertEquals("terminal:${record.summary.ref.value}:exited", details.exitedEventId)
            assertSame(record.summary.exitedEventId, details.exitedEventId)
            assertProjectionMatches(record, details)
        }
    }

    test("explicit non-default exitedEventId on summary is preserved verbatim") {
        val ref = EnvironmentTerminalRef.forAgent(agentId = 7, sequence = 11L)
        val explicitExitedEventId = "custom:terminal:${ref.value}:exited"
        val record = TerminalRecord(
            summary = EnvironmentTerminalSummary(
                ref = ref,
                environmentId = "env-override",
                environmentName = "Override",
                agentId = AgentId(7),
                name = "custom-event",
                command = "pwd",
                cwd = "/opt/work",
                shell = "sh",
                lifecycle = TerminalLifecycle.Running,
                createdAt = Instant.parse("2026-12-21T06:00:00Z"),
                hardDeadlineAt = Instant.parse("2026-12-21T08:00:00Z"),
                exitedEventId = explicitExitedEventId,
            ),
            totalByteCount = 2048uL,
            retainedStartOffset = 256uL,
            updatedAt = Instant.parse("2026-12-21T06:10:00Z"),
            storageExpireAt = Instant.parse("2026-12-21T07:00:00Z"),
        )

        val details = record.toDetails()
        assertEquals(explicitExitedEventId, details.exitedEventId)
        assertSame(record.summary.exitedEventId, details.exitedEventId)
        assertProjectionMatches(record, details)
    }
}
