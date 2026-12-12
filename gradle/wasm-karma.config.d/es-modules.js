const fs = require("fs");
const moduleFramework = "kodex-wasm-es-modules";
config.failOnEmptyTestSuite = true;
// Real-clock browser tests (such as the 92s quiet-SSE observation in CloudBrowserApplicationTest)
// remain silent longer than Karma's 30s default browserNoActivityTimeout.
config.browserNoActivityTimeout = 180000;
// Do not let a browser reconnect to a different Gradle invocation's test server.
config.port = 0;
if (config.browsers.includes("ChromeHeadless")) {
    // Use an isolated DevTools port and a deterministic WebGL backend for ComposeViewport.
    config.customLaunchers.KodexChromeHeadless = {
        base: "Chrome",
        flags: [
            "--headless", "--disable-dev-shm-usage", "--remote-debugging-port=0",
            "--use-gl=angle", "--use-angle=swiftshader", "--enable-unsafe-swiftshader",
        ],
    };
    config.browsers = config.browsers.map(browser =>
        browser === "ChromeHeadless" ? "KodexChromeHeadless" : browser
    );
}
if (fs.existsSync(config.basePath + "/kotlin/composeResources")) {
    config.files.push({
        pattern: config.basePath + "/kotlin/composeResources/**/*",
        watched: false,
        included: false,
        served: true,
    });
    config.proxies = {
        ...config.proxies,
        "/composeResources/": "/base/kotlin/composeResources/",
    };
}
function loadWebpackAsModules(configuration) {
    const controller = configuration.__karmaWebpackController;
    controller.webpackOptions.output.publicPath = `/absolute${controller.outputPath}/`;
    for (const file of configuration.files) {
        const preprocessors = configuration.preprocessors[file.pattern] || [];
        if (preprocessors.includes("webpack") ||
            /[/\\]_karma_webpack_[^/\\]+[/\\](commons|runtime)\.js$/.test(file.pattern)) {
            file.type = "module";
        }
    }
}
loadWebpackAsModules.$inject = ["config"];
config.plugins.push({
    [`framework:${moduleFramework}`]: ["factory", loadWebpackAsModules]
});
config.frameworks.push(moduleFramework);
