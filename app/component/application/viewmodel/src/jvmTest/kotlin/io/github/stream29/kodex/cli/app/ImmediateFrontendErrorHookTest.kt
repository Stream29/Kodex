package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.test.InMemorySettingsPersistence
import io.github.stream29.kodex.app.test.deleteTestDirectory
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem as Fs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val immediateFrontendErrorHookTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("the first warning is admitted before render can emit it") {
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            val root = Path(SystemTemporaryDirectory, "kodex-immediate-hook-${Random.nextLong()}")
            val launch = Path(root, "frontend-launch")
            try {
                Fs.createDirectories(launch)
                val persistence = InMemorySettingsPersistence()
                val settings = UnifiedSettingsStore.open(persistence, defaultBackendSettings())
                val before = settings.current.frontend
                val hook = NotificationHook(
                    "capture-immediate",
                    setOf(NotificationHookType.StopUnhandledError),
                    "cat > immediate-hook.json",
                    "test-daemon",
                )
                assertTrue(settings.compareAndSetFrontend(before, before.copy(hooks = listOf(hook))))
                val captured = CompletableDeferred<Pair<NotificationHook, String>>()
                withKodexApplication(
                    root, launch,
                    createClient = { applicationClient() }, createLoginClient = { ApplicationLoginClient },
                    settingsPersistence = persistence,
                    onNotificationHook = { recordedHook, payloadJson -> captured.complete(recordedHook to payloadJson) },
                ) { app ->
                    app.reportUnhandledError(IOException("first-warning"))
                    val (recordedHook, payloadJson) = withTimeout(10.seconds) { captured.await() }
                    assertEquals(hook, recordedHook)
                    val payload = Json.parseToJsonElement(payloadJson).jsonObject
                    assertEquals("unhandled_error", payload.getValue("type").jsonPrimitive.content)
                    assertEquals("first-warning", payload.getValue("message").jsonPrimitive.content)
                }
            } finally { withContext(NonCancellable) { deleteTestDirectory(root) } }
        }
    }
}
