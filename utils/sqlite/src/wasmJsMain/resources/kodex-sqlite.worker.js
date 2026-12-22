import sqlite3InitModule from './kodex-sqlite-runtime.js';

const SQLITE_CORRUPT = 11;
const SQLITE_FULL = 13;
const SQLITE_CONSTRAINT = 19;
const SQLITE_NOTADB = 26;
const FATAL_ERROR = Symbol('sqliteFatalError');

const textDecoder = new TextDecoder('utf-8');
const textEncoder = new TextEncoder();

let sqlite;
let pool;
let database;
let persistent = false;
let terminated = false;

function makeFatalError(cause) {
    return { [FATAL_ERROR]: true, cause };
}

function isFatalError(error) {
    return Boolean(error && typeof error === 'object' && error[FATAL_ERROR] === true);
}

function isInAutocommitMode() {
    const dbPtr = database?.pointer;
    const getAutocommit = sqlite?.capi?.sqlite3_get_autocommit;
    if (!dbPtr || typeof getAutocommit !== 'function') return null;
    try {
        return getAutocommit(dbPtr) !== 0;
    } catch {
        return null;
    }
}

function cleanupResources() {
    try { database?.close(); } catch { /* ignore */ }
    database = undefined;
    try { pool?.pauseVfs(); } catch { /* ignore */ }
    pool = undefined;
    persistent = false;
}

function classifyError(error) {
    if (
        error &&
        typeof error === 'object' &&
        typeof error.kind === 'string' &&
        typeof error.message === 'string'
    ) {
        return {
            kind: error.kind,
            sqliteCode: typeof error.sqliteCode === 'number' ? error.sqliteCode : null,
            message: error.message,
        };
    }
    const sqliteCode = typeof error?.resultCode === 'number'
        ? error.resultCode
        : (typeof error?.sqliteCode === 'number' ? error.sqliteCode : null);
    const primary = sqliteCode !== null ? (sqliteCode & 0xFF) : null;
    let kind = 'io';
    if (primary === SQLITE_CONSTRAINT) kind = 'constraint';
    else if (primary === SQLITE_FULL) kind = 'storage_full';
    else if (primary === SQLITE_CORRUPT || primary === SQLITE_NOTADB) kind = 'corrupt';
    const message = error instanceof Error
        ? error.message
        : (typeof error === 'string' ? error : 'SQLite operation failed.');
    return { kind, sqliteCode, message };
}

function makeDbError(fallbackCode) {
    const capi = sqlite.capi;
    const dbPtr = database?.pointer;
    const extended = dbPtr ? capi.sqlite3_extended_errcode(dbPtr) : fallbackCode;
    const code = typeof extended === 'number' && extended > 0 ? extended : fallbackCode;
    const message = dbPtr ? capi.sqlite3_errmsg(dbPtr) : `SQLite error ${code}`;
    return classifyError({ resultCode: code, message });
}

function resolveMigrationPlan(currentVersion, schema) {
    if (currentVersion === schema.version) return [];
    if (currentVersion <= 0 || currentVersion > schema.version) return null;
    const byFrom = new Map();
    for (const migration of schema.migrations ?? []) {
        byFrom.set(migration.fromVersion, migration);
    }
    const plan = [];
    let cursor = currentVersion;
    while (cursor < schema.version) {
        const step = byFrom.get(cursor);
        if (!step || step.toVersion <= cursor || step.toVersion > schema.version) return null;
        plan.push(step);
        cursor = step.toVersion;
    }
    return plan;
}

function execNoParams(sql) {
    database.exec(sql);
}

function readSingleInt(sql) {
    const value = database.selectValue(sql);
    return typeof value === 'bigint' ? Number(value) : Number(value);
}

function openAndInitializeOnce(config) {
    database = pool
        ? new pool.OpfsSAHPoolDb(`/${config.name}.db`)
        : new sqlite.oo1.DB(':memory:');
    persistent = Boolean(pool);
    try {
        execNoParams('PRAGMA busy_timeout = 5000');
        const preTxVersion = readSingleInt('PRAGMA user_version');
        if (preTxVersion === 0 && config.incrementalVacuum) {
            execNoParams('PRAGMA auto_vacuum = INCREMENTAL');
            if (readSingleInt('PRAGMA auto_vacuum') !== 2) {
                execNoParams('VACUUM');
            }
            const autoVacuum = readSingleInt('PRAGMA auto_vacuum');
            if (autoVacuum !== 2) {
                throw {
                    kind: 'io',
                    sqliteCode: null,
                    message: `Failed to enable PRAGMA auto_vacuum = INCREMENTAL (got ${autoVacuum}).`,
                };
            }
        }
        execNoParams('PRAGMA foreign_keys = ON');
        if (config.durabilityPolicy === 'normal') {
            execNoParams('PRAGMA synchronous = NORMAL');
            execNoParams('PRAGMA temp_store = MEMORY');
        } else {
            execNoParams('PRAGMA synchronous = FULL');
        }
        if (preTxVersion !== 0) {
            // Surface header/root-page corruption immediately on open.
            readSingleInt('SELECT count(*) FROM sqlite_master');
        }
        execNoParams('BEGIN IMMEDIATE');
        let inTx = true;
        try {
            const currentVersion = readSingleInt('PRAGMA user_version');
            if (currentVersion === 0) {
                for (const stmt of config.schema.createStatements) {
                    execNoParams(stmt);
                }
                execNoParams(`PRAGMA user_version = ${config.schema.version}`);
            } else if (currentVersion !== config.schema.version) {
                const plan = resolveMigrationPlan(currentVersion, config.schema);
                if (!plan) {
                    throw {
                        kind: 'version_mismatch',
                        sqliteCode: null,
                        message: `Unsupported SQLite schema version ${currentVersion}; expected ${config.schema.version}.`,
                    };
                }
                for (const migration of plan) {
                    for (const stmt of migration.statements) {
                        execNoParams(stmt);
                    }
                }
                execNoParams(`PRAGMA user_version = ${config.schema.version}`);
            }
            execNoParams('COMMIT');
            inTx = false;
        } catch (err) {
            if (inTx) {
                try { execNoParams('ROLLBACK'); } catch { /* ignore */ }
            }
            throw err;
        }
    } catch (err) {
        try { database?.close(); } catch { /* ignore */ }
        database = undefined;
        throw err;
    }
}

