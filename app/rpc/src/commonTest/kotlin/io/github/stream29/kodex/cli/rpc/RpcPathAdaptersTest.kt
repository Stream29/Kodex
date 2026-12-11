@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.ContextPathComparison
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerEffect
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.ContextPathQuery
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

val rpcPathAdaptersTest by testSuite {
    test("POSIX Windows UNC strings and server display metadata survive both directory calls") {
        val fixtures = listOf(
            "/fixture/资料 with spaces", "C:\\work\\资料 with spaces", "C:/work/mixed/slashes",
            "\\\\server\\share\\资料 with spaces", "C:\\", "/",
        )
        for (spelling in fixtures) {
            val requests = mutableListOf<DirectoryQuery>()
            val child = "$spelling-entry-token"
            val parent = "$spelling-parent-token"
            val rpc = pathTestGlobal { method, body ->
                requests += body as DirectoryQuery
                when (method) {
                    "validateDirectory" -> DirectoryValidationResult.Directory(spelling)
                    "listDirectories" -> DirectoryListResult.Directories(
                        spelling, parent, listOf(BackendChildDirectory(child, "backend DISPLAY 名称")),
                    )
                    else -> error("Unexpected call")
                }
            }
            val browser = RpcDirectoryPickerBrowser(rpc, "C:\\captured-daemon-cwd", "fixture-win")
            val validated = assertIs<DirectoryValidationResult.Directory>(browser.validate(spelling))
            assertEquals(spelling, validated.path)
            val listing = assertIs<DirectoryListResult.Directories>(browser.load(spelling))
            assertEquals(spelling, listing.directory)
            assertEquals(parent, listing.parentDirectory)
            assertEquals(listOf(BackendChildDirectory(child, "backend DISPLAY 名称")), listing.children)
            assertEquals(List(2) { DirectoryQuery(spelling, "C:\\captured-daemon-cwd", "fixture-win") }, requests)
        }
    }

    test("the directory browser passes the daemon base and round-trips cross-OS paths") {
        val requests = mutableListOf<DirectoryQuery>()
        val crossOsFixtures = listOf(
            "C:/",
            "C:/Users/Alice/",
            "C:\\Users\\Alice\\projects",
            "/Users/alice/trailing/",
            "/Users/alice/projects",
            "\\\\server\\share\\folder\\",
            "//server/share/folder",
        )
        val rpc = pathTestGlobal { method, body ->
            val query = body as DirectoryQuery
            requests += query
            when (method) {
                "listDirectories" -> DirectoryListResult.Directories(
                    directory = query.path,
                    parentDirectory = "C:/",
                    children = crossOsFixtures.mapIndexed { idx, path -> BackendChildDirectory(path, "dir-$idx") },
                )
                "validateDirectory" -> DirectoryValidationResult.Directory(query.path)
                else -> error("Unexpected call")
            }
        }
        runTest {
            val browser = RpcDirectoryPickerBrowser(
                rpc = rpc,
                launchBaseDirectory = "C:\\Users\\Alice",
                environmentId = "remote-win",
            )
            val loaded = assertIs<DirectoryListResult.Directories>(browser.load("~"))
            assertEquals(DirectoryQuery("~", "C:\\Users\\Alice", "remote-win"), requests.single())
            assertEquals(crossOsFixtures.size, loaded.children.size)

            // Every cross-OS child spelling round-trips verbatim without host Path normalization!
            for ((index, child) in loaded.children.withIndex()) {
                val expectedRemoteSpelling = crossOsFixtures[index]
                requests.clear()
                val validated = assertIs<DirectoryValidationResult.Directory>(browser.validate(child.path))
                assertEquals(DirectoryQuery(expectedRemoteSpelling, "C:\\Users\\Alice", "remote-win"), requests.single())
                assertEquals(expectedRemoteSpelling, validated.path)
            }
        }
    }

    test("listing order and parent are not recomputed by the frontend OS") {
        val rpc = pathTestGlobal { _, _ ->
            DirectoryListResult.Directories(
                "opaque-directory", "backend-parent-token",
                listOf(BackendChildDirectory("z-token", "A"), BackendChildDirectory("a-token", "Z")),
            )
        }
        val listing = assertIs<DirectoryListResult.Directories>(
            RpcDirectoryPickerBrowser(rpc, "captured-base").load("opaque-request"),
        )
        assertEquals(listOf("z-token", "a-token"), listing.children.map { it.path })
        assertEquals("backend-parent-token", listing.parentDirectory)
    }

    test("opaque string paths preserve trailing separators and UNC roots verbatim") {
        for (spelling in listOf("C:/", "/fixture/trailing/", "//server/share/repo", "\\\\server\\share\\folder\\")) {
            val rpc = pathTestGlobal { method, _ ->
                if (method == "validateDirectory") DirectoryValidationResult.Directory(spelling)
                else DirectoryListResult.Directories("/fixture", null, listOf(BackendChildDirectory(spelling, "root")))
            }
            val browser = RpcDirectoryPickerBrowser(rpc, "/launch")
            assertEquals(spelling, assertIs<DirectoryValidationResult.Directory>(browser.validate("/request")).path)
            val listing = assertIs<DirectoryListResult.Directories>(browser.load("/request"))
            assertEquals(listOf(spelling), listing.children.map { it.path })
        }
    }

    test("all typed directory failures pass through without extra calls") {
        for (reason in DirectoryQueryFailure.entries) {
            val calls = mutableListOf<String>()
            val rpc = pathTestGlobal { method, _ ->
                calls += method
                if (method == "validateDirectory") DirectoryValidationResult.Failure(reason, "parent-token")
                else DirectoryListResult.Failure(reason, "parent-token")
            }
            val browser = RpcDirectoryPickerBrowser(rpc, "/captured")
            val validation = assertIs<DirectoryValidationResult.Failure>(browser.validate("requested"))
            val listing = assertIs<DirectoryListResult.Failure>(browser.load("requested"))
            assertEquals(listOf("validateDirectory", "listDirectories"), calls)
            assertEquals("parent-token", validation.parentDirectory)
            assertEquals("parent-token", listing.parentDirectory)
            assertEquals(reason, validation.reason)
            assertEquals(reason, listing.reason)
        }
    }

    test("directory and Context cancellation transport failures and Errors are not swallowed") {
        for (failure in listOf(CancellationException("cancelled"), IOException("transport"), AssertionError("bug"))) {
            val rpc = pathTestGlobal { _, _ -> throw failure }
            val browser = RpcDirectoryPickerBrowser(rpc, "/captured")
            val policy = RpcContextSourcePathPolicy(rpc, "/captured")
            for ((context, operation) in listOf<Pair<String?, suspend () -> Any>>(
                "Could not validate directory '/requested'" to { browser.validate("/requested") },
                "Could not list directory '/requested'" to { browser.load("/requested") },
                null to { policy.evaluate("~", emptyList()) },
            )) {
                val actual = when (failure) {
                    is CancellationException -> assertFailsWith<CancellationException> { operation() }
                    is IOException -> if (context == null) {
                        assertFailsWith<IOException> { operation() }
                    } else {
                        val wrapped = assertFailsWith<IllegalStateException> { operation() }
                        assertTrue(wrapped.message.orEmpty().startsWith(context))
                        assertTrue("launch directory: '/captured'" in wrapped.message.orEmpty())
                        assertTrue("IOException: transport" in wrapped.message.orEmpty())
                        wrapped.cause
                    }
                    else -> assertFailsWith<AssertionError> { operation() }
                }
                assertSame(failure, actual)
            }
        }
    }

    test("Context forwards frozen spelling and original ordering without local normalization or merging") {
        runTest {
            val originals = mutableListOf("~\\kept", "C:relative", "\\\\host\\share\\资料", "/has\$dollar", "")
            val snapshot = originals.toList()
            val entered = CompletableDeferred<ContextPathQuery>()
            val reply = CompletableDeferred<ContextPathEvaluation>()
            val rpc = pathTestGlobal { method, body ->
                assertEquals("evaluateContextPaths", method)
                entered.complete(body as ContextPathQuery)
                reply.await()
            }
            val policy = RpcContextSourcePathPolicy(rpc, "C:\\launch")
            val pending = async { policy.evaluate("  ~/original spelling  ", originals) }
            val query = entered.await()
            originals.clear()
            assertEquals(snapshot, query.originalPaths)
            assertEquals("  ~/original spelling  ", query.candidate)
            assertEquals("C:\\launch", query.launchBaseDirectory)
            val evaluation = ContextPathEvaluation.Evaluated(
                ContextPathComparison("/backend-key", false),
                snapshot.map { ContextPathComparison(null, false) },
            )
            reply.complete(evaluation)
            assertSame(evaluation, pending.await())
        }
    }

    test("same shared picker confirms while list waits and ignores older list and confirmation replies") {
        runTest {
            val listA = CompletableDeferred<DirectoryListResult>()
            val listB = CompletableDeferred<DirectoryListResult>()
            val validateA = CompletableDeferred<DirectoryValidationResult>()
            val validateB = CompletableDeferred<DirectoryValidationResult>()
            val calls = mutableListOf<String>()
            val rpc = pathTestGlobal { method, body ->
                val query = body as DirectoryQuery
                calls += "$method:${query.path}"
                when (method to query.path) {
                    "listDirectories" to "/a" -> listA.await()
                    "listDirectories" to "/b" -> listB.await()
                    "validateDirectory" to "/a" -> validateA.await()
                    "validateDirectory" to "/b" -> validateB.await()
                    else -> error("Unexpected query")
                }
            }
            val browser = RpcDirectoryPickerBrowser(rpc, "/captured-launch")
            val picker = createDirectoryPickerViewModel("/a", object : DirectoryPickerDependencies {
                override val browser = browser
            }, this)
            val effects = mutableListOf<DirectoryPickerEffect>()
            val collecting = launch { picker.effects.toList(effects) }
            try {
                runCurrent()
                picker.confirm()
                runCurrent()
                assertTrue("validateDirectory:/a" in calls)
                assertFalse(listA.isCompleted)
                picker.navigateTo("/b")
                runCurrent()
                listB.complete(DirectoryListResult.Directories("/b", "/server-parent", emptyList()))
                runCurrent()
                listA.complete(DirectoryListResult.Directories("/a", null, emptyList()))
                validateA.complete(DirectoryValidationResult.Directory("/obsolete-a"))
                runCurrent()
                assertEquals("/b", assertIs<DirectoryPickerLoadState.Ready>(
                    picker.state.value.loadState,
                ).directory)
                assertTrue(effects.isEmpty())
                picker.confirm()
                runCurrent()
                validateB.complete(DirectoryValidationResult.Directory("/confirmed-b"))
                runCurrent()
                assertEquals<List<DirectoryPickerEffect>>(
                    listOf(DirectoryPickerEffect.DirectorySelected("/confirmed-b")), effects,
                )
            } finally {
                picker.close()
                collecting.cancel()
            }
        }
    }

    test("picker close cancels its RPC wait and cannot produce a stale selection without a live owner") {
        runTest {
            val pending = CompletableDeferred<DirectoryValidationResult>()
            val validationEnded = CompletableDeferred<Unit>()
            val rpc = pathTestGlobal { method, _ ->
                if (method == "listDirectories") {
                    DirectoryListResult.Failure(DirectoryQueryFailure.FileSystem)
                } else try {
                    pending.await()
                } finally {
                    validationEnded.complete(Unit)
                }
            }
            val browser = RpcDirectoryPickerBrowser(rpc, "/captured")
            val picker = createDirectoryPickerViewModel("/a", object : DirectoryPickerDependencies {
                override val browser = browser
            }, this)
            val effects = mutableListOf<DirectoryPickerEffect>()
            val collecting = launch { picker.effects.toList(effects) }
            runCurrent()
            picker.confirm()
            runCurrent()
            picker.close()
            runCurrent()
            assertTrue(validationEnded.isCompleted)
            pending.complete(DirectoryValidationResult.Directory("/too-late"))
            picker.confirm()
            runCurrent()
            assertTrue(effects.isEmpty())
            collecting.cancel()
        }
    }

    test("failed child listing still permits independent Select and listing itself never selects") {
        runTest {
            val calls = mutableListOf<String>()
            val rpc = pathTestGlobal { method, _ ->
                calls += method
                when (method) {
                    "listDirectories" -> DirectoryListResult.Failure(DirectoryQueryFailure.FileSystem)
                    "validateDirectory" -> DirectoryValidationResult.Directory("/confirmed")
                    else -> error("Path adapters must not call mutations or resolve a Current Session")
                }
            }
            val browser = RpcDirectoryPickerBrowser(rpc, "/captured")
            val picker = createDirectoryPickerViewModel("/requested", object : DirectoryPickerDependencies {
                override val browser = browser
            }, this)
            val effects = mutableListOf<DirectoryPickerEffect>()
            val collecting = launch { picker.effects.toList(effects) }
            try {
                runCurrent()
                assertIs<DirectoryPickerLoadState.Failed>(picker.state.value.loadState)
                assertTrue(effects.isEmpty())
                picker.confirm()
                runCurrent()
                assertEquals(listOf("listDirectories", "validateDirectory"), calls)
                assertEquals<List<DirectoryPickerEffect>>(
                    listOf(DirectoryPickerEffect.DirectorySelected("/confirmed")), effects,
                )
            } finally {
                picker.close()
                collecting.cancel()
            }
        }
    }
}

private fun pathTestGlobal(handler: suspend (method: String, body: Any?) -> Any?): GlobalBusiness {
    val client = object : BusinessHttpClient {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, B, R> unary(
            route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
        ): R = handler(route.businessMethod, body) as R

        override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> =
            error("Unexpected streaming call")

        override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
            error("Unexpected output request")
    }
    val unusedOAuth = object : OAuthAttemptBusiness {
        override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted = error("Unused")
        override suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState = error("Unused")
        override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
        override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) = Unit
        override suspend fun cancelOAuthAttempt(ref: AttemptRef) = Unit
    }
    return httpGlobalBusiness(client, unusedOAuth)
}
