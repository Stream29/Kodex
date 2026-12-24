const defaultWorkerMillis = 10000;
const defaultRpcMillis = 6500;
const pageHideDrainMillis = 350;

function makeClientError(kind, sqliteCode, message) {
    const err = new Error(message || 'SQLite operation failed.');
    err.kind = kind || 'io';
    err.sqliteCode = typeof sqliteCode === 'number' ? sqliteCode : null;
    return err;
}

function beforeDispatch(error) {
    const failure = makeClientError(error?.kind === 'invalid_result' ? 'invalid_result' : 'io',
        null, error?.message || 'SQLite initialization failed.');
    failure.definitelyNotDispatched = true;
    return failure;
}

function normalizeError(error, fallbackMessage) {
    if (error && typeof error === 'object' && typeof error.kind === 'string') {
        return makeClientError(
            error.kind,
            typeof error.sqliteCode === 'number' ? error.sqliteCode : null,
            typeof error.message === 'string' ? error.message : fallbackMessage,
        );
    }
    if (error instanceof Error) {
        return makeClientError('io', null, error.message || fallbackMessage);
    }
    return makeClientError('io', null, typeof error === 'string' ? error : fallbackMessage);
}

function serializeError(error, fallbackMessage) {
    const normalized = normalizeError(error, fallbackMessage);
    return {
        kind: normalized.kind,
        sqliteCode: normalized.sqliteCode,
        message: normalized.message,
    };
}

function leaderLockName(poolDirectory) {
    if (poolDirectory.startsWith('.kodex-local-sqlite-v1')) {
        const partition = poolDirectory.slice('.kodex-local-sqlite-v1'.length);
        return `kodex-local-sqlite-leader-v1${partition}`;
    }
    return `kodex-sqlite-leader-v2:${poolDirectory}`;
}

function broadcastChannelName(poolDirectory) {
    return `kodex-sqlite-v2:${poolDirectory}`;
}

function getSharedBeforePageHideHandlers() {
    let handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
    if (!(handlers instanceof Set)) {
        handlers = new Set(Array.isArray(handlers) ? handlers : []);
        globalThis.__kodexLocalSqliteBeforePageHideFlush = handlers;
    }
    return handlers;
}

/**
 * Registers a flush/draining hook invoked synchronously on `pagehide` BEFORE any open SQLite
 * Worker session with `flushOnPageHide = true` closes. Returning a Promise delays closing
 * (within a bounded drain window) until the hook and all in-flight SQLite queries settle.
 */
export function registerBeforePageHideFlush(handler) {
    if (typeof handler !== 'function') return () => {};
    const handlers = getSharedBeforePageHideHandlers();
    handlers.add(handler);
    return () => {
        handlers.delete(handler);
    };
}

function openWorker(config, { onFatal } = {}) {
    const worker = new Worker(new URL('./kodex-sqlite.worker.js', import.meta.url), { type: 'module' });
    const pending = new Map();
    let seq = 0;
    let stopped = false;
    let closing = false;
    let fatalNotified = false;
    let initRequestId = null;

    function stop(reasonError) {
        if (stopped) return;
        stopped = true;
        worker.terminate();
        const err = reasonError ?? makeClientError('io', null, 'SQLite worker closed.');
        for (const done of [...pending.values()]) done({ ok: false, error: err });
        pending.clear();
    }

    function failFatal(reasonError) {
        const normalized = normalizeError(reasonError, 'SQLite worker closed after a fatal error.');
        stop(normalized);
        if (!closing && !fatalNotified) {
            fatalNotified = true;
            onFatal?.(normalized);
        }
    }

    worker.onerror = (event) => {
        event.preventDefault();
        failFatal(makeClientError('io', null, event.message || 'SQLite worker crashed.'));
    };
    worker.onmessageerror = () => {
        failFatal(makeClientError('io', null, 'SQLite worker message deserialization failed.'));
    };
    worker.onmessage = ({ data }) => {
        if (!data || typeof data !== 'object') return;
        const entry = pending.get(data.id);
        entry?.(data);
        if (data.fatal) {
            const isInit = data.id === initRequestId;
            const fatalReason = isInit
                ? normalizeError(data.error, 'SQLite worker initialization failed.')
                : makeClientError('io', null, 'SQLite worker closed after a fatal error.');
            failFatal(fatalReason);
        }
    };

    function send(message, timeout = defaultWorkerMillis, onAssignedId) {
        if (stopped) return Promise.reject(makeClientError('io', null, 'SQLite worker is stopped.'));
        return new Promise((resolve, reject) => {
            const id = ++seq;
            onAssignedId?.(id);
            const timer = setTimeout(
                () => done({ ok: false, error: makeClientError('io', null, 'SQLite worker request timed out.') }),
                timeout,
            );
            function done({ ok, result, error }) {
                clearTimeout(timer);
                pending.delete(id);
                if (ok === true) resolve(result);
                else if (ok === false) reject(normalizeError(error, 'SQLite worker operation failed.'));
                else reject(makeClientError('invalid_result', null, 'Invalid SQLite worker response.'));
            }
            pending.set(id, done);
            try {
                worker.postMessage({ id, ...message });
            } catch (err) {
                done({ ok: false, error: normalizeError(err, 'Failed to post message to SQLite worker.') });
            }
        });
    }

    const ready = send({ type: 'initialize', config }, defaultWorkerMillis, (id) => {
        initRequestId = id;
    }).then((persistent) => {
        if (typeof persistent !== 'boolean') {
            throw makeClientError('invalid_result', null, 'Invalid SQLite worker durability.');
        }
        return persistent;
    });
    // Avoid unhandled rejection if the lock callback starts the worker before a local exec call.
    ready.catch((err) => failFatal(normalizeError(err, 'SQLite worker initialization failed.')));

    return {
        ready,
        exec: (statements, transactional) => ready.then((persistent) =>
            send({ type: 'exec', statements, transactional }).then((results) => ({
                results,
                persistent,
            })),
            (error) => { throw beforeDispatch(error); },
        ),
        async close(immediate = false) {
            closing = true;
            if (!immediate && !stopped) {
                await send({ type: 'close' }, 500).catch(() => {});
            }
            stop();
        },
    };
}

