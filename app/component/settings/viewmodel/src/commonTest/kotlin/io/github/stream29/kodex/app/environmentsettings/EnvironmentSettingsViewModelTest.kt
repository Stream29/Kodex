package io.github.stream29.kodex.app.environmentsettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val environmentSettingsViewModelTest by testSuite {
    test("Only detected shells are candidates and a derived default falls back to the first detected shell") {
        withShells(catalog.copy(defaultShell = "dev")) { vm, details ->
            vm.addShell(details.token)
            val editor = assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog)
            assertEquals(listOf("bash", "zsh"), editor.catalog.baseShellNames)
            assertEquals("bash", editor.draft.base)
        }
        withShells(catalog.copy(shells = listOf(derived))) { vm, details ->
            vm.addShell(details.token)
            assertEquals(details, vm.state.value.dialog)
        }
    }

    test("Creation selects the host default and rejects missing fields and non-direct bases before saving") {
        withShells { vm, details ->
            vm.addShell(details.token)
            val editor = assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog)
            assertEquals("zsh", editor.draft.base)
            val valid = editor.draft.copy(name = "work", script = "eval \"\$KODEX_CMD\"")
            for (invalid in listOf(
                valid.copy(name = " "),
                valid.copy(base = ""),
                valid.copy(script = "\n  "),
                valid.copy(base = "dev"),
                valid.copy(base = "missing"),
            )) {
                vm.updateShellDraft(editor.token) { invalid }
                vm.saveShell(editor.token)
                assertNotNull(assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog).error)
                assertTrue(upserts.isEmpty())
            }
            vm.updateShellDraft(editor.token) { valid }
            vm.saveShell(editor.token)
            assertEquals(
                UpsertEnvironmentShellRequest(envId, "work", "zsh", valid.script, "", UpsertEnvironmentShellMode.CreateOnly),
                upserts.single(),
            )
        }
    }

    test("Editing restores the derived shell and preserves its identity and exact multiline script on update") {
        withShells { vm, details ->
            vm.editShell(details.token, "bash")
            assertEquals(details, vm.state.value.dialog)
            vm.editShell(details.token, "dev")
            val editor = assertIs<EnvironmentSettingsDialog.EditingShell>(vm.state.value.dialog)
            assertEquals(EnvironmentShellDraft("dev", "bash", "eval \"\$KODEX_CMD\"", "Development"), editor.draft)
            val script = "set -e\n  eval \"\$KODEX_CMD\"\n"
            vm.updateShellDraft(editor.token) {
                it.copy(name = "renamed", base = "zsh", script = script, description = "Updated")
            }
            vm.saveShell(editor.token)
            assertEquals(
                UpsertEnvironmentShellRequest(envId, "dev", "zsh", script, "Updated", UpsertEnvironmentShellMode.UpdateOnly),
                upserts.single(),
            )
            assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
        }
    }

    test("Only derived shells can be deleted and details shows the catalog returned by deletion") {
        withShells { vm, details ->
            vm.requestDeleteShell(details.token, "bash")
            assertEquals(details, vm.state.value.dialog)
            vm.requestDeleteShell(details.token, "dev")
            val confirmation = assertIs<EnvironmentSettingsDialog.DeletingShell>(vm.state.value.dialog)
            vm.confirmDeleteShell(confirmation.token)
            assertEquals(DeleteEnvironmentShellRequest(envId, "dev"), deletes.single())
            val updated = assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog)
            assertEquals(catalog.copy(shells = catalog.shells - derived), updated.shellCatalog)
        }
    }
}

private val envId = EnvironmentId("host")
private val derived = EnvironmentShellDescriptor(
    "dev", EnvironmentShellSpec.Derived("bash", "eval \"\$KODEX_CMD\""), description = "Development",
)
private val catalog = EnvironmentShellCatalog(
    environmentId = envId,
    osPlatform = OsPlatform.Linux,
    defaultShell = "zsh",
    shells = listOf(
        derived,
        EnvironmentShellDescriptor("bash", EnvironmentShellSpec.Direct(ShellKind.Bash, "/bin/bash")),
        EnvironmentShellDescriptor("zsh", EnvironmentShellSpec.Direct(ShellKind.Zsh, "/bin/zsh"), isDefault = true),
    ),
)

private fun withShells(
    initial: EnvironmentShellCatalog = catalog,
    block: ShellDependencies.(EnvironmentSettingsViewModel, EnvironmentSettingsDialog.Details) -> Unit,
) {
    val dependencies = ShellDependencies(initial)
    val scope = CoroutineScope(Dispatchers.Unconfined)
    try {
        createEnvironmentSettingsViewModel(dependencies, scope).use { vm ->
            vm.details(envId)
            dependencies.block(vm, assertIs<EnvironmentSettingsDialog.Details>(vm.state.value.dialog))
        }
    } finally {
        scope.cancel()
    }
}

private class ShellDependencies(private val initial: EnvironmentShellCatalog) : EnvironmentSettingsDependencies {
    override val environments = MutableStateFlow(
        listOf(EnvironmentDescriptor(envId, "Host", OsPlatform.Linux, "host", EnvironmentStatus.Online)),
    )
    val upserts = mutableListOf<UpsertEnvironmentShellRequest>()
    val deletes = mutableListOf<DeleteEnvironmentShellRequest>()

    override suspend fun listShells(environmentId: EnvironmentId) = initial

    override suspend fun upsertShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog {
        upserts += request
        return initial
    }

    override suspend fun deleteShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog {
        deletes += request
        return initial.copy(shells = initial.shells.filterNot { it.name == request.name })
    }

    override suspend fun revoke(environmentId: EnvironmentId): Boolean = error("Unexpected revoke")
    override suspend fun rename(environmentId: EnvironmentId, displayName: String): Nothing = error("Unexpected rename")
    override suspend fun createConnectCommand(displayName: String?, foreground: Boolean): Nothing = error("Unexpected connect")
}
