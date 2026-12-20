(() => {
    const path = require('path');
    const webpack = require('webpack');

    // Karma loads webpack chunks as classic scripts; replace the Node-only dead branch
    // `const importMeta = import.meta;` emitted by kotlinx-io so Chrome can parse the bundle.
    if (config.webpack) {
        config.webpack.plugins = config.webpack.plugins || [];
        config.webpack.plugins.push({
            apply(compiler) {
                compiler.hooks.compilation.tap('KodexKarmaImportMetaPatch', (compilation) => {
                    compilation.hooks.processAssets.tap(
                        {
                            name: 'KodexKarmaImportMetaPatch',
                            stage: webpack.Compilation.PROCESS_ASSETS_STAGE_OPTIMIZE,
                        },
                        (assets) => {
                            for (const name of Object.keys(assets)) {
                                if (!name.endsWith('.js')) continue;
                                const src = assets[name].source().toString();
                                if (src.includes('const importMeta = import.meta;')) {
                                    assets[name] = new webpack.sources.RawSource(
                                        src.replaceAll(
                                            'const importMeta = import.meta;',
                                            'const importMeta = { url: "" };',
                                        ),
                                    );
                                }
                            }
                        },
                    );
                });
            },
        });
    }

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