async function initialize(config) {
    sqlite = await sqlite3InitModule({
        print: () => {},
        printErr: () => {},
    });
    pool = undefined;
    if (!config.memory) {
        const vfsName = config.poolDirectory.startsWith('.kodex-local-sqlite-v1')
            ? 'kodex-local-sqlite'
            : 'kodex-sqlite';
        try {
            pool = await sqlite.installOpfsSAHPoolVfs({
                name: vfsName,
                directory: config.poolDirectory,
                initialCapacity: 4,
            });
        } catch {
            // Only VFS installation failure (Safari private mode, unavailable OPFS, etc.)
            // falls back to :memory:. Database/schema errors are never silently downgraded.
            try { pool?.pauseVfs(); } catch { /* ignore */ }
            pool = undefined;
        }
    }

    let rebuilt = false;
    while (true) {
        try {
            openAndInitializeOnce(config);
            return persistent;
        } catch (err) {
            const info = classifyError(err);
            const isRebuildable = info.kind === 'corrupt' || info.kind === 'version_mismatch';
            if (!rebuilt && config.recoveryPolicy === 'rebuild' && pool && isRebuildable) {
                rebuilt = true;
                try { database?.close(); } catch { /* ignore */ }
                database = undefined;
                await pool.wipeFiles();
                continue;
            }
            if (info.kind === 'version_mismatch') {
                throw { kind: 'io', sqliteCode: null, message: info.message };
            }
            throw info;
        }
    }
}

