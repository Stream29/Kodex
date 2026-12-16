@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.rpc.browser

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessSessionBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlin.js.JsAny
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val fixtureAgent = AgentId(37)
private val fixtureCursor = StreamingCursor(RevertClock(9_007_199_254_740_993L), TurnClock(6), "flow-1", 9_007_199_254_740_995uL)
private val fetchOwner = Mutex()

private suspend fun withBrowserFetch(tear: Boolean = false, block: suspend (JsAny) -> Unit) {
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        fetchOwner.withLock {
            val state = interceptBusinessFetch(tear, TestBusinessProtocolVersion, GlobalBusinessRoutes.turnErrors.pathTemplate)
            try {
                block(state)
            } finally {
                restoreBrowserFetch(state)
            }
        }
    }
}

internal val cloudBrowserBusinessTransportTest by testSuite {
    test("browser turn controls require 202 and the matching command ID") {
        withBrowserFetch { fixture ->
            withCloudBrowserBusinessClient(TestBusinessProtocolVersion) { client ->
                val agent = httpStatelessAgentBusiness(client)
                val accepted = TurnControlRequests.Submit("cmd-accepted", emptyList())
                assertEquals(TurnControlAccepted(accepted.commandId), agent.submit(fixtureAgent, accepted))

                for (commandId in listOf("wrong-status", "wrong-id")) {
                    val failure = assertFailsWith<BusinessCallException> {
                        agent.submit(fixtureAgent, accepted.copy(commandId = commandId))
                    }
                    assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
                }
            }
            assertEquals(3, commandCount(fixture))
            assertTrue(validBusinessRequests(fixture), "Turn controls use command IDs, not NeverReplay nonces")
        }
    }

    test("agent streams, global errors, catalog, ACP config, and terminals use independent SSE requests") {
        withBrowserFetch { fixture ->
            withTimeout(8.seconds) {
                withCloudBrowserBusinessClient(TestBusinessProtocolVersion) { client ->
                    val agent = httpStatelessAgentBusiness(client)
                    val session = httpStatelessSessionBusiness(client)
                    val headFirst = CompletableDeferred<TimelineHead>()
                    val head = launch { agent.observeHead(fixtureAgent).collect { headFirst.complete(it) } }
                    assertEquals(TimelineHead(fixtureCursor.epoch, 9), headFirst.await())
                    // Short-lived collectors must not close the active Head stream.
                    val turn = async { agent.observeTurnState(fixtureAgent).first() }
                    val controls = async { agent.observeControlsSnapshot(fixtureAgent).first() }
                    val content = async { agent.observeStreamingContent(fixtureAgent, fixtureCursor).toList() }
                    val errors = async { client.snapshots(GlobalBusinessRoutes.turnErrors, Unit, Unit).first() }
                    val catalog = async { session.observeSessionCatalog().first() }
                    val config = async { agent.observeAcpConfigOptions(fixtureAgent).first() }
                    val terminals = async {
                        client.snapshots(
                            GlobalBusinessRoutes.listEnvironmentTerminalsFlow, Unit,
                            BusinessRequests.EnvironmentTerminalList(agentId = fixtureAgent),
                        ).first()
                    }

                    assertEquals(TurnState.NotActive, turn.await())
                    assertEquals(ControlsSnapshot(4, emptyList()), controls.await())
                    val second = fixtureCursor.copy(offset = fixtureCursor.offset + 1uL)
                    assertEquals(
                        listOf(
                            StreamingContentFrame.Snapshot(fixtureCursor),
                            StreamingContentFrame.Deltas(fixtureCursor, listOf(StreamingDelta.ReasoningDelta(0u, "中"))),
                            StreamingContentFrame.Deltas(second, listOf(StreamingDelta.ReasoningDelta(0u, "🙂"))),
                        ),
                        content.await(),
                    )
                    assertEquals(
                        AgentTurnError(fixtureAgent, TurnError("cmd-1", "resume", "INTERNAL", "Resume failed")),
                        errors.await(),
                    )
                    assertEquals(23L, catalog.await())
                    assertTrue(config.await().isEmpty())
                    assertTrue(terminals.await().isEmpty())
                    assertTrue(head.isActive)
                    head.cancelAndJoin()
                }
            }
            assertEquals(8, streamOpenCount(fixture))
            assertTrue(validBusinessRequests(fixture))
        }
    }

    test("browser reports a half frame as transient without retrying or delivering it") {
        withBrowserFetch(tear = true) { fixture ->
            val applied = mutableListOf<StreamingContentFrame>()
            withTimeout(8.seconds) {
                withCloudBrowserBusinessClient(TestBusinessProtocolVersion) { client ->
                    val failure = assertFailsWith<BusinessCallException> {
                        httpStatelessAgentBusiness(client).observeStreamingContent(fixtureAgent, fixtureCursor).toList(applied)
                    }
                    assertEquals(BusinessCallFailure.Transient, failure.failure)
                }
            }

            val requested = BusinessJson.decode(ListSerializer(StreamingCursor.serializer()), streamCursors(fixture))
            assertEquals(listOf(fixtureCursor), requested)
            assertEquals(
                listOf(
                    StreamingContentFrame.Snapshot(fixtureCursor),
                    StreamingContentFrame.Deltas(fixtureCursor, listOf(StreamingDelta.ReasoningDelta(0u, "中"))),
                ),
                applied,
            )
            assertEquals(1, streamOpenCount(fixture))
            assertTrue(validBusinessRequests(fixture))
        }
    }
}

