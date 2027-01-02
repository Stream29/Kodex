package io.github.stream29.kodex.auth

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TestOpId: String = "op-2027-01-01-v0240"
private const val TestPlanSha: String = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
private const val TestOtherPlanSha: String = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
private const val TestDigestHex: String = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
private const val TestDigest: String = "sha256:$TestDigestHex"
private const val TestOtherDigest: String = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
private const val TestVersion: String = "0.24.0"

private val TestCloudRoots = ExpectedRedisKeyRoots(
    turnKeyPrefix = CanonicalTurnExecutionKeyPrefix,
    turnAdmissionKeyPrefix = "kodex:v7:turn",
    envTerminalKeyPrefix = "kodex:v7:turn:env-terminal:v30",
    commandAdmissionNamespace = "prod-a",
)

private val TestJson = Json { encodeDefaults = true }

private fun withTempRoot(block: (Path) -> Unit) {
    val root = Files.createTempDirectory("kodex-target-gate-test-").toRealPath()
    try {
        block(root)
    } finally {
        Files.walk(root).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { path ->
                runCatching { Files.deleteIfExists(path) }
            }
        }
    }
}

private fun directiveJson(
    operationId: String = TestOpId,
    planSha256: String = TestPlanSha,
    generation: Long = 1L,
    role: String = "api",
    targetVersion: String = TestVersion,
    action: String = "authorize_target",
    artifactDigest: String? = TestDigest,
    imageDigest: String? = null,
    allowedStates: List<String> = listOf("L0", "L1", "F"),
    roots: ExpectedRedisKeyRoots = TestCloudRoots,
): String {
    val digestFields = buildList {
        if (artifactDigest != null) add(""""artifactDigest":"$artifactDigest"""")
        if (imageDigest != null) add(""""imageDigest":"$imageDigest"""")
    }.joinToString(",")
    val envField = roots.envTerminalKeyPrefix?.let { ""","envTerminalKeyPrefix":"$it"""" }.orEmpty()
    val statesJson = allowedStates.joinToString(",") { "\"$it\"" }
    return """{"schemaVersion":1,"operationId":"$operationId","planSha256":"$planSha256","generation":$generation,"role":"$role","targetVersion":"$targetVersion","action":"$action"${if (digestFields.isNotEmpty()) ",$digestFields" else ""},"allowedStates":[$statesJson],"turnKeyPrefix":"${roots.turnKeyPrefix}","turnAdmissionKeyPrefix":"${roots.turnAdmissionKeyPrefix}"$envField,"commandAdmissionNamespace":"${roots.commandAdmissionNamespace}"}"""
}

private fun writeAnchor(
    path: Path,
    operationId: String = TestOpId,
    planSha256: String = TestPlanSha,
    generation: Long = 1L,
    role: String = "api",
    targetVersion: String = TestVersion,
    artifactDigest: String = TestDigest,
    roots: ExpectedRedisKeyRoots = TestCloudRoots,
) {
    val anchor = TargetReleaseBootstrapAnchor(
        operationId = operationId,
        planSha256 = planSha256,
        generation = generation,
        role = role,
        targetVersion = targetVersion,
        artifactDigest = artifactDigest,
        turnKeyPrefix = roots.turnKeyPrefix,
        turnAdmissionKeyPrefix = roots.turnAdmissionKeyPrefix,
        envTerminalKeyPrefix = roots.envTerminalKeyPrefix,
        commandAdmissionNamespace = roots.commandAdmissionNamespace,
    )
    Files.writeString(
        path,
        TestJson.encodeToString(TargetReleaseBootstrapAnchor.serializer(), anchor),
        StandardCharsets.UTF_8,
    )
}

val targetReleaseMigrationContractsTest by testSuite {
    test("certified first start consumes bootstrap anchor atomically and allows subsequent restart") {
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("directive"))
            val stateDir = Files.createDirectory(root.resolve("state"))
            val stateFile = stateDir.resolve("state.json")
            val anchorFile = stateDir.resolve("bootstrap.json")

            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 2L))
            writeAnchor(anchorFile, generation = 2L)

            val config = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateFile.toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigestHex,
                expectedMinGeneration = 2L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )

            val firstObserved = assertNotNull(
                TargetReleaseDirectiveCore.validatePrePool(config, role = "api", compiledVersion = TestVersion),
            )
            assertEquals(2L, firstObserved.generation)
            assertTrue(Files.exists(anchorFile, LinkOption.NOFOLLOW_LINKS), "validatePrePool must not consume anchor.")
            assertFalse(Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS), "validatePrePool must not write state.")

            val auth = TargetReleaseDirectiveCore.verifyPostLockAndPersist(
                config = config,
                role = "api",
                compiledVersion = TestVersion,
                phaseName = "L0",
                prePoolObservation = firstObserved,
            )
            assertEquals("L0", auth.phaseName)
            assertEquals(TestOpId, auth.operationId)
            assertEquals(2L, auth.generation)
            assertFalse(Files.exists(anchorFile, LinkOption.NOFOLLOW_LINKS), "Bootstrap anchor must be deleted on commit.")
            assertTrue(Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS), "Durable state must be persisted.")

            val restartObserved = assertNotNull(
                TargetReleaseDirectiveCore.validatePrePool(config, role = "api", compiledVersion = TestVersion),
            )
            assertEquals(firstObserved.directiveSha256, restartObserved.directiveSha256)
            val restartAuth = TargetReleaseDirectiveCore.verifyPostLockAndPersist(
                config = config,
                role = "api",
                compiledVersion = TestVersion,
                phaseName = "L1",
                prePoolObservation = restartObserved,
            )
            assertEquals("L1", restartAuth.phaseName)
            assertEquals(2L, restartAuth.generation)
        }
    }

    test("missing state without bootstrap anchor fails closed to distinguish state loss from first start") {
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("directive"))
            val stateDir = Files.createDirectory(root.resolve("state"))
            val stateFile = stateDir.resolve("state.json")
            val anchorFile = stateDir.resolve("bootstrap.json")
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 1L))

            val configWithMissingAnchor = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateFile.toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigest,
                expectedMinGeneration = 1L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(configWithMissingAnchor, role = "api", compiledVersion = TestVersion)
            }

            val configWithoutAnchorPath = configWithMissingAnchor.copy(bootstrapAnchorFile = null)
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(configWithoutAnchorPath, role = "api", compiledVersion = TestVersion)
            }
        }
    }

    test("residual bootstrap anchor alongside existing durable state fails closed") {
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("directive"))
            val stateDir = Files.createDirectory(root.resolve("state"))
            val stateFile = stateDir.resolve("state.json")
            val anchorFile = stateDir.resolve("bootstrap.json")
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 1L))
            writeAnchor(anchorFile, generation = 1L)

            val config = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateFile.toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigest,
                expectedMinGeneration = 1L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )
            TargetReleaseDirectiveCore.verifyPostLockAndPersist(config, role = "api", compiledVersion = TestVersion, phaseName = "L0")

            writeAnchor(anchorFile, generation = 1L)
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(config, role = "api", compiledVersion = TestVersion)
            }
        }
    }

    test("cross-order higher generation, lagging projection, and missing or mismatched digest fail closed") {
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("directive"))
            val stateDir = Files.createDirectory(root.resolve("state"))
            val stateFile = stateDir.resolve("state.json")
            val anchorFile = stateDir.resolve("bootstrap.json")
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 2L))
            writeAnchor(anchorFile, generation = 2L)

            val baseConfig = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateFile.toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigest,
                expectedMinGeneration = 2L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )
            TargetReleaseDirectiveCore.verifyPostLockAndPersist(baseConfig, role = "api", compiledVersion = TestVersion, phaseName = "L0")

            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(operationId = "foreign-op", generation = 99L))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(baseConfig, role = "api", compiledVersion = TestVersion)
            }
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(planSha256 = TestOtherPlanSha, generation = 99L))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(baseConfig, role = "api", compiledVersion = TestVersion)
            }

            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 1L))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(baseConfig, role = "api", compiledVersion = TestVersion)
            }
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 2L))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(baseConfig.copy(expectedMinGeneration = 3L), role = "api", compiledVersion = TestVersion)
            }

            assertFailsWith<IllegalArgumentException> {
                TargetReleaseDirectiveCore.validatePrePool(baseConfig.copy(expectedArtifactDigest = null), role = "api", compiledVersion = TestVersion)
            }
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 2L, artifactDigest = TestOtherDigest))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(baseConfig, role = "api", compiledVersion = TestVersion)
            }
        }
    }

    test("revocation persists durably, consumes anchor, and blocks restart unless explicitly superseded") {
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("directive"))
            val stateDir = Files.createDirectory(root.resolve("state"))
            val stateFile = stateDir.resolve("state.json")
            val anchorFile = stateDir.resolve("bootstrap.json")
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 3L, action = "revoke"))
            writeAnchor(anchorFile, generation = 1L)

            val config = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateFile.toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigest,
                expectedMinGeneration = 1L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(config, role = "api", compiledVersion = TestVersion)
            }
            assertTrue(Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS), "Revocation must persist durable state.")
            assertFalse(Files.exists(anchorFile, LinkOption.NOFOLLOW_LINKS), "Revocation must consume residual anchor.")

            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 3L, action = "authorize_target"))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(config, role = "api", compiledVersion = TestVersion)
            }
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 4L, action = "authorize_target"))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(config, role = "api", compiledVersion = TestVersion)
            }
            TargetReleaseDirectiveCore.validatePrePool(config.copy(expectedMinGeneration = 4L), role = "api", compiledVersion = TestVersion)
        }
    }

    test("supports Kubernetes ConfigMap ..data projection and rejects symlink escape or path aliasing") {
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("cm"))
            val tsDir = Files.createDirectory(directiveDir.resolve("..2027_01_02_00_00_00.123456"))
            Files.writeString(tsDir.resolve("directive.json"), directiveJson(generation = 1L))
            Files.createSymbolicLink(directiveDir.resolve("..data"), Path.of("..2027_01_02_00_00_00.123456"))
            Files.createSymbolicLink(directiveDir.resolve("directive.json"), Path.of("..data", "directive.json"))

            val stateDir = Files.createDirectory(root.resolve("state"))
            val stateFile = stateDir.resolve("state.json")
            val anchorFile = stateDir.resolve("bootstrap.json")
            writeAnchor(anchorFile, generation = 1L)

            val config = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateFile.toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigest,
                expectedMinGeneration = 1L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )
            val auth = TargetReleaseDirectiveCore.verifyPostLockAndPersist(config, role = "api", compiledVersion = TestVersion, phaseName = "L0")
            assertEquals(1L, auth.generation)

            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(
                    config.copy(stateFile = directiveDir.resolve("state.json").toString()),
                    role = "api",
                    compiledVersion = TestVersion,
                )
            }
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(
                    config.copy(bootstrapAnchorFile = stateFile.toString()),
                    role = "api",
                    compiledVersion = TestVersion,
                )
            }
            val outsideFile = root.resolve("outside.json")
            Files.writeString(outsideFile, directiveJson(generation = 1L))
            val escapeDir = Files.createDirectory(root.resolve("escape"))
            Files.createSymbolicLink(escapeDir.resolve("directive.json"), outsideFile)
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.validatePrePool(
                    config.copy(directiveDir = escapeDir.toString()),
                    role = "api",
                    compiledVersion = TestVersion,
                )
            }
        }
    }

    test("unconfigured projection allows F only and fails closed on L0/L1") {
        val unconfigured = TargetReleaseDirectiveConfig(directiveDir = null, stateFile = null)
        assertFalse(unconfigured.configured)
        val fAuth = TargetReleaseDirectiveCore.verifyPostLockAndPersist(
            config = unconfigured,
            role = "api",
            compiledVersion = TestVersion,
            phaseName = "F",
        )
        assertEquals("F", fAuth.phaseName)
        assertNull(fAuth.operationId)
        assertFailsWith<IllegalStateException> {
            TargetReleaseDirectiveCore.verifyPostLockAndPersist(unconfigured, role = "api", compiledVersion = TestVersion, phaseName = "L0")
        }
        assertFailsWith<IllegalStateException> {
            TargetReleaseDirectiveCore.verifyPostLockAndPersist(unconfigured, role = "admin", compiledVersion = TestVersion, phaseName = "L1")
        }
    }

    test("Redis key-root contract fixes v24:kodex:turn and enforces explicit order-verified stable roots for Cloud and Admin") {
        val validated = validateRedisKeyRootsContract(
            actual = TestCloudRoots,
            requireEnvTerminal = true,
            expectedOrderRoots = TestCloudRoots,
        )
        assertEquals(CanonicalTurnExecutionKeyPrefix, validated.turnKeyPrefix)

        assertFailsWith<IllegalArgumentException> {
            validateRedisKeyRootsContract(
                actual = TestCloudRoots.copy(turnKeyPrefix = "kodex:v7:turn"),
                requireEnvTerminal = true,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            validateRedisKeyRootsContract(
                actual = TestCloudRoots.copy(turnAdmissionKeyPrefix = "kodex:turn"),
                requireEnvTerminal = true,
                expectedOrderRoots = TestCloudRoots,
            )
        }

        // Cloud migration mode requires explicit matching stable roots.
        val (cloudActual, cloudExpected) = resolveRoleRedisKeyRoots(
            migrationModeConfigured = true,
            requireEnvTerminal = true,
            turnKeyPrefix = "v24:kodex:turn",
            turnAdmissionKeyPrefix = "kodex:v7:turn",
            envTerminalKeyPrefix = "kodex:v7:turn:env-terminal:v30",
            commandAdmissionNamespace = "prod",
            expectedTurnAdmissionKeyPrefix = "kodex:v7:turn",
            expectedEnvTerminalKeyPrefix = "kodex:v7:turn:env-terminal:v30",
            expectedCommandAdmissionNamespace = "prod",
        )
        assertEquals(cloudActual, cloudExpected)

        assertFailsWith<IllegalArgumentException> {
            resolveRoleRedisKeyRoots(
                migrationModeConfigured = true,
                requireEnvTerminal = true,
                turnKeyPrefix = "v24:kodex:turn",
                turnAdmissionKeyPrefix = null,
                envTerminalKeyPrefix = "kodex:v7:turn:env-terminal:v30",
                commandAdmissionNamespace = "prod",
                expectedTurnAdmissionKeyPrefix = "kodex:v7:turn",
                expectedEnvTerminalKeyPrefix = "kodex:v7:turn:env-terminal:v30",
                expectedCommandAdmissionNamespace = "prod",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            resolveRoleRedisKeyRoots(
                migrationModeConfigured = false,
                requireEnvTerminal = true,
                turnKeyPrefix = "kodex:v7:turn",
                turnAdmissionKeyPrefix = null,
                envTerminalKeyPrefix = null,
                commandAdmissionNamespace = null,
                expectedTurnAdmissionKeyPrefix = null,
                expectedEnvTerminalKeyPrefix = null,
                expectedCommandAdmissionNamespace = null,
            )
        }

        // Admin migration mode requires explicit admission & command namespace without env-terminal.
        val (adminActual, adminExpected) = resolveRoleRedisKeyRoots(
            migrationModeConfigured = true,
            requireEnvTerminal = false,
            turnKeyPrefix = "v24:kodex:turn",
            turnAdmissionKeyPrefix = "kodex:v7:turn",
            envTerminalKeyPrefix = null,
            commandAdmissionNamespace = "prod",
            expectedTurnAdmissionKeyPrefix = "kodex:v7:turn",
            expectedEnvTerminalKeyPrefix = null,
            expectedCommandAdmissionNamespace = "prod",
        )
        assertEquals(adminActual, adminExpected)
        assertNull(adminActual.envTerminalKeyPrefix)

        assertFailsWith<IllegalArgumentException> {
            resolveRoleRedisKeyRoots(
                migrationModeConfigured = true,
                requireEnvTerminal = false,
                turnKeyPrefix = "v24:kodex:turn",
                turnAdmissionKeyPrefix = "kodex:v7:turn",
                envTerminalKeyPrefix = null,
                commandAdmissionNamespace = "default",
                expectedTurnAdmissionKeyPrefix = "kodex:v7:turn",
                expectedEnvTerminalKeyPrefix = null,
                expectedCommandAdmissionNamespace = "prod",
            )
        }

        val (steadyAdmin, steadyExpected) = resolveRoleRedisKeyRoots(
            migrationModeConfigured = false,
            requireEnvTerminal = false,
            turnKeyPrefix = "v24:kodex:turn",
            turnAdmissionKeyPrefix = null,
            envTerminalKeyPrefix = null,
            commandAdmissionNamespace = null,
            expectedTurnAdmissionKeyPrefix = null,
            expectedEnvTerminalKeyPrefix = null,
            expectedCommandAdmissionNamespace = null,
        )
        assertEquals("v24:kodex:turn", steadyAdmin.turnKeyPrefix)
        assertNull(steadyExpected)

        // Directive with mismatched stable roots rejected by TargetReleaseDirectiveCore.
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("directive"))
            val stateDir = Files.createDirectory(root.resolve("state"))
            val anchorFile = stateDir.resolve("bootstrap.json")
            Files.writeString(
                directiveDir.resolve("directive.json"),
                directiveJson(roots = TestCloudRoots.copy(turnAdmissionKeyPrefix = "kodex:turn")),
            )
            writeAnchor(anchorFile, roots = TestCloudRoots)
            val config = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateDir.resolve("state.json").toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigest,
                expectedMinGeneration = 1L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )
            assertFailsWith<IllegalArgumentException> {
                TargetReleaseDirectiveCore.validatePrePool(config, role = "api", compiledVersion = TestVersion)
            }
        }
    }

    test("P1-08 post-lock rejects generation regression from pre-pool observation (disk 5, min 5, pre-pool 7 -> post-lock 6)") {
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("directive"))
            val stateDir = Files.createDirectory(root.resolve("state"))
            val stateFile = stateDir.resolve("state.json")
            val anchorFile = stateDir.resolve("bootstrap.json")

            // Seed persisted durable state at generation 5 via certified first start.
            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 5L))
            writeAnchor(anchorFile, generation = 5L)
            val seedConfig = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateFile.toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigest,
                expectedMinGeneration = 5L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )
            val seedObs = assertNotNull(TargetReleaseDirectiveCore.validatePrePool(seedConfig, role = "api", compiledVersion = TestVersion))
            TargetReleaseDirectiveCore.verifyPostLockAndPersist(seedConfig, role = "api", compiledVersion = TestVersion, phaseName = "L0", prePoolObservation = seedObs)

            // Restart with disk=5, min=5: pre-pool observes generation 7.
            val directiveFile = directiveDir.resolve("directive.json")
            Files.writeString(directiveFile, directiveJson(generation = 7L))
            val restartConfig = seedConfig.copy(bootstrapAnchorFile = null)
            val observed7 = assertNotNull(TargetReleaseDirectiveCore.validatePrePool(restartConfig, role = "api", compiledVersion = TestVersion))
            assertEquals(7L, observed7.generation)

            // Projection regresses to generation 6 before post-lock verification: MUST fail closed and preserve disk state at 5.
            Files.writeString(directiveFile, directiveJson(generation = 6L))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.verifyPostLockAndPersist(
                    config = restartConfig,
                    role = "api",
                    compiledVersion = TestVersion,
                    phaseName = "L0",
                    prePoolObservation = observed7,
                )
            }
            assertTrue(Files.readString(stateFile, StandardCharsets.UTF_8).contains(""""highestGeneration":5"""))

            // Monotonic advance to generation 8 succeeds and persists 8.
            Files.writeString(directiveFile, directiveJson(generation = 8L))
            val auth8 = TargetReleaseDirectiveCore.verifyPostLockAndPersist(
                config = restartConfig,
                role = "api",
                compiledVersion = TestVersion,
                phaseName = "L1",
                prePoolObservation = observed7,
            )
            assertEquals(8L, auth8.generation)
            assertTrue(Files.readString(stateFile, StandardCharsets.UTF_8).contains(""""highestGeneration":8"""))
        }
    }

    test("P1-08 post-lock rejects same-generation content conflict while keeping revoke priority") {
        withTempRoot { root ->
            val directiveDir = Files.createDirectory(root.resolve("directive"))
            val stateDir = Files.createDirectory(root.resolve("state"))
            val stateFile = stateDir.resolve("state.json")
            val anchorFile = stateDir.resolve("bootstrap.json")

            Files.writeString(directiveDir.resolve("directive.json"), directiveJson(generation = 5L))
            writeAnchor(anchorFile, generation = 5L)
            val seedConfig = TargetReleaseDirectiveConfig(
                directiveDir = directiveDir.toString(),
                stateFile = stateFile.toString(),
                expectedOperationId = TestOpId,
                expectedPlanSha256 = TestPlanSha,
                expectedArtifactDigest = TestDigest,
                expectedMinGeneration = 5L,
                bootstrapAnchorFile = anchorFile.toString(),
                expectedRedisRoots = TestCloudRoots,
            )
            val seedObs = assertNotNull(TargetReleaseDirectiveCore.validatePrePool(seedConfig, role = "api", compiledVersion = TestVersion))
            TargetReleaseDirectiveCore.verifyPostLockAndPersist(seedConfig, role = "api", compiledVersion = TestVersion, phaseName = "L0", prePoolObservation = seedObs)

            // Pre-pool observes generation 7 with allowedStates = ["L0", "L1", "F"].
            val directiveFile = directiveDir.resolve("directive.json")
            Files.writeString(directiveFile, directiveJson(generation = 7L, allowedStates = listOf("L0", "L1", "F")))
            val restartConfig = seedConfig.copy(bootstrapAnchorFile = null)
            val observed7 = assertNotNull(TargetReleaseDirectiveCore.validatePrePool(restartConfig, role = "api", compiledVersion = TestVersion))
            assertEquals(7L, observed7.generation)

            // Same generation 7 with mutated content (different allowedStates -> different SHA-256) MUST be rejected.
            Files.writeString(directiveFile, directiveJson(generation = 7L, allowedStates = listOf("L0", "L1")))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.verifyPostLockAndPersist(
                    config = restartConfig,
                    role = "api",
                    compiledVersion = TestVersion,
                    phaseName = "L0",
                    prePoolObservation = observed7,
                )
            }
            assertTrue(Files.readString(stateFile, StandardCharsets.UTF_8).contains(""""highestGeneration":5"""))

            // Same-generation revoke still takes priority, persists revocation at gen 7, and refuses startup.
            Files.writeString(directiveFile, directiveJson(generation = 7L, action = "revoke"))
            assertFailsWith<IllegalStateException> {
                TargetReleaseDirectiveCore.verifyPostLockAndPersist(
                    config = restartConfig,
                    role = "api",
                    compiledVersion = TestVersion,
                    phaseName = "L0",
                    prePoolObservation = observed7,
                )
            }
            val persistedAfterRevoke = Files.readString(stateFile, StandardCharsets.UTF_8)
            assertTrue(persistedAfterRevoke.contains(""""highestGeneration":7"""))
            assertTrue(persistedAfterRevoke.contains(""""revoked":true"""))
        }
    }

    test("canonical command admission root stays aligned with live RedisIpAttemptLimiter root") {
        assertEquals("kodex:frontend-command-admission:v1", CanonicalCommandAdmissionRedisRoot)
    }
}
