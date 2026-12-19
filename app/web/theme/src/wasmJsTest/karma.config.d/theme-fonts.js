(() => {
    const path = require('path');
    const resources = path.resolve(config.basePath, '../../../../app/web/theme/src/wasmJsMain/composeResources');
    const fonts = path.join(resources, 'font');
    const fontNotices = path.join(resources, 'files/fonts');
    config.files.push({pattern: `${fonts}/*.ttf`, included: false, served: true, watched: false});
    config.files.push({pattern: `${fontNotices}/*`, included: false, served: true, watched: false});
    config.proxies ??= {};
    config.proxies['/composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/'] =
        `/absolute${fonts}/`;
    config.proxies['/composeResources/io.github.stream29.kodex.app.ui.browser.resources/files/fonts/'] =
        `/absolute${fontNotices}/`;
    config.client ??= {};
    config.client.mocha = {...config.client.mocha, timeout: 30000};
})();
