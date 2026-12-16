// Serve the engine as data. Never execute it as part of the Karma page.
(() => {
    const file = 'kotlin/kodex-mermaid.js';
    config.files.push({ pattern: file, included: false, served: true, watched: false });
    config.proxies ??= {};
    config.proxies['/kodex-mermaid.js'] = `/base/${file}`;
    config.client ??= {};
    config.client.env ??= {};
    config.client.env.TESTBALLOON_REPORTING ??= 'GradleFilesWithNesting';
})();
