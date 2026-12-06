@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.sessioncatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val sessionGroupFeedTest by testSuite {
    test("mount reads only current and default expanded groups, and local choices survive unmount") {
        runTest {
            val reads = GroupReads()
            val feed = SessionGroupFeed(reads)
            val oldKey = localKey("/old")
            val recentKey = localKey("/recent")
            val previousKey = localKey("/previous")
            val focused = MutableStateFlow<SessionGroupFocus?>(SessionGroupFocus("/old", AgentId(42)))
            assertEquals(0, reads.summaryCalls)
            val mount = launch { feed.observe(focused) { throw it } }
            runCurrent()
            assertEquals(1, reads.summaryCalls)
            assertEquals(listOf("/recent", "/previous", "/old", null), feed.state.value.groups!!.map { it.cwd })
            assertEquals(setOf(recentKey, previousKey, oldKey), reads.activeGroups)
            assertTrue(reads.pageCalls.all { !it.archived && it.limit == 5 })

            feed.toggleArchived(oldKey)
            feed.toggleLimit(oldKey)
            feed.toggleGroup(recentKey, focused.value)
            runCurrent()
            assertEquals(setOf(previousKey, oldKey), reads.activeGroups)
            assertEquals(GroupCall(oldKey, true, null), reads.pageCalls.last())
            assertEquals(1, reads.groupStarts.getValue(oldKey))
            val count = reads.pageCalls.size
            reads.emit(recentKey)
            runCurrent()
            assertEquals(count, reads.pageCalls.size)

            mount.cancelAndJoin()
            assertTrue(reads.activeGroups.isEmpty())
            assertEquals(0, reads.activeSummary)
            val remount = launch { feed.observe(focused) { throw it } }
            runCurrent()
            assertEquals(setOf(previousKey, oldKey), reads.activeGroups)
            assertEquals(GroupCall(oldKey, true, null), reads.pageCalls.last { it.key == oldKey })
            remount.cancelAndJoin()
        }
    }

    test("restarting observation retains loaded summaries and pages until fresh reads complete") {
        runTest {
            val reads = GroupReads()
            val feed = SessionGroupFeed(reads)
            val recentKey = localKey("/recent")
            val previousKey = localKey("/previous")
            val focus = MutableStateFlow<SessionGroupFocus?>(null)
            val mount = launch { feed.observe(focus) { throw it } }
            runCurrent()
            val oldGroups = assertNotNull(feed.state.value.groups)
            val oldPages = feed.state.value.pages
            assertEquals(setOf(recentKey, previousKey), oldPages.keys)

            mount.cancelAndJoin()
            assertEquals(oldGroups, feed.state.value.groups)
            assertEquals(oldPages, feed.state.value.pages)

            val summaryGate = CompletableDeferred<Unit>()
            val pageGate = CompletableDeferred<Unit>()
            reads.summaryGate = summaryGate
            oldPages.keys.forEach { reads.gates[it] = pageGate }
            reads.emit(recentKey)
            val remount = launch { feed.observe(focus) { throw it } }
            runCurrent()
            assertEquals(2, reads.summaryCalls)
            assertEquals(2, reads.pageCalls.count { it.key == recentKey })
            assertEquals(oldGroups, feed.state.value.groups)
            assertEquals(oldPages, feed.state.value.pages)

            summaryGate.complete(Unit)
            runCurrent()
            assertEquals(oldPages, feed.state.value.pages)

            pageGate.complete(Unit)
            runCurrent()
            assertEquals("revision 1", feed.state.value.pages.getValue(recentKey).entries.single().name)
            remount.cancelAndJoin()
        }
    }

    test("group invalidation refreshes only its page, retaining a snapshot during read and conflating bursts") {
        runTest {
            val reads = GroupReads()
            val feed = SessionGroupFeed(reads)
            val recentKey = localKey("/recent")
            val previousKey = localKey("/previous")
            val mount = launch { feed.observe(MutableStateFlow(null)) { throw it } }
            runCurrent()
            val oldPage = feed.state.value.pages.getValue(recentKey)
            val blocked = CompletableDeferred<Unit>()
            reads.gates[recentKey] = blocked
            reads.emit(recentKey)
            runCurrent()
            assertEquals(oldPage, feed.state.value.pages[recentKey])
            repeat(4) { reads.emit(recentKey); runCurrent() }
            blocked.complete(Unit)
            runCurrent()
            assertEquals(3, reads.pageCalls.count { it.key == recentKey })
            assertEquals(1, reads.pageCalls.count { it.key == previousKey })
            assertEquals(1, reads.summaryCalls)
            assertEquals("revision 5", feed.state.value.pages.getValue(recentKey).entries.single().name)

            reads.summaryNonce.value++
            runCurrent()
            assertEquals(2, reads.summaryCalls)
            assertEquals(4, reads.pageCalls.size)
            feed.refresh()
            runCurrent()
            assertEquals(3, reads.summaryCalls)
            assertEquals(6, reads.pageCalls.size)
            mount.cancelAndJoin()
        }
    }

    test("no current Agent and an Agent tracking the unset cwd have different subscriptions") {
        runTest {
            val reads = GroupReads()
            val feed = SessionGroupFeed(reads)
            val unsetKey = localKey(null)
            val focus = MutableStateFlow<SessionGroupFocus?>(null)
            val mount = launch { feed.observe(focus) { throw it } }
            runCurrent()
            assertTrue(unsetKey !in reads.activeGroups)
            focus.value = SessionGroupFocus(null, AgentId(4))
            runCurrent()
            assertTrue(unsetKey in reads.activeGroups)
            focus.value = null
            runCurrent()
            assertTrue(unsetKey !in reads.activeGroups)

            focus.value = SessionGroupFocus(null, AgentId(4))
            runCurrent()
            mount.cancelAndJoin()
            assertTrue(unsetKey in feed.state.value.pages)
            focus.value = null
            val remount = launch { feed.observe(focus) { throw it } }
            runCurrent()
            assertTrue(unsetKey !in feed.state.value.pages)
            remount.cancelAndJoin()
        }
    }

    test("archive-only groups are hidden without page reads and reappear on restore") {
        runTest {
            val reads = GroupReads()
            val recentKey = localKey("/recent")
            val previousKey = localKey("/previous")
            val oldKey = localKey("/old")
            reads.archiveOnly += recentKey
            val feed = SessionGroupFeed(reads)
            // Even a focused group must not be subscribed while hidden.
            val focus = MutableStateFlow<SessionGroupFocus?>(SessionGroupFocus("/recent", AgentId(42)))
            val mount = launch { feed.observe(focus) { throw it } }
            runCurrent()
            assertEquals(listOf("/previous", "/old", null), feed.state.value.visibleGroups!!.map { it.cwd })
            assertEquals(setOf(previousKey, oldKey), reads.activeGroups)
            assertTrue(reads.pageCalls.none { it.key == recentKey })

            feed.toggleArchivedDirectories()
            runCurrent()
            assertEquals(GroupCall(recentKey, true, 5), reads.pageCalls.last { it.key == recentKey })
            assertTrue(feed.state.value.visibleEntries(recentKey).single().archived)
            feed.toggleArchivedDirectories()
            runCurrent()
            assertTrue(recentKey !in reads.activeGroups)
            assertTrue(feed.state.value.visibleEntries(recentKey).isEmpty())

            reads.archiveOnly -= recentKey
            reads.summaryNonce.value++
            runCurrent()
            assertEquals("/recent", feed.state.value.visibleGroups!!.first().cwd)
            assertEquals(GroupCall(recentKey, false, 5), reads.pageCalls.last { it.key == recentKey })

            reads.archiveOnly += recentKey
            reads.summaryNonce.value++
            runCurrent()
            assertTrue(recentKey !in reads.activeGroups)
            assertTrue(feed.state.value.visibleGroups!!.none { it.cwd == "/recent" })
            mount.cancelAndJoin()
        }
    }

    test("identical cwd on env-a and env-b keep separate subscriptions, pages, expansion, focus, and archive filters") {
        runTest {
            val envA = SessionGroupKey(environmentId = "env-a", cwd = "/tmp/shared")
            val envB = SessionGroupKey(environmentId = "env-b", cwd = "/tmp/shared")
            val localTop = SessionGroupKey(environmentId = "local", cwd = "/top")
            val localSecond = SessionGroupKey(environmentId = "local", cwd = "/second")
            val reads = GroupReads(listOf(envB, envA, localSecond, localTop))
            val feed = SessionGroupFeed(reads)
            val focus = MutableStateFlow<SessionGroupFocus?>(
                SessionGroupFocus(cwd = "/tmp/shared", agentId = AgentId(77), environmentId = "env-b"),
            )
            val mount = launch { feed.observe(focus) { throw it } }
            runCurrent()

            // Top 2 visible groups are localTop and localSecond; envB is expanded only because focus matches env-b!
            assertEquals(setOf(localTop, localSecond, envB), reads.activeGroups)
            assertFalse(envA in reads.activeGroups)
            assertTrue(feed.state.value.isExpanded(envB, focus.value))
            assertFalse(feed.state.value.isExpanded(envA, focus.value))

            // Expand envA manually; toggle archived and limit only on envA; envB remains untouched.
            feed.toggleGroup(envA, focus.value)
            feed.toggleArchived(envA)
            feed.toggleLimit(envA)
            runCurrent()
            assertEquals(setOf(localTop, localSecond, envB, envA), reads.activeGroups)
            assertEquals(GroupCall(envA, true, null), reads.pageCalls.last { it.key == envA })
            assertEquals(GroupCall(envB, false, 5), reads.pageCalls.last { it.key == envB })

            // Invalidating envA refreshes only envA's page, not envB's page.
            val envBCallsBefore = reads.pageCalls.count { it.key == envB }
            reads.emit(envA)
            runCurrent()
            assertEquals(envBCallsBefore, reads.pageCalls.count { it.key == envB })
            assertEquals("revision 1", feed.state.value.pages.getValue(envA).entries.single().name)
            assertEquals("revision 0", feed.state.value.pages.getValue(envB).entries.single().name)

            // Collapsing the parent environment unsubscribes all of its directories without losing manual directory choices.
            feed.toggleEnvironment("local", focus.value)
            runCurrent()
            assertEquals(setOf(envA, envB), reads.activeGroups)
            assertFalse(localTop in feed.state.value.pages)
            assertFalse(localSecond in feed.state.value.pages)

            feed.toggleEnvironment("local", focus.value)
            runCurrent()
            assertEquals(setOf(localTop, localSecond, envA, envB), reads.activeGroups)

            mount.cancelAndJoin()
        }
    }

    test("environment archive toggle queries only its own directories and keeps the other device active") {
        runTest {
            val envA = SessionGroupKey(environmentId = "env-a", cwd = "/shared")
            val envB = SessionGroupKey(environmentId = "env-b", cwd = "/shared")
            val reads = GroupReads(listOf(envB, envA))
            reads.archiveOnly += envB
            val feed = SessionGroupFeed(reads)
            val focus = MutableStateFlow<SessionGroupFocus?>(null)
            val mount = launch { feed.observe(focus) { throw it } }
            runCurrent()
            assertEquals(listOf("env-a", "env-b"), feed.state.value.sessionEnvironmentIds)
            assertEquals(listOf(GroupCall(envA, false, 5)), reads.pageCalls)

            feed.toggleEnvironmentArchived("env-b")
            runCurrent()
            assertEquals(listOf(GroupCall(envA, false, 5), GroupCall(envB, true, 5)), reads.pageCalls)
            assertTrue(feed.state.value.visibleEntries(envB).single().archived)

            feed.toggleEnvironment("env-a", null)
            runCurrent()
            assertEquals(setOf(envB), reads.activeGroups)

            feed.toggleEnvironmentArchived("env-b")
            runCurrent()
            assertEquals(emptySet(), reads.activeGroups)
            assertTrue(feed.state.value.visibleEntries(envB).isEmpty())
            assertEquals(listOf("env-a", "env-b"), feed.state.value.sessionEnvironmentIds)

            feed.toggleEnvironment("env-a", null)
            feed.toggleEnvironmentArchived("env-a")
            runCurrent()
            assertEquals(GroupCall(envA, true, 5), reads.pageCalls.last())
            feed.toggleArchived(envA)
            runCurrent()
            assertEquals(GroupCall(envA, false, 5), reads.pageCalls.last())
            assertTrue(feed.state.value.showsArchivedInEnvironment("env-a"))
            mount.cancelAndJoin()
        }
    }

    test("equal token re-emitted after transport replacement still triggers summary and page refresh") {
        runTest {
            val summaryTokens = kotlinx.coroutines.flow.MutableSharedFlow<Long>(replay = 1)
            val pageTokens = kotlinx.coroutines.flow.MutableSharedFlow<Long>(replay = 1)
            summaryTokens.tryEmit(0L)
            pageTokens.tryEmit(0L)
            var generation = 1
            var summaryCalls = 0
            var pageCalls = 0
            val reads = object : SessionGroupReads {
                override fun getSessionGroupsNonceFlow(): Flow<Long> = summaryTokens
                override suspend fun listSessionGroups(): List<SessionGroupSummary> {
                    summaryCalls++
                    return listOf(
                        SessionGroupSummary(
                            cwd = "/work",
                            latestUpdatedAt = Instant.fromEpochSeconds(generation.toLong()),
                            hasRunning = false,
                            hasUnarchived = true,
                        ),
                    )
                }

                override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String): Flow<Long> = pageTokens
                override suspend fun listSessionsInGroup(
                    cwd: String?,
                    includeArchived: Boolean,
                    limit: Int?,
                    environmentId: String,
                ): SessionGroupPage {
                    pageCalls++
                    return SessionGroupPage(
                        cwd = cwd,
                        entries = listOf(SessionCatalogEntry(AgentId(1), "gen $generation", archived = false)),
                        hiddenCount = 0,
                        environmentId = environmentId,
                    )
                }
            }
            val feed = SessionGroupFeed(reads)
            val mount = launch { feed.observe(MutableStateFlow(null)) { throw it } }
            runCurrent()
            assertEquals(1, summaryCalls)
            assertEquals(1, pageCalls)
            assertEquals("gen 1", feed.state.value.pages.getValue(localKey("/work")).entries.single().name)

            // Simulate backend restart / transport replacement emitting the same initial 0L token.
            generation = 2
            summaryTokens.emit(0L)
            pageTokens.emit(0L)
            runCurrent()
            assertEquals(2, summaryCalls)
            assertEquals(2, pageCalls)
            assertEquals("gen 2", feed.state.value.pages.getValue(localKey("/work")).entries.single().name)
            mount.cancelAndJoin()
        }
    }
}

