@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.sse.SSECapability
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import platform.posix.stat
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val cloudRpcHttpClientEngineTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("linuxX64PlatformHttpClientUsesKodexCurlWithSseAndTimeoutSupport") {
        val client = createPlatformHttpClient()
        try {
            assertEquals("KodexCurlClientEngine", client.engine::class.simpleName)
            assertTrue(HttpTimeoutCapability in client.engine.supportedCapabilities)
            assertTrue(SSECapability in client.engine.supportedCapabilities)
        } finally {
            client.close()
        }
    }

    test("clientYmlAndDaemonYmlAreWrittenWithStrict0600OwnerOnlyPosixPermissions") {
        val sandbox = Path(SystemTemporaryDirectory, "kodex-posix-mode-${Random.nextLong().toULong()}")
        val clientYml = Path(sandbox, "client.yml")
        val daemonYml = Path(sandbox, "daemon.yml")
        val fs = SystemCoroutineFileSystem
        fun posixMode(path: Path): UInt = memScoped {
            val st = alloc<stat>()
            assertEquals(0, stat(path.toString(), st.ptr))
            st.st_mode and 0x1ffu // 0777 octal
        }
        try {
            ClientConfigStore.save(clientYml, "https://kodex.example.com", "client-secret-token", fs)
            ClientAgentConfigStore.save(
                daemonYml,
                ClientAgentConfig(
                    backendUrl = "https://kodex.example.com",
                    token = "daemon-secret-token",
                    environmentId = EnvironmentId("env-linux"),
                    displayName = "Linux Host",
                ),
            )
            assertEquals(0x180u, posixMode(clientYml), "Expected 0600 permissions on client.yml")
            assertEquals(0x180u, posixMode(daemonYml), "Expected 0600 permissions on daemon.yml")
        } finally {
            suspend fun deleteTree(path: Path) {
                val meta = fs.metadataOrNull(path) ?: return
                if (meta.isDirectory) fs.list(path).forEach { deleteTree(it) }
                fs.delete(path, mustExist = false)
            }
            deleteTree(sandbox)
        }
    }
}
