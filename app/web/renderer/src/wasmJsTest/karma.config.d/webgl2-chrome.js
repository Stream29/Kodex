// Use base: "Chrome" (never ChromeHeadless, which appends --disable-gpu and
// leaves canvas.getContext("webgl2") === null). Required for ComposeViewport
// browser integration tests on local macOS and CI.
config.set({
    browsers: ["KodexWebGlChromeHeadless"],
    customLaunchers: {
        KodexWebGlChromeHeadless: {
            base: "Chrome",
            flags: [
                "--headless",
                "--disable-dev-shm-usage",
                "--remote-debugging-port=0",
                "--use-gl=angle",
                "--use-angle=swiftshader",
                "--enable-unsafe-swiftshader",
            ],
        },
    },
});
