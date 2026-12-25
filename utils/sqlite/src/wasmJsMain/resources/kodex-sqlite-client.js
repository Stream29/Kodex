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

// Without the application bridge, share the original hook dispatch across clients in this module.
let standaloneRound;

function currentPageHide() {
    return globalThis.__kodexLocalSqliteBeforePageHideFlush?.round ?? standaloneRound;
}

function beginPageHide(event) {
    const handlers = getSharedBeforePageHideHandlers();
    if (handlers.begin) return handlers.begin(event);
    if (standaloneRound?.event === event) return standaloneRound;
    const start = performance.now();
    const hooks = [...handlers];
    if (!standaloneRound) {
        addEventListener('pageshow', () => { standaloneRound = undefined; }, { capture: true, once: true });
    }
    const pending = [];
    const done = Promise.resolve().then(() => Promise.allSettled(pending));
    const round = standaloneRound = { event, start, done, hasHooks: hooks.length > 0 };
    for (const hook of hooks) pending.push(new Promise(resolve => resolve(hook())));
    return round;
}

function remainingMillis(round) {
    return round.start + pageHideDrainMillis - performance.now();
}

export function createSqliteClient(config) {
    let slot;
    let drain;
    let expiredRound;
    let closePromise;
    const closing = new Set();

    // Explicit close waits only for requests already accepted, never for a hook awaiting close().
    async function closeSlot(active, immediate, round) {
        if (round) {
            const remaining = remainingMillis(round);
            if (remaining > 0 && active.inFlight.size) {
                let timer;
                await Promise.race([
                    Promise.allSettled([...active.inFlight]),
                    new Promise(resolve => { timer = setTimeout(resolve, Math.ceil(remaining)); }),
                ]);
                clearTimeout(timer);
            }
            immediate = remainingMillis(round) <= 0;
        }
        await active.session.close(immediate);
    }

    function detach(immediate, round) {
        if (!slot) return;
        const active = slot;
        slot = undefined;
        const promise = closeSlot(active, immediate, round);
        closing.add(promise);
        const cleanup = () => { closing.delete(promise); };
        promise.then(cleanup, cleanup);
    }

    function cancelDrain() {
        if (!drain) return;
        clearTimeout(drain.timer);
        drain = undefined;
    }

    function pageshow() {
        cancelDrain();
        expiredRound = undefined;
    }

    function ownsDrain(attempt) {
        return drain === attempt && currentPageHide() === attempt.round;
    }

    // A hook can admit a late request before our own pagehide listener runs. Only the
    // first expiry detaches the pre-budget slot; later slots close on their last request.
    function expire(round) {
        if (expiredRound === round) return;
        expiredRound = round;
        cancelDrain();
        detach(true);
    }

    function armDeadline(attempt) {
        if (!ownsDrain(attempt)) return;
        const remaining = remainingMillis(attempt.round);
        if (remaining <= 0) expire(attempt.round);
        else attempt.timer = setTimeout(() => armDeadline(attempt), Math.ceil(remaining));
    }

    async function waitForDrain(attempt) {
        await attempt.round.done;
        for (let i = 0; i < 4 && ownsDrain(attempt); i++) {
            if (remainingMillis(attempt.round) <= 0 || !slot?.inFlight.size) break;
            await Promise.allSettled([...slot.inFlight]);
        }
        if (!ownsDrain(attempt)) return;
        if (remainingMillis(attempt.round) <= 0) return expire(attempt.round);
        cancelDrain();
        detach(false);
    }

    // A delayed timer must release the old slot before a post-budget exec is accepted.
    function joinRound(round) {
        if (drain && drain.round !== round) cancelDrain();
        if (remainingMillis(round) <= 0) {
            expire(round);
            return false;
        }
        if (!drain) {
            const attempt = drain = { round };
            armDeadline(attempt);
            if (!ownsDrain(attempt)) return false;
            void waitForDrain(attempt);
        }
        return true;
    }

    function pagehide(event) {
        if (!config.flushOnPageHide) {
            detach(true);
            return;
        }
        const round = beginPageHide(event);
        if (closePromise || currentPageHide() !== round) return;
        if (!round.hasHooks && !slot?.inFlight.size) {
            cancelDrain();
            detach(true);
        } else {
            joinRound(round);
        }
    }

    async function closeAll() {
        removeEventListener('pagehide', pagehide);
        if (config.flushOnPageHide) removeEventListener('pageshow', pageshow, true);
        // A hook can call close() before the pagehide listener has returned from beginPageHide.
        const round = config.flushOnPageHide && currentPageHide();
        const draining = round && expiredRound !== round && (drain?.round === round || slot?.inFlight.size);
        cancelDrain();
        expiredRound = undefined;
        detach(false, draining ? round : undefined);
        const results = await Promise.allSettled([...closing]);
        const failure = results.find(result => result.status === 'rejected');
        if (failure) throw failure.reason;
    }

    return {
        exec(statements, transactional) {
            if (closePromise) return Promise.reject(makeClientError('io', null, 'SQLite database is closed.'));
            const round = config.flushOnPageHide && currentPageHide();
            const late = round && !joinRound(round);
            if (!slot) {
                let dead = false;
                let created;
                try {
                    created = openSession(config, () => {
                        dead = true;
                        if (slot?.session === created) slot = undefined;
                    });
                } catch (error) {
                    return Promise.reject(beforeDispatch(error));
                }
                if (dead) return created.exec(statements, Boolean(transactional));
                slot = { session: created, inFlight: new Set() };
                addEventListener('pagehide', pagehide);
                if (config.flushOnPageHide) addEventListener('pageshow', pageshow, true);
            }
            const active = slot;
            const promise = active.session.exec(statements, Boolean(transactional));
            active.inFlight.add(promise);
            const cleanup = () => {
                active.inFlight.delete(promise);
                if (late && !closePromise && slot === active && !active.inFlight.size && currentPageHide() === round) {
                    detach(true);
                }
            };
            promise.then(cleanup, cleanup);
            return promise;
        },
        close() {
            if (closePromise) return closePromise;
            let complete;
            closePromise = new Promise(resolve => { complete = resolve; });
            complete(closeAll());
            return closePromise;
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