function executeSingleStatement({ sql, params, expectRows }) {
    const capi = sqlite.capi;
    const wasm = sqlite.wasm;
    const stmt = database.prepare(sql);
    try {
        const stmtPtr = stmt.pointer;
        const paramList = Array.isArray(params) ? params : [];
        const expectedCount = capi.sqlite3_bind_parameter_count(stmtPtr);
        if (expectedCount !== paramList.length) {
            throw {
                kind: 'io',
                sqliteCode: null,
                message: `SQL positional parameter count mismatch: statement expects ${expectedCount}, got ${paramList.length}.`,
            };
        }
        for (let i = 0; i < paramList.length; i++) {
            const bindIndex = i + 1;
            const value = paramList[i];
            if (value === null || value === undefined) {
                // sqlite3_bind_null returns void/undefined in sqlite-wasm; do not check === SQLITE_OK.
                capi.sqlite3_bind_null(stmtPtr, bindIndex);
            } else if (typeof value === 'bigint') {
                const rc = capi.sqlite3_bind_int64(stmtPtr, bindIndex, value);
                if (rc !== capi.SQLITE_OK) throw makeDbError(rc);
            } else if (typeof value === 'number') {
                if (Number.isNaN(value)) {
                    throw { kind: 'io', sqliteCode: null, message: 'SQLite Float64 binding does not accept NaN.' };
                }
                const normalized = Object.is(value, -0) ? 0 : value;
                const rc = capi.sqlite3_bind_double(stmtPtr, bindIndex, normalized);
                if (rc !== capi.SQLITE_OK) throw makeDbError(rc);
            } else if (typeof value === 'string') {
                const bytes = textEncoder.encode(value);
                const ptr = wasm.alloc(Math.max(1, bytes.byteLength));
                try {
                    if (bytes.byteLength > 0) wasm.heap8u().set(bytes, ptr);
                    const rc = capi.sqlite3_bind_text(stmtPtr, bindIndex, ptr, bytes.byteLength, capi.SQLITE_TRANSIENT);
                    if (rc !== capi.SQLITE_OK) throw makeDbError(rc);
                } finally {
                    wasm.dealloc(ptr);
                }
            } else if (value instanceof Uint8Array || ArrayBuffer.isView(value)) {
                const bytes = value instanceof Uint8Array
                    ? value
                    : new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
                const ptr = wasm.alloc(Math.max(1, bytes.byteLength));
                try {
                    if (bytes.byteLength > 0) wasm.heap8u().set(bytes, ptr);
                    const rc = capi.sqlite3_bind_blob(stmtPtr, bindIndex, ptr, bytes.byteLength, capi.SQLITE_TRANSIENT);
                    if (rc !== capi.SQLITE_OK) throw makeDbError(rc);
                } finally {
                    wasm.dealloc(ptr);
                }
            } else {
                throw { kind: 'io', sqliteCode: null, message: `Unsupported SQLite bind value type: ${typeof value}` };
            }
        }

        const rows = [];
        const colCount = expectRows ? capi.sqlite3_column_count(stmtPtr) : 0;
        let rc;
        while ((rc = capi.sqlite3_step(stmtPtr)) === capi.SQLITE_ROW) {
            if (!expectRows) continue;
            const row = new Array(colCount);
            for (let col = 0; col < colCount; col++) {
                const colType = capi.sqlite3_column_type(stmtPtr, col);
                if (colType === capi.SQLITE_NULL) {
                    row[col] = null;
                } else if (colType === capi.SQLITE_INTEGER) {
                    row[col] = capi.sqlite3_column_int64(stmtPtr, col);
                } else if (colType === capi.SQLITE_FLOAT) {
                    const d = capi.sqlite3_column_double(stmtPtr, col);
                    row[col] = Object.is(d, -0) ? 0 : d;
                } else if (colType === capi.SQLITE_TEXT) {
                    const len = capi.sqlite3_column_bytes(stmtPtr, col);
                    if (len === 0) {
                        row[col] = '';
                    } else {
                        const ptr = capi.sqlite3_column_blob(stmtPtr, col);
                        const copy = wasm.heap8u().slice(ptr, ptr + len);
                        row[col] = textDecoder.decode(copy);
                    }
                } else if (colType === capi.SQLITE_BLOB) {
                    const len = capi.sqlite3_column_bytes(stmtPtr, col);
                    if (len === 0) {
                        row[col] = new Uint8Array(0);
                    } else {
                        const ptr = capi.sqlite3_column_blob(stmtPtr, col);
                        row[col] = wasm.heap8u().slice(ptr, ptr + len);
                    }
                } else {
                    row[col] = null;
                }
            }
            rows.push(row);
        }
        if (rc !== capi.SQLITE_DONE) {
            throw makeDbError(rc);
        }
        return expectRows ? rows : [];
    } finally {
        stmt.finalize();
    }
}

function execBatch(statements, transactional) {
    if (terminated || !database || !database.pointer) {
        throw makeFatalError({ kind: 'io', sqliteCode: null, message: 'SQLite database is not initialized.' });
    }
    const list = Array.isArray(statements) ? statements : [];
    if (list.length === 0) return [];
    if (!transactional) {
        try {
            return list.map(executeSingleStatement);
        } catch (err) {
            if (isInAutocommitMode() === null) {
                throw makeFatalError(err);
            }
            throw err;
        }
    }
    let inTx = false;
    try {
        execNoParams('BEGIN IMMEDIATE');
        inTx = true;
        const results = list.map(executeSingleStatement);
        execNoParams('COMMIT');
        inTx = false;
        return results;
    } catch (err) {
        if (inTx) {
            const autocommit = isInAutocommitMode();
            if (autocommit === true) {
                // SQLite already rolled back the transaction automatically; handle remains usable.
                throw err;
            }
            if (autocommit === false) {
                try {
                    execNoParams('ROLLBACK');
                } catch {
                    // Verify autocommit state below before deciding whether handle is still usable.
                }
                if (isInAutocommitMode() === true) {
                    throw err;
                }
            }
            // Unknown transaction state or broken handle: tear down worker fatally without downgrading.
            throw makeFatalError(err);
        }
        if (isInAutocommitMode() === null) {
            throw makeFatalError(err);
        }
        throw err;
    }
}

// Worker messages are processed in strict FIFO order, including during async initialization.
let queue = Promise.resolve();
self.onmessage = ({ data: message }) => {
    queue = queue.then(async () => {
        if (terminated || !message || typeof message !== 'object') return;
        const { id, type } = message;
        let shouldClose = false;
        try {
            let result;
            if (type === 'initialize') {
                result = await initialize(message.config);
            } else if (type === 'close') {
                cleanupResources();
                terminated = true;
                shouldClose = true;
                result = null;
            } else if (type === 'exec') {
                result = execBatch(message.statements, Boolean(message.transactional));
            } else {
                throw { kind: 'io', sqliteCode: null, message: `Unknown worker message type: ${type}` };
            }
            self.postMessage({ id, ok: true, result });
        } catch (error) {
            const fatal = type === 'initialize' || isFatalError(error);
            const cause = isFatalError(error) ? error.cause : error;
            if (fatal) {
                cleanupResources();
                terminated = true;
                shouldClose = true;
                self.postMessage({ id, ok: false, error: classifyError(cause), fatal: true });
            } else {
                self.postMessage({ id, ok: false, error: classifyError(cause) });
            }
        }
        if (shouldClose) self.close();
    });
};
