import sqlite3InitModule from './kodex-sqlite-runtime.js';

let database;
let operations;

async function initialize({schema, memory, partition}) {
    const sqlite = await sqlite3InitModule({
        print: () => {},
        printErr: () => {},
    });
    if (!memory) {
        let pool;
        try {
            pool = await sqlite.installOpfsSAHPoolVfs({
                name: 'kodex-local-sqlite',
                directory: `.kodex-local-sqlite-v1${partition}`,
                initialCapacity: 4,
            });
            database = new pool.OpfsSAHPoolDb('/client-state.db');
        } catch {
            // Safari private mode, an unavailable OPFS, or an uncoordinated tab holding the pool.
            try { pool?.pauseVfs(); } catch { /* The failed pool is not used. */ }
        }
    }
    const persistent = Boolean(database);
    database ??= new sqlite.oo1.DB(':memory:');
    database.exec('PRAGMA foreign_keys = ON');
    database.exec('BEGIN IMMEDIATE');
    try {
        const version = database.selectValue(schema.versionQuery);
        if (version === 0) {
            database.exec(schema.create);
            database.exec(schema.setVersion);
        } else if (version !== 1) {
            throw Error('Unsupported SQLite schema version');
        }
        database.exec('COMMIT');
    } catch (error) {
        database.exec('ROLLBACK');
        throw error;
    }
    operations = schema.operations;
    return persistent;
}

// Worker messages are processed in order, including during asynchronous SQLite initialization.
let queue = Promise.resolve();
self.onmessage = ({data: message}) => {
    queue = queue.then(async () => {
        const {id, type, operation, args} = message;
        try {
            let result;
            if (type === 'initialize') result = await initialize(message);
            else if (type === 'close') database?.close();
            else {
                if (!Object.hasOwn(operations, operation)) throw Error('Unknown client local storage operation');
                result = database.exec({
                    sql: operations[operation],
                    bind: args,
                    rowMode: 'array',
                    returnValue: 'resultRows',
                });
            }
            self.postMessage({id, ok: true, result});
        } catch {
            self.postMessage({id, ok: false});
        }
        if (type === 'close') self.close();
    });
};
