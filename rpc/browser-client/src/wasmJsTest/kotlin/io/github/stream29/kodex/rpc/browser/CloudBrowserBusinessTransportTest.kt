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
import io.github.stream29.kodex.rpc.client.http.followStreamingContent
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessSessionBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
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

private suspend fun withBrowserFetch(install: () -> JsAny, block: suspend (JsAny) -> Unit) {
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        fetchOwner.withLock {
            val state = install()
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
        withBrowserFetch({ interceptBusinessFetch(tear = false, protocolVersion = TestBusinessProtocolVersion) }) { fixture ->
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
            assertTrue(validBusinessRequests(fixture), "Expected the fixture version, same-origin requests, and command nonces only on mutations")
        }
    }

    test("five agent streams and independent catalog, ACP config, and terminals share browser SSE") {
        withBrowserFetch({ interceptBusinessFetch(tear = false, protocolVersion = TestBusinessProtocolVersion) }) { fixture ->
            withTimeout(8.seconds) {
                withCloudBrowserBusinessClient(TestBusinessProtocolVersion) { client ->
                    val agent = httpStatelessAgentBusiness(client)
                    val session = httpStatelessSessionBusiness(client)
                    val headFirst = CompletableDeferred<TimelineHead>()
                    val head = launch { agent.observeHead(fixtureAgent).collect { headFirst.complete(it) } }
                    assertEquals(TimelineHead(fixtureCursor.epoch, 9), headFirst.await())
                    // Keep Head live so the remaining routes must join the already-open stream.
                    val turn = async { agent.observeTurnState(fixtureAgent).first() }
                    val controls = async { agent.observeControlsSnapshot(fixtureAgent).first() }
                    val content = async { agent.observeStreamingContent(fixtureAgent, fixtureCursor).toList() }
                    val errors = async { agent.observeTurnErrors(fixtureAgent).toList() }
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
                            StreamingContentFrame.Snapshot(fixtureCursor, second.offset + 1uL),
                            StreamingContentFrame.Delta(fixtureCursor, StreamingDelta.ReasoningDelta(0u, "中")),
                            StreamingContentFrame.Delta(second, StreamingDelta.ReasoningDelta(0u, "🙂")),
                        ),
                        content.await(),
                    )
                    assertEquals(
                        listOf(TurnError("cmd-1", "resume", "INTERNAL", "Resume failed")),
                        errors.await(),
                    )
                    assertEquals(23L, catalog.await())
                    assertTrue(config.await().isEmpty())
                    assertTrue(terminals.await().isEmpty())
                    head.cancelAndJoin()
                }
            }
            assertEquals(1, streamOpenCount(fixture))
            assertTrue(validBusinessRequests(fixture))
        }
    }

    test("browser streaming reconnects after a half frame at the next unapplied cursor") {
        withBrowserFetch({ interceptBusinessFetch(tear = true, protocolVersion = TestBusinessProtocolVersion) }) { fixture ->
            val applied = mutableListOf<StreamingContentFrame.Delta>()
            withTimeout(8.seconds) {
                withCloudBrowserBusinessClient(TestBusinessProtocolVersion) { client ->
                    httpStatelessAgentBusiness(client).followStreamingContent(fixtureAgent, fixtureCursor).collect { frame ->
                        applied += frame
                        if (applied.size == 1) tearBusinessStream(fixture)
                    }
                }
            }

            val resumed = fixtureCursor.copy(offset = fixtureCursor.offset + 1uL)
            val requested = BusinessJson.decode(ListSerializer(StreamingCursor.serializer()), streamCursors(fixture))
            assertEquals(listOf(fixtureCursor, resumed), requested)
            assertEquals(
                listOf(
                    StreamingContentFrame.Delta(fixtureCursor, StreamingDelta.ReasoningDelta(0u, "中")),
                    StreamingContentFrame.Delta(resumed, StreamingDelta.ReasoningDelta(0u, "🙂")),
                ),
                applied,
            )
            assertEquals(2, streamOpenCount(fixture))
            assertTrue(validBusinessRequests(fixture))
        }
    }
}