export function createSqliteClient(config) {
    let session;
    let closed = false;
    let pageHideDrain = null;
    const inFlight = new Set();

    function trackExec(promise) {
        inFlight.add(promise);
        const cleanup = () => { inFlight.delete(promise); };
        promise.then(cleanup, cleanup);
        return promise;
    }

    async function drainAndCloseSession(activeSession) {
        const handlers = [...getSharedBeforePageHideHandlers()];
        const flushPromises = [];
        for (const handler of handlers) {
            try {
                const maybePromise = handler();
                if (maybePromise && typeof maybePromise.then === 'function') {
                    flushPromises.push(Promise.resolve(maybePromise).catch(() => {}));
                }
            } catch {
                // Keep draining remaining handlers and close the SQLite session cleanly.
            }
        }
        const waitForFlushAndQueries = async () => {
            if (flushPromises.length > 0) {
                await Promise.allSettled(flushPromises);
            } else if (handlers.length > 0) {
                await Promise.resolve();
            }
            let rounds = 0;
            while (inFlight.size > 0 && rounds < 4) {
                rounds++;
                await Promise.allSettled([...inFlight]);
            }
        };

        let timedOut = false;
        let timer;
        await Promise.race([
            waitForFlushAndQueries(),
            new Promise((resolve) => {
                timer = setTimeout(() => {
                    timedOut = true;
                    resolve();
                }, pageHideDrainMillis);
            }),
        ]);
        clearTimeout(timer);
        if (session === activeSession) {
            session = undefined;
        }
        await activeSession.close(timedOut);
    }

    const pagehide = () => {
        const activeSession = session;
        if (!activeSession || pageHideDrain) return;
        if (!config.flushOnPageHide) {
            // Non-flushing databases (e.g. cache) must never invoke state flush hooks,
            // yet must still terminate their Worker immediately to release navigator.locks.
            session = undefined;
            void activeSession.close(true);
            return;
        }
        const handlers = getSharedBeforePageHideHandlers();
        if (handlers.size === 0 && inFlight.size === 0) {
            session = undefined;
            void activeSession.close(true);
            return;
        }
        const drain = drainAndCloseSession(activeSession).finally(() => {
            if (pageHideDrain === drain) pageHideDrain = null;
        });
        pageHideDrain = drain;
    };

    return {
        exec(statements, transactional) {
            if (closed) return Promise.reject(makeClientError('io', null, 'SQLite database is closed.'));
            if (!session) {
                let dead = false;
                let created;
                try {
                    created = openSession(config, () => {
                        dead = true;
                        if (session === created) session = undefined;
                    });
                } catch (error) {
                    return Promise.reject(beforeDispatch(error));
                }
                if (!dead) {
                    session = created;
                    addEventListener('pagehide', pagehide);
                }
                return trackExec(created.exec(statements, Boolean(transactional)));
            }
            return trackExec(session.exec(statements, Boolean(transactional)));
        },
        async close() {
            if (closed) return;
            closed = true;
            removeEventListener('pagehide', pagehide);
            const activeSession = session;
            session = undefined;
            if (pageHideDrain) {
                await pageHideDrain;
                return;
            }
            if (activeSession) {
                await activeSession.close(false);
            }
        },
    };
}

