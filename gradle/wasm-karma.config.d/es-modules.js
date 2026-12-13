(() => {
    const fs = require("fs");
    const path = require("path");
    const vm = require("vm");
    const moduleFramework = "kodex-wasm-es-modules";
    const projectRelPathEnvName = "KODEX_TB_PROJECT_REL_PATH";
    const testBalloonKeyPattern = /^TESTBALLOON_[A-Z0-9_]+$/;
    const patternListSeparator = "\u2B25";
    const internalElementSeparator = "\u2198";

    function findRepoRoot(startDir) {
        let current = path.resolve(startDir);
        while (true) {
            if (
                fs.existsSync(path.join(current, "settings.gradle.kts")) &&
                fs.existsSync(path.join(current, "gradle", "wasm-karma.config.d", "es-modules.js"))
            ) {
                return current;
            }
            const parent = path.dirname(current);
            if (parent === current) {
                throw new Error(
                    `Unable to locate Kodex repository root from Karma config directory: ${startDir}`
                );
            }
            current = parent;
        }
    }

    function isCustomSeparatorPrefix(firstChar) {
        return firstChar !== "*" && !/\p{L}/u.test(firstChar);
    }

    function validateTestBalloonPatternList(key, rawValue) {
        if (rawValue.length === 0) {
            return;
        }
        const patterns = rawValue.split(patternListSeparator);
        for (const pattern of patterns) {
            if (pattern.length === 0) {
                throw new Error(
                    `Invalid ${key}: empty pattern segment around U+2B25 separator`
                );
            }
            if (
                pattern.includes(internalElementSeparator) &&
                !pattern.startsWith(internalElementSeparator)
            ) {
                throw new Error(
                    `Invalid ${key}: unprefixed U+2198 is not a public TestBalloon selector syntax; ` +
                    `use '|' or declare an explicit leading non-letter, non-'*' separator`
                );
            }
            if (isCustomSeparatorPrefix(pattern[0]) && pattern.length === 1) {
                throw new Error(
                    `Invalid ${key}: custom separator prefix '${pattern[0]}' has an empty pattern body`
                );
            }
        }
    }

    function mergeTestBalloonParameters(karmaConfig) {
        const projectRelPath = process.env[projectRelPathEnvName];
        if (projectRelPath === undefined) {
            return;
        }
        if (typeof projectRelPath !== "string" || projectRelPath.trim().length === 0) {
            throw new Error(`${projectRelPathEnvName} must be a non-empty relative path`);
        }
        if (path.isAbsolute(projectRelPath) || /^[A-Za-z]:[\\/]/.test(projectRelPath)) {
            throw new Error(
                `${projectRelPathEnvName} must be relative to the repository root, got: ${projectRelPath}`
            );
        }

        const repoRoot = findRepoRoot(__dirname);
        const projectDir = path.resolve(repoRoot, projectRelPath);
        const normalizedRel = path.relative(repoRoot, projectDir);
        if (
            normalizedRel === ".." ||
            normalizedRel.startsWith(`..${path.sep}`) ||
            path.isAbsolute(normalizedRel)
        ) {
            throw new Error(
                `${projectRelPathEnvName} escapes repository root: ${projectRelPath}`
            );
        }

        const parametersFile = path.join(projectDir, "karma.config.d", "testBalloonParameters.js");
        let stat;
        try {
            stat = fs.lstatSync(parametersFile);
        } catch (error) {
            throw new Error(
                `Expected TestBalloon Karma parameters file is missing: ${parametersFile}`,
                { cause: error }
            );
        }
        if (!stat.isFile()) {
            throw new Error(
                `Expected TestBalloon Karma parameters path to be a regular file: ${parametersFile}`
            );
        }

        const scriptSource = fs.readFileSync(parametersFile, "utf8");
        const isolatedConfig = Object.create(null);
        const sandbox = Object.assign(Object.create(null), { config: isolatedConfig });
        try {
            const context = vm.createContext(sandbox, {
                codeGeneration: { strings: false, wasm: false },
            });
            vm.runInContext(scriptSource, context, {
                filename: parametersFile,
                timeout: 1000,
            });
        } catch (error) {
            throw new Error(
                `Failed to parse TestBalloon Karma parameters file ${parametersFile}: ${error.message}`,
                { cause: error }
            );
        }

        const isolatedClient = isolatedConfig.client;
        if (
            isolatedClient === null ||
            typeof isolatedClient !== "object" ||
            Array.isArray(isolatedClient)
        ) {
            throw new Error(
                `TestBalloon Karma parameters file did not populate config.client object: ${parametersFile}`
            );
        }
        const isolatedEnv = isolatedClient.env;
        if (
            isolatedEnv === null ||
            typeof isolatedEnv !== "object" ||
            Array.isArray(isolatedEnv)
        ) {
            throw new Error(
                `TestBalloon Karma parameters file did not populate config.client.env object: ${parametersFile}`
            );
        }

        const mergedEnv = Object.create(null);
        let mergedCount = 0;
        for (const key of Object.keys(isolatedEnv)) {
            if (!testBalloonKeyPattern.test(key)) {
                continue;
            }
            const value = isolatedEnv[key];
            if (typeof value !== "string") {
                throw new Error(
                    `TestBalloon Karma parameter ${key} must be a string in ${parametersFile}`
                );
            }
            if (
                key === "TESTBALLOON_INCLUDE_PATTERNS" ||
                key === "TESTBALLOON_EXCLUDE_PATTERNS"
            ) {
                validateTestBalloonPatternList(key, value);
            }
            mergedEnv[key] = value;
            mergedCount += 1;
        }
        if (mergedCount === 0) {
            throw new Error(
                `TestBalloon Karma parameters file contained no whitelisted TESTBALLOON_* keys: ${parametersFile}`
            );
        }

        karmaConfig.client = karmaConfig.client || {};
        karmaConfig.client.env = Object.assign({}, karmaConfig.client.env || {}, mergedEnv);
    }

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
    mergeTestBalloonParameters(config);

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
})();
