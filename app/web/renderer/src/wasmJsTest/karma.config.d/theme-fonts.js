(() => {
    const path = require('path');
    const webpack = require('webpack');
    const fonts = path.resolve(config.basePath, '../../../../app/web/theme/src/wasmJsMain/composeResources/font');
    config.files.push({pattern: `${fonts}/*.ttf`, included: false, served: true, watched: false});
    config.proxies ??= {};
    config.proxies['/composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/'] =
        `/absolute${fonts}/`;
    config.client ??= {};
    config.client.mocha = {...config.client.mocha, timeout: 30000};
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
})();