function openSession(config, onDead) {
    const rpcMillis = typeof config.rpcTimeoutMillis === 'number' && config.rpcTimeoutMillis > 0
        ? config.rpcTimeoutMillis
        : defaultRpcMillis;

    let channel;
    if (
        config.coordinate !== false &&
        !config.memory &&
        typeof navigator !== 'undefined' &&
        navigator.locks &&
        typeof BroadcastChannel === 'function'
    ) {
        try {
            channel = new BroadcastChannel(broadcastChannelName(config.poolDirectory));
        } catch {
            // Restrictive environments may expose BroadcastChannel without permitting construction.
        }
    }
    if (!channel) {
        return openWorker(config, { onFatal: () => onDead?.() });
    }

    const tabId = globalThis.crypto?.randomUUID?.() ?? `${Date.now()}-${Math.random()}`;
    const abort = new AbortController();
    const pending = new Map();
    const activeServes = new Set();
    let seq = 0;
    let closed = false;
    let terminating = false;
    let channelClosed = false;
    let becomingLeader = false;
    let teardownPromise = null;
    let epoch;
    let worker;
    let release;
    let knownEpoch;
    let fatalError = null;

    function dispatchToLeader(request, targetEpoch) {
        if (request.dispatchedEpoch !== undefined) return;
        request.dispatchedEpoch = targetEpoch;
        if (epoch && targetEpoch === epoch) {
            serve(request.message);
        } else {
            channel.postMessage({ ...request.message, targetEpoch });
        }
    }

    function onLeaderReady(leader) {
        knownEpoch = leader;
        for (const request of [...pending.values()]) {
            if (request.dispatchedEpoch === undefined) {
                // Request was never transmitted to any leader yet: safe to dispatch once now.
                dispatchToLeader(request, leader);
            } else if (request.dispatchedEpoch !== leader) {
                // Request was already transmitted to a previous leader that is now gone.
                // Never blindly replay a potentially mutating batch; fail with unknown outcome.
                request.finish({
                    ok: false,
                    error: makeClientError(
                        'io',
                        null,
                        'SQLite leader changed after batch dispatch; commit outcome is unknown.',
                    ),
                });
            }
        }
    }

    function onLeaderClosing(closingEpoch) {
        if (knownEpoch === closingEpoch) {
            knownEpoch = undefined;
        }
        for (const request of [...pending.values()]) {
            if (request.dispatchedEpoch === closingEpoch) {
                request.finish({
                    ok: false,
                    error: makeClientError(
                        'io',
                        null,
                        'SQLite leader closed while batch was in flight; commit outcome is unknown.',
                    ),
                });
            }
        }
    }

    function failSession(error) {
        if (closed) return Promise.resolve();
        if (terminating) return teardownPromise;
        terminating = true;
        fatalError = normalizeError(error, 'SQLite session failed.');
        abort.abort();
        const closingEpoch = epoch;
        epoch = undefined;
        const activeWorker = worker;
        worker = undefined;
        onDead?.();

        teardownPromise = (async () => {
            if (activeServes.size > 0) {
                await Promise.allSettled([...activeServes]);
            }
            if (activeWorker) {
                await activeWorker.close(true);
            }
            for (const request of [...pending.values()]) {
                request.finish({ ok: false, error: fatalError });
            }
            pending.clear();
            if (closingEpoch) {
                try { channel.postMessage({ type: 'leader-closing', epoch: closingEpoch }); } catch { /* ignore */ }
            }
            closed = true;
            channelClosed = true;
            try { channel.close(); } catch { /* ignore */ }
            release?.();
        })();
        return teardownPromise;
    }

    const lock = navigator.locks.request(leaderLockName(config.poolDirectory), {
        mode: 'exclusive',
        signal: abort.signal,
    }, async () => {
        if (closed || terminating) return;
        becomingLeader = true;
        if (knownEpoch) {
            onLeaderClosing(knownEpoch);
        }
        const held = new Promise((resolve) => { release = resolve; });
        try {
            worker = openWorker(config, {
                onFatal: (err) => {
                    void failSession(err);
                },
            });
            await worker.ready;
            if (closed || terminating) return;
            epoch = tabId;
            onLeaderReady(epoch);
            channel.postMessage({ type: 'leader-ready', epoch });
            await held;
        } catch (initError) {
            if (!closed) {
                void failSession(normalizeError(initError, 'SQLite leader initialization failed.'));
            }
        } finally {
            if (teardownPromise) {
                await teardownPromise;
            }
            if (epoch) {
                const closingEpoch = epoch;
                epoch = undefined;
                try { channel.postMessage({ type: 'leader-closing', epoch: closingEpoch }); } catch { /* ignore */ }
            }
            const activeWorker = worker;
            worker = undefined;
            if (activeWorker) await activeWorker.close(closed || terminating);
        }
    }).catch((lockError) => {
        // AbortError on normal close/teardown is expected; otherwise fail session and unbind via onDead.
        if (!closed && !terminating) {
            void failSession(normalizeError(lockError, 'SQLite leader lock request failed.'));
        }
    });

    function serve({ id, senderId, statements, transactional }) {
        const respond = (payload) => {
            if (channelClosed) return;
            if (senderId === tabId) {
                pending.get(id)?.finish(payload);
            } else {
                try {
                    channel.postMessage({ type: 'rpc-res', id, targetId: senderId, ...payload });
                } catch {
                    /* ignore */
                }
            }
        };
        const activeWorker = worker;
        if (!activeWorker || closed || terminating) {
            respond({
                ok: false,
                error: serializeError(
                    makeClientError('io', null, 'SQLite leader worker is unavailable.'),
                    'SQLite leader worker is unavailable.',
                ),
            });
            return;
        }
        const task = activeWorker.exec(statements, transactional).then(
            ({ results, persistent }) => respond({ ok: true, results, persistent }),
            (error) => respond({ ok: false, error: serializeError(error, 'SQLite execution failed.') }),
        ).finally(() => {
            activeServes.delete(task);
        });
        activeServes.add(task);
    }

    channel.onmessage = ({ data }) => {
        if (closed || terminating || !data || typeof data !== 'object') return;
        if (data.type === 'leader-ping') {
            if (epoch) channel.postMessage({ type: 'leader-ready', epoch });
        } else if (data.type === 'leader-ready' && !epoch && !becomingLeader && typeof data.epoch === 'string') {
            onLeaderReady(data.epoch);
        } else if (data.type === 'leader-closing' && typeof data.epoch === 'string') {
            onLeaderClosing(data.epoch);
        } else if (data.type === 'rpc-req') {
            if (epoch && (!data.targetEpoch || data.targetEpoch === epoch)) {
                serve(data);
            }
        } else if (data.type === 'rpc-res' && data.targetId === tabId) {
            const request = pending.get(data.id);
            if (request?.dispatchedEpoch !== undefined) request.finish(data);
        }
    };

    // Discover an already-elected leader in another tab without waiting for lock timeout.
    try { channel.postMessage({ type: 'leader-ping', senderId: tabId }); } catch { /* ignore */ }

    async function close(immediate) {
        if (terminating && teardownPromise) {
            await teardownPromise;
            return;
        }
        if (closed) return;
        closed = true;
        channelClosed = true;
        abort.abort();
        if (epoch) {
            try { channel.postMessage({ type: 'leader-closing', epoch }); } catch { /* ignore */ }
        }
        try { channel.close(); } catch { /* ignore */ }
        const closeError = makeClientError('io', null, 'SQLite database is closed.');
        for (const request of [...pending.values()]) {
            request.finish({ ok: false, error: closeError });
        }
        pending.clear();
        const activeWorker = worker;
        worker = undefined;
        epoch = undefined;
        if (immediate) {
            void activeWorker?.close(true);
            release?.();
        } else {
            await activeWorker?.close(false);
            release?.();
        }
    }

    return {
        exec(statements, transactional) {
            if (closed) return Promise.reject(makeClientError('io', null, 'SQLite database is closed.'));
            if (fatalError) return Promise.reject(fatalError);
            if (terminating) return Promise.reject(makeClientError('io', null, 'SQLite session failed.'));
            // Leader local execution bypasses BroadcastChannel and any RPC retry timer completely.
            if (epoch && worker) {
                return worker.exec(statements, transactional);
            }
            return new Promise((resolve, reject) => {
                const id = `${tabId}:${++seq}`;
                const message = { type: 'rpc-req', id, senderId: tabId, statements, transactional };
                let timer;
                const request = {
                    message,
                    dispatchedEpoch: undefined,
                    finish({ ok, results, persistent, error }) {
                        if (pending.get(id) !== request) return;
                        clearTimeout(timer);
                        pending.delete(id);
                        if (ok === true && typeof persistent === 'boolean') {
                            resolve({ results, persistent });
                        } else if (ok !== false) {
                            reject(makeClientError('invalid_result', null, 'Invalid SQLite RPC response.'));
                        } else if (request.dispatchedEpoch === undefined) {
                            reject(beforeDispatch(error));
                        } else {
                            reject(normalizeError(error, 'SQLite operation failed.'));
                        }
                    },
                };
                timer = setTimeout(() => {
                    request.finish({
                        ok: false,
                        error: makeClientError(
                            'io',
                            null,
                            'SQLite RPC timed out without response; commit outcome is unknown.',
                        ),
                    });
                }, rpcMillis);
                pending.set(id, request);
                if (knownEpoch) {
                    dispatchToLeader(request, knownEpoch);
                } else {
                    try { channel.postMessage({ type: 'leader-ping', senderId: tabId }); } catch { /* ignore */ }
                }
            });
        },
        async close(immediate) {
            await close(immediate);
            await lock;
        },
    };
}
