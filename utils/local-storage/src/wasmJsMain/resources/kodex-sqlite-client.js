const retryBudget = 2;
const attemptMillis = 2500;
const workerMillis = 6500;
const pageHideDrainMillis = 350;
const quietFailure = () => Error('Client local SQLite operation failed');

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
 * Worker session closes. Returning a Promise delays closing (within a bounded drain window)
 * until the hook and all in-flight SQLite queries settle.
 */
export function registerBeforePageHideFlush(handler) {
    if (typeof handler !== 'function') return () => {};
    const handlers = getSharedBeforePageHideHandlers();
    handlers.add(handler);
    return () => {
        handlers.delete(handler);
    };
}

function openWorker(schema, memory, partition) {
    const worker = new Worker(new URL('./kodex-sqlite.worker.js', import.meta.url), {type: 'module'});
    const pending = new Map();
    let seq = 0;
    let stopped = false;
    function stop() {
        if (stopped) return;
        stopped = true;
        worker.terminate();
        for (const done of pending.values()) done({ok: false});
    }
    worker.onerror = (event) => {
        event.preventDefault();
        stop();
    };
    worker.onmessage = ({data}) => pending.get(data.id)?.(data);
    function send(message, timeout = workerMillis) {
        if (stopped) return Promise.reject(quietFailure());
        return new Promise((resolve, reject) => {
            const id = ++seq;
            const timer = setTimeout(() => done({ok: false}), timeout);
            function done({ok, result}) {
                clearTimeout(timer);
                pending.delete(id);
                if (ok) resolve(result);
                else reject(quietFailure());
            }
            pending.set(id, done);
            try {
                worker.postMessage({id, ...message});
            } catch {
                done({ok: false});
            }
        });
    }
    const ready = send({type: 'initialize', schema, memory, partition});
    // The lock callback may start this worker before the first local request.
    ready.catch(() => stop());
    return {
        ready,
        query: (operation, args) => ready.then((persistent) =>
            send({type: 'query', operation, args}).then((rows) => ({
                rows,
                persistent: typeof persistent === 'boolean' ? persistent : null,
            })),
        ),
        async close(immediate = false) {
            if (!immediate) await send({type: 'close'}, 500).catch(() => {});
            stop();
        },
    };
}

export function createSqliteClient(schema, memory, partition = '', coordinate = true) {
    let session;
    let closed = false;
    let pageHideDrain = null;
    const inFlight = new Set();

    function trackQuery(promise) {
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
                // Allow a synchronous handler that schedules a microtask write to enqueue on this session.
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
        query(operation, args) {
            if (closed) return Promise.reject(quietFailure());
            if (!session) {
                session = openSession(schema, memory, partition, coordinate);
                addEventListener('pagehide', pagehide);
            }
            return trackQuery(session.query(operation, args));
        },
        close() {
            if (closed) return;
            closed = true;
            removeEventListener('pagehide', pagehide);
            const activeSession = session;
            session = undefined;
            if (pageHideDrain) {
                return pageHideDrain.then(() => activeSession?.close(false));
            }
            return activeSession?.close(false);
        },
    };
}

function openSession(schema, memory, partition, coordinate) {
    let channel;
    if (coordinate && !memory && navigator.locks && typeof BroadcastChannel === 'function') {
        try {
            channel = new BroadcastChannel(`kodex-local-sqlite-v1${partition}`);
        } catch {
            // A restrictive browser can expose the API without permitting use.
        }
    }
    if (!channel) return openWorker(schema, memory, partition);

    const tabId = globalThis.crypto?.randomUUID?.() ?? `${Date.now()}-${Math.random()}`;
    const abort = new AbortController();
    const pending = new Map();
    let seq = 0;
    let closed = false;
    let epoch;
    let worker;
    let release;
    let knownEpoch;

    function leaderReady(leader) {
        knownEpoch = leader;
        for (const request of pending.values()) {
            // Resend only where the old attempt targeted a different or unknown leader.
            if (request.epoch !== leader) request.retry();
        }
    }

    const lock = navigator.locks.request(`kodex-local-sqlite-leader-v1${partition}`, {
        mode: 'exclusive', signal: abort.signal,
    }, async () => {
        if (closed) return;
        const held = new Promise((resolve) => { release = resolve; });
        try {
            worker = openWorker(schema, false, partition);
            await worker.ready;
            if (closed) return;
            epoch = tabId;
            leaderReady(epoch);
            channel.postMessage({type: 'leader-ready', epoch});
            await held;
        } finally {
            await worker?.close(closed);
            worker = undefined;
            epoch = undefined;
        }
    }).catch(() => {
        if (!closed) void close(true);
    });

    function serve({id, senderId, operation, args}) {
        const respond = (payload) => {
            if (closed) return;
            if (senderId === tabId) pending.get(id)?.finish(payload);
            else channel.postMessage({type: 'rpc-res', id, targetId: senderId, ...payload});
        };
        worker.query(operation, args).then(
            ({rows, persistent}) => respond({ok: true, result: rows, persistent}),
            () => respond({ok: false}),
        );
    }

    channel.onmessage = ({data}) => {
        if (data?.type === 'leader-ready' && !epoch) leaderReady(data.epoch);
        if (data?.type === 'rpc-req' && epoch) serve(data);
        if (data?.type === 'rpc-res' && data.targetId === tabId) pending.get(data.id)?.finish(data);
    };

    async function close(immediate) {
        if (closed) return;
        closed = true;
        abort.abort();
        channel.close();
        for (const request of pending.values()) request.finish({ok: false});
        await worker?.close(immediate);
        release?.();
        // The lock's error handler may itself perform this cleanup.
    }

    return {
        query(operation, args) {
            if (closed) return Promise.reject(quietFailure());
            return new Promise((resolve, reject) => {
                const id = `${tabId}:${++seq}`;
                const message = {type: 'rpc-req', id, senderId: tabId, operation, args};
                let timer;
                let remaining = retryBudget;
                const request = {epoch: undefined, finish, retry};
                function finish({ok, result, persistent}) {
                    clearTimeout(timer);
                    pending.delete(id);
                    if (ok) {
                        resolve({
                            rows: result,
                            persistent: typeof persistent === 'boolean' ? persistent : null,
                        });
                    } else {
                        reject(quietFailure());
                    }
                }
                function retry() {
                    if (!remaining) return;
                    remaining--;
                    send();
                }
                function send() {
                    clearTimeout(timer);
                    request.epoch = knownEpoch;
                    timer = setTimeout(() => remaining ? retry() : finish({ok: false}), attemptMillis);
                    if (epoch) serve(message);
                    else channel.postMessage(message);
                }
                pending.set(id, request);
                send();
            });
        },
        async close(immediate) {
            await close(immediate);
            await lock;
        },
    };
}