@JsFun("""(tear, protocolVersion) => {
    const original = globalThis.fetch;
    const subscriptionsPath = '/api/subscriptions/streams';
    const streamRef = 'AAAAAAAAAAAAAAAAAAAAAA';
    const state = { commands: 0, opens: 0, cursors: [], valid: true, stream: null };
    const encoder = new TextEncoder();
    const snapshots = {
        A50: { revertClock: '9007199254740993', headIndex: 9 },
        A51: { type: 'not_active' },
        A52: { version: '4', commands: [] },
        A54: { commandId: 'cmd-1', kind: 'resume', code: 'INTERNAL', message: 'Resume failed' },
        A41: [],
        G87: '23',
        G71: [],
    };
    const packet = (stream, data) => {
        stream.controller.enqueue(encoder.encode('event: snapshot\ndata: ' + JSON.stringify(data) + '\n\n'));
    };
    const register = (stream, items) => {
        for (const { subId, target } of items) {
            const route = target.routeId;
            const snapshot = value => packet(stream, { type: 'snapshot', subId, value });
            const eof = () => packet(stream, { type: 'eof', subId });
            if (route === 'A53') {
                const cursor = JSON.parse(target.body);
                state.cursors.push(cursor);
                const start = 9007199254740995n;
                const end = start + 2n;
                snapshot({ type: 'snapshot', cursor, liveFromOffset: String(end) });
                for (let offset = BigInt(cursor.offset); offset < end; offset++) {
                    snapshot({
                        type: 'delta', cursor: { ...cursor, offset: String(offset) },
                        delta: { type: 'reasoning_delta', partIndex: 0, text: offset === start ? '中' : '🙂' },
                    });
                    if (tear && state.cursors.length === 1) break;
                }
                if (!tear || state.cursors.length > 1) eof();
            } else {
                if (!Object.hasOwn(snapshots, route)) throw new Error('Unexpected subscription ' + route);
                snapshot(snapshots[route]);
                if (route === 'A54') eof();
            }
        }
    };
    const replacement = async function(input, init) {
        const url = new URL(input instanceof Request ? input.url : input, window.location.origin);
        if (url.origin !== window.location.origin || !url.pathname.startsWith('/api/')) {
            return original.call(globalThis, input, init);
        }
        const headers = new Headers(init.headers);
        const command = url.pathname === '/api/agents/37/messages';
        state.valid &&= init.method === 'POST' && init.mode === 'same-origin'
            && init.credentials === 'same-origin' && init.redirect === 'error'
            && headers.get('x-kodex-protocol') === protocolVersion && headers.has('x-request-id')
            && !headers.has('authorization') && headers.has('x-kodex-command-nonce') === command
            && headers.get('content-type') === 'application/json';
        const body = JSON.parse(init.body);
        const responseHeaders = { 'X-Request-ID': headers.get('x-request-id') };
        if (command) {
            state.commands++;
            responseHeaders['Content-Type'] = 'application/json';
            return new Response(JSON.stringify({ commandId: body.commandId === 'wrong-id' ? 'other' : body.commandId }), {
                status: body.commandId === 'wrong-status' ? 200 : 202, headers: responseHeaders,
            });
        }
        if (url.pathname === subscriptionsPath) {
            state.opens++;
            responseHeaders['Content-Type'] = 'text/event-stream; charset=utf-8';
            const stream = { controller: null, closed: false };
            stream.close = () => {
                if (!stream.closed) {
                    stream.closed = true;
                    stream.controller.close();
                }
            };
            state.stream = stream;
            const bytes = new ReadableStream({
                start(controller) {
                    stream.controller = controller;
                    packet(stream, { type: 'opened', streamRef });
                    register(stream, body.subscriptions);
                },
            });
            init.signal.addEventListener('abort', stream.close, { once: true });
            return new Response(bytes, { headers: responseHeaders });
        }
        if (url.pathname === subscriptionsPath + '/' + streamRef + '/update') {
            if (!state.stream.closed) register(state.stream, body.subscribe);
            return new Response(null, { status: 204, headers: responseHeaders });
        }
        throw new Error('Unexpected browser request ' + url.pathname);
    };
    state.tear = () => {
        state.stream.controller.enqueue(encoder.encode('event: snapshot\ndata: {"type":"snapshot"'));
        state.stream.close();
    };
    state.restore = () => {
        if (globalThis.fetch !== replacement) throw new Error('Fetch ownership changed');
        globalThis.fetch = original;
    };
    globalThis.fetch = replacement;
    return state;
}""")
private external fun interceptBusinessFetch(tear: Boolean, protocolVersion: String): JsAny

@JsFun("(state) => state.commands")
private external fun commandCount(state: JsAny): Int

@JsFun("(state) => state.opens")
private external fun streamOpenCount(state: JsAny): Int

@JsFun("(state) => JSON.stringify(state.cursors)")
private external fun streamCursors(state: JsAny): String

@JsFun("(state) => state.valid")
private external fun validBusinessRequests(state: JsAny): Boolean

@JsFun("(state) => state.tear()")
private external fun tearBusinessStream(state: JsAny)

@JsFun("(state) => state.restore()")
private external fun restoreBrowserFetch(state: JsAny)