@JsFun("""(tear, protocolVersion, turnErrorsPath) => {
    const original = globalThis.fetch;
    const state = { commands: 0, opens: 0, cursors: [], valid: true };
    const encoder = new TextEncoder();
    const contentPath = '/api/agents/37/streaming-content';
    const terminalsPath = '/api/environments/terminals/list/changes';
    const snapshots = {
        '/api/agents/37/history/head/changes': { revertClock: '9007199254740993', headIndex: 9 },
        '/api/agents/37/turn/state/changes': { type: 'not_active' },
        '/api/agents/37/controls/changes': { version: '4', commands: [] },
        [turnErrorsPath]: { agentId: 37, error: { commandId: 'cmd-1', kind: 'resume', code: 'INTERNAL', message: 'Resume failed' } },
        '/api/agents/37/acp-config/changes': [],
        '/api/session-catalog/changes': '23',
        [terminalsPath]: [],
    };
    const replacement = async function(input, init) {
        const url = new URL(input instanceof Request ? input.url : input, window.location.origin);
        if (url.origin !== window.location.origin || !url.pathname.startsWith('/api/')) {
            return original.call(globalThis, input, init);
        }
        const headers = new Headers(init.headers);
        const command = url.pathname === '/api/agents/37/messages';
        const post = command || url.pathname === contentPath || url.pathname === terminalsPath;
        state.valid &&= init.method === (post ? 'POST' : 'GET') && init.mode === 'same-origin'
            && init.credentials === 'same-origin' && init.redirect === 'error'
            && headers.get('x-kodex-protocol') === protocolVersion && headers.has('x-request-id')
            && !headers.has('authorization') && !headers.has('x-kodex-command-nonce')
            && headers.get('accept') === (command ? 'application/json' : 'text/event-stream')
            && headers.get('content-type') === (post ? 'application/json' : null)
            && (init.body != null) === post;
        const body = post ? JSON.parse(init.body) : null;
        const responseHeaders = { 'X-Request-ID': headers.get('x-request-id') };
        if (command) {
            state.commands++;
            responseHeaders['Content-Type'] = 'application/json';
            return new Response(JSON.stringify({ commandId: body.commandId === 'wrong-id' ? 'other' : body.commandId }), {
                status: body.commandId === 'wrong-status' ? 200 : 202, headers: responseHeaders,
            });
        }
        if (url.pathname !== contentPath && !Object.hasOwn(snapshots, url.pathname)) {
            throw new Error('Unexpected browser request ' + url.pathname);
        }
        state.opens++;
        responseHeaders['Content-Type'] = 'text/event-stream; charset=utf-8';
        const bytes = new ReadableStream({
            start(controller) {
                const snapshot = value => controller.enqueue(encoder.encode('event: snapshot\ndata: ' + JSON.stringify(value) + '\n\n'));
                if (url.pathname !== contentPath) {
                    snapshot(snapshots[url.pathname]);
                    init.signal.addEventListener('abort', () => controller.close(), { once: true });
                    return;
                }
                state.cursors.push(body);
                snapshot({ type: 'snapshot', cursor: body });
                const delta = (offset, text) => ({
                    type: 'deltas', cursor: { ...body, offset: String(offset) },
                    deltas: [{ type: 'reasoning_delta', partIndex: 0, text }],
                });
                const start = BigInt(body.offset);
                snapshot(delta(start, '中'));
                if (tear) controller.enqueue(encoder.encode('event: snapshot\ndata: {"type":"deltas"'));
                else snapshot(delta(start + 1n, '🙂'));
                controller.close();
            },
        });
        return new Response(bytes, { headers: responseHeaders });
    };
    state.restore = () => {
        if (globalThis.fetch !== replacement) throw new Error('Fetch ownership changed');
        globalThis.fetch = original;
    };
    globalThis.fetch = replacement;
    return state;
}""")
private external fun interceptBusinessFetch(tear: Boolean, protocolVersion: String, turnErrorsPath: String): JsAny

@JsFun("(state) => state.commands")
private external fun commandCount(state: JsAny): Int

@JsFun("(state) => state.opens")
private external fun streamOpenCount(state: JsAny): Int

@JsFun("(state) => JSON.stringify(state.cursors)")
private external fun streamCursors(state: JsAny): String

@JsFun("(state) => state.valid")
private external fun validBusinessRequests(state: JsAny): Boolean

@JsFun("(state) => state.restore()")
private external fun restoreBrowserFetch(state: JsAny)