private fun localKey(cwd: String?) = SessionGroupKey(cwd = cwd)

private data class GroupCall(val key: SessionGroupKey, val archived: Boolean, val limit: Int?)

private class GroupReads(
    private val groups: List<SessionGroupKey> = listOf(null, "/old", "/previous", "/recent").map(::localKey),
) : SessionGroupReads {
    private val nonces = groups.associateWith { MutableStateFlow(0L) }
    val summaryNonce = MutableStateFlow(0L)
    var summaryCalls = 0
    var activeSummary = 0
    val groupStarts = mutableMapOf<SessionGroupKey, Int>()
    val activeGroups = mutableSetOf<SessionGroupKey>()
    val pageCalls = mutableListOf<GroupCall>()
    val archiveOnly = mutableSetOf<SessionGroupKey>()
    var summaryGate: CompletableDeferred<Unit>? = null
    val gates = mutableMapOf<SessionGroupKey, CompletableDeferred<Unit>>()

    fun emit(key: SessionGroupKey) { nonces.getValue(key).value++ }

    override fun getSessionGroupsNonceFlow(): Flow<Long> = flow {
        activeSummary++
        try { emitAll(summaryNonce) } finally { activeSummary-- }
    }

    override suspend fun listSessionGroups(): List<SessionGroupSummary> {
        summaryCalls++
        summaryGate?.await()
        return groups.mapIndexed { index, key ->
            SessionGroupSummary(
                cwd = key.cwd,
                latestUpdatedAt = Instant.fromEpochSeconds(if (key.cwd == null) 9 else index.toLong()),
                hasRunning = false,
                hasUnarchived = key !in archiveOnly,
                environmentId = key.environmentId,
            )
        }
    }

    override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String): Flow<Long> = flow {
        val key = SessionGroupKey(environmentId = environmentId, cwd = cwd)
        groupStarts[key] = groupStarts.getOrElse(key) { 0 } + 1
        activeGroups += key
        try { emitAll(nonces.getValue(key)) } finally { activeGroups -= key }
    }

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): SessionGroupPage {
        val key = SessionGroupKey(environmentId = environmentId, cwd = cwd)
        pageCalls += GroupCall(key, includeArchived, limit)
        gates[key]?.await()
        val nonce = nonces.getValue(key).value
        val archived = key in archiveOnly
        val entries = if (archived && !includeArchived) emptyList()
        else listOf(
            SessionCatalogEntry(
                AgentId(1),
                "revision $nonce",
                archived = archived,
                environmentId = key.environmentId,
            ),
        )
        return SessionGroupPage(cwd, entries, 0, environmentId = key.environmentId)
    }
}
