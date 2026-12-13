(() => {
    const path = require('path');
    const assets = path.resolve(config.basePath, '../../../../utils/local-storage/build/sqlite/web');
    config.files.push({pattern: `${assets}/*`, included: false, served: true, watched: false});
    config.proxies ??= {};
    config.client ??= {};
    config.client.env ??= {};
    config.client.env.TESTBALLOON_REPORTING = 'GradleFilesWithNesting';
    for (const file of [
        'kodex-sqlite-client.js',
        'kodex-sqlite.worker.js',
        'kodex-sqlite-runtime.js',
        'sqlite3.wasm',
    ]) {
        config.proxies[`/${file}`] = `/absolute${assets}/${file}`;
    }
})();
