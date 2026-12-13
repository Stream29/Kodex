"use strict";

const crypto = require("crypto");
const fs = require("fs");
const os = require("os");
const path = require("path");

const EXECUTE_WRAPPED_SYMBOL = Symbol("kodexShardExecuteWrapped");
const ILLEGAL_XML_CHARS_RE = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\uFFFE\uFFFF]/g;
const NON_SAFE_FILENAME_CHARS_RE = /[^A-Za-z0-9._-]/g;

function sanitizeXmlString(value) {
    if (value == null) {
        return "";
    }
    return String(value).replace(ILLEGAL_XML_CHARS_RE, "");
}

function escapeXmlAttr(value) {
    return sanitizeXmlString(value)
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;")
        .replace(/"/g, "&quot;")
        .replace(/'/g, "&apos;");
}

function escapeXmlText(value) {
    return sanitizeXmlString(value)
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;");
}

function formatSuiteClassname(rootNodeName, suiteParts) {
    const root = typeof rootNodeName === "string" && rootNodeName.trim().length > 0
        ? rootNodeName.trim()
        : "wasmJsBrowserTest";
    const joined = Array.isArray(suiteParts)
        ? suiteParts
            .map((part) => (part == null ? "" : String(part).trim()))
            .filter((part) => part.length > 0)
            .join(" ")
        : "";
    if (!joined) {
        return root;
    }
    return `${root}.${joined.replace(/ /g, ".")}`;
}

function formatLeafName(result) {
    if (!result || result.description == null) {
        return "";
    }
    return String(result.description).trim();
}

function deriveSuiteShortName(rootNodeName, classname) {
    const prefix = `${rootNodeName}.`;
    if (classname.startsWith(prefix) && classname.length > prefix.length) {
        return classname.slice(prefix.length);
    }
    return classname;
}

function buildSuiteXmlFilename(shardId, rootNodeName, classname, usedFilenames) {
    const shortName = deriveSuiteShortName(rootNodeName, classname);
    let sanitized = shortName
        .replace(NON_SAFE_FILENAME_CHARS_RE, "_")
        .replace(/^_+|_+$/g, "");
    if (!sanitized) {
        sanitized = "suite";
    }
    let truncated = false;
    if (sanitized.length > 140) {
        sanitized = sanitized.slice(0, 140);
        truncated = true;
    }
    const shortHash = crypto.createHash("sha256").update(classname, "utf8").digest("hex").slice(0, 8);
    let candidate = truncated
        ? `TEST-shard-${shardId}-${sanitized}-${shortHash}.xml`
        : `TEST-shard-${shardId}-${sanitized}.xml`;
    if (usedFilenames.has(candidate)) {
        candidate = `TEST-shard-${shardId}-${sanitized}-${shortHash}.xml`;
    }
    let collisionIndex = 1;
    while (usedFilenames.has(candidate)) {
        candidate = `TEST-shard-${shardId}-${sanitized}-${shortHash}-${collisionIndex}.xml`;
        collisionIndex += 1;
    }
    usedFilenames.add(candidate);
    return candidate;
}

function formatDurationSeconds(durationMs) {
    const safeMs = typeof durationMs === "number" && Number.isFinite(durationMs) && durationMs >= 0
        ? durationMs
        : 0;
    return (safeMs / 1000).toFixed(3);
}

function buildSuiteXml(suiteRecord, hostname, timestampIso) {
    const lines = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        `<testsuite name="${escapeXmlAttr(suiteRecord.classname)}"` +
            ` tests="${suiteRecord.cases.length}"` +
            ` skipped="${suiteRecord.skippedCount}"` +
            ` failures="${suiteRecord.failedCount}"` +
            ` errors="0"` +
            ` timestamp="${escapeXmlAttr(timestampIso)}"` +
            ` hostname="${escapeXmlAttr(hostname)}"` +
            ` time="${formatDurationSeconds(suiteRecord.outerDurationMs)}">`,
        "  <properties/>",
    ];

    for (const testCase of suiteRecord.cases) {
        const caseAttrs =
            `name="${escapeXmlAttr(testCase.name)}"` +
            ` classname="${escapeXmlAttr(testCase.classname)}"` +
            ` time="${formatDurationSeconds(testCase.outerDurationMs)}"`;
        if (testCase.skipped) {
            lines.push(`  <testcase ${caseAttrs}>`);
            lines.push("    <skipped/>");
            lines.push("  </testcase>");
        } else if (!testCase.success) {
            const detail = testCase.log && testCase.log.length > 0
                ? testCase.log.join("\n\n")
                : "Test failed without error log.";
            const firstLine = detail.split(/\r?\n/, 1)[0] || "Test failed";
            lines.push(`  <testcase ${caseAttrs}>`);
            lines.push(`    <failure message="${escapeXmlAttr(firstLine)}">${escapeXmlText(detail)}</failure>`);
            lines.push("  </testcase>");
        } else {
            lines.push(`  <testcase ${caseAttrs}/>`);
        }
    }

    lines.push("  <system-out><![CDATA[]]></system-out>");
    lines.push("  <system-err><![CDATA[]]></system-err>");
    lines.push("</testsuite>");
    return `${lines.join("\n")}\n`;
}

function clearExistingJunitXml(outputDir) {
    if (!outputDir || !fs.existsSync(outputDir)) {
        return;
    }
    for (const entry of fs.readdirSync(outputDir)) {
        if (entry.startsWith("TEST-") && entry.endsWith(".xml")) {
            fs.rmSync(path.join(outputDir, entry), { force: true });
        }
    }
}

function writeFileAtomically(filePath, content) {
    fs.mkdirSync(path.dirname(filePath), { recursive: true });
    const tempPath = `${filePath}.tmp-${process.pid}-${Date.now()}`;
    fs.writeFileSync(tempPath, content, "utf8");
    fs.renameSync(tempPath, filePath);
}

function KodexShardJunitReporter(config, formatError) {
    const reporterConfig = (config && config.kodexShardReporter) || {};
    const runId = String(reporterConfig.runId || process.env.KODEX_SHARD_RUN_ID || "run-unknown");
    const shardId = Number(reporterConfig.shardId || process.env.KODEX_SHARD_ID || 1);
    const shardCount = Number(reporterConfig.shardCount || 1);
    const rootNodeName = String(reporterConfig.rootNodeName || "wasmJsBrowserTest");
    const outputDir = reporterConfig.outputDir ? path.resolve(String(reporterConfig.outputDir)) : null;
    const summaryFile = reporterConfig.summaryFile ? path.resolve(String(reporterConfig.summaryFile)) : null;
    const expectedSuites = Array.isArray(reporterConfig.expectedSuites)
        ? reporterConfig.expectedSuites.map(String)
        : [];
    const injectDuplicateExecute =
        reporterConfig.injectDuplicateExecute === true ||
        process.env.KODEX_SHARD_INJECT_DUPLICATE_EXECUTE === "1";

    const safeFormatError = typeof formatError === "function"
        ? (entry) => formatError(entry)
        : (entry) => (entry instanceof Error ? (entry.stack || entry.message) : String(entry));

    const runStartMs = Date.now();
    let runEndMs = null;
    let firstBrowserStartMs = null;
    let firstSpecOuterStartMs = null;
    let lastSpecOuterEndMs = null;

    let registeredBrowserId = null;
    let browserRegisterCount = 0;
    let executeAttempt = 0;
    let browserStartCount = 0;
    let runCompleteSeen = false;
    let disconnected = false;
    let runError = false;
    let karmaExitCode = null;
    let finalized = false;
    let hasFailure = false;

    const violations = [];
    const browserErrors = [];
    const specs = [];
    const specOccurrences = new Map();

    function recordViolation(code, message, browserId) {
        const entry = {
            code,
            runId,
            shardId,
            attempt: executeAttempt,
            browserId: browserId == null ? null : String(browserId),
            message,
            timestampMs: Date.now(),
        };
        violations.push(entry);
        process.stderr.write(`[kodex-shard-${shardId}] VIOLATION ${code}: ${message}\n`);
    }

    function installExecuteGate(browser) {
        if (!browser || typeof browser.execute !== "function" || browser[EXECUTE_WRAPPED_SYMBOL]) {
            return;
        }
        const originalExecute = browser.execute;
        Object.defineProperty(browser, EXECUTE_WRAPPED_SYMBOL, {
            value: true,
            enumerable: false,
            configurable: false,
        });
        browser.execute = function kodexGatedExecute() {
            executeAttempt += 1;
            const currentAttempt = executeAttempt;
            if (currentAttempt > 1) {
                recordViolation(
                    "DUPLICATE_EXECUTE",
                    `Duplicate browser.execute() blocked for runId=${runId}, shardId=${shardId}, attempt=${currentAttempt}`,
                    browser.id
                );
                return undefined;
            }
            const result = originalExecute.apply(this, arguments);
            if (injectDuplicateExecute) {
                // Opt-in negative control: inject a second execute() before any spec completes.
                this.execute();
            }
            return result;
        };
    }

    this.onRunStart = function onRunStart() {
        // State is initialized per Karma server lifecycle; nothing to reset here because
        // a second run inside the same singleRun shard process must not erase attempt counts.
    };

    this.onBrowserRegister = function onBrowserRegister(browser) {
        const browserId = browser && browser.id != null ? String(browser.id) : null;
        browserRegisterCount += 1;
        if (registeredBrowserId === null) {
            registeredBrowserId = browserId;
        } else if (browserId !== registeredBrowserId) {
            recordViolation(
                "EXTRA_BROWSER_REGISTER",
                `Unexpected additional browser registered for runId=${runId}, shardId=${shardId}: ` +
                    `expected=${registeredBrowserId}, actual=${browserId}`,
                browserId
            );
        } else {
            recordViolation(
                "DUPLICATE_BROWSER_REGISTER",
                `Browser re-registered after disconnect for runId=${runId}, shardId=${shardId}: browserId=${browserId}`,
                browserId
            );
        }
        installExecuteGate(browser);
    };

    this.onBrowserStart = function onBrowserStart(browser) {
        const browserId = browser && browser.id != null ? String(browser.id) : null;
        browserStartCount += 1;
        if (firstBrowserStartMs === null) {
            firstBrowserStartMs = Date.now();
        }
        if (browserStartCount > 1) {
            recordViolation(
                "DUPLICATE_BROWSER_START",
                `Browser started test execution more than once for runId=${runId}, shardId=${shardId}: ` +
                    `startCount=${browserStartCount}`,
                browserId
            );
        }
    };

    this.onBrowserError = function onBrowserError(browser, error) {
        const formatted = safeFormatError(error).trim();
        const entry = {
            browserId: browser && browser.id != null ? String(browser.id) : null,
            message: formatted,
            timestampMs: Date.now(),
        };
        browserErrors.push(entry);
        process.stderr.write(`[kodex-shard-${shardId}] BROWSER ERROR: ${formatted}\n`);
    };

    this.onSpecComplete = function onSpecComplete(browser, result) {
        if (!result) {
            return;
        }
        const outerEndMs = typeof result.endTime === "number" && Number.isFinite(result.endTime)
            ? result.endTime
            : Date.now();
        const timeMs = typeof result.time === "number" && Number.isFinite(result.time) && result.time >= 0
            ? result.time
            : 0;
        const outerStartMs = typeof result.startTime === "number" && Number.isFinite(result.startTime)
            ? result.startTime
            : Math.max(0, outerEndMs - timeMs);
        const outerDurationMs = Math.max(0, outerEndMs - outerStartMs);

        if (firstSpecOuterStartMs === null || outerStartMs < firstSpecOuterStartMs) {
            firstSpecOuterStartMs = outerStartMs;
        }
        if (lastSpecOuterEndMs === null || outerEndMs > lastSpecOuterEndMs) {
            lastSpecOuterEndMs = outerEndMs;
        }

        const classname = formatSuiteClassname(rootNodeName, result.suite);
        const name = formatLeafName(result);
        const specKey = `${classname}\t${name}`;
        const occurrence = (specOccurrences.get(specKey) || 0) + 1;
        specOccurrences.set(specKey, occurrence);
        if (occurrence > 1) {
            recordViolation(
                "DUPLICATE_SPEC_IN_SHARD",
                `Spec executed ${occurrence} times in shard ${shardId}: ${classname} / ${name}`,
                browser && browser.id
            );
        }

        const formattedLogs = Array.isArray(result.log)
            ? result.log.map((entry) => safeFormatError(entry).trim()).filter(Boolean)
            : [];
        const skipped = result.skipped === true;
        const success = !skipped && result.success === true;

        if (!success && !skipped) {
            process.stderr.write(
                `[kodex-shard-${shardId}] FAILED ${classname} :: ${name}\n` +
                (formattedLogs.length > 0 ? `${formattedLogs.join("\n")}\n` : "")
            );
        }

        specs.push({
            classname,
            name,
            suiteParts: Array.isArray(result.suite) ? result.suite.map(String) : [],
            success,
            skipped,
            outerStartMs,
            outerEndMs,
            outerDurationMs,
            timeMs,
            attempt: executeAttempt,
            log: formattedLogs,
        });
    };

    function finalizeOutputs() {
        if (finalized) {
            return;
        }
        finalized = true;
        if (runEndMs === null) {
            runEndMs = Date.now();
        }

        const passedCount = specs.filter((spec) => spec.success && !spec.skipped).length;
        const failedCount = specs.filter((spec) => !spec.success && !spec.skipped).length;
        const skippedCount = specs.filter((spec) => spec.skipped).length;

        if (executeAttempt === 0) {
            recordViolation(
                "NO_EXECUTE",
                `No browser.execute() occurred for runId=${runId}, shardId=${shardId}`,
                registeredBrowserId
            );
        }
        if (!runCompleteSeen) {
            recordViolation(
                "INCOMPLETE_RUN",
                `Karma exited before onRunComplete for runId=${runId}, shardId=${shardId}`,
                registeredBrowserId
            );
        }
        if (disconnected) {
            recordViolation(
                "BROWSER_DISCONNECTED",
                `Browser disconnected during execution for runId=${runId}, shardId=${shardId}`,
                registeredBrowserId
            );
        }

        const gatePassed =
            violations.length === 0 &&
            browserErrors.length === 0 &&
            runCompleteSeen &&
            !disconnected &&
            !runError &&
            executeAttempt === 1 &&
            browserRegisterCount === 1 &&
            browserStartCount === 1;

        hasFailure =
            !gatePassed ||
            failedCount > 0 ||
            skippedCount > 0 ||
            specs.length === 0 ||
            (karmaExitCode !== null && karmaExitCode !== 0);

        const suitesByClassname = new Map();
        for (const spec of specs) {
            let group = suitesByClassname.get(spec.classname);
            if (!group) {
                group = {
                    classname: spec.classname,
                    shortName: deriveSuiteShortName(rootNodeName, spec.classname),
                    cases: [],
                    failedCount: 0,
                    skippedCount: 0,
                    firstOuterStartMs: spec.outerStartMs,
                    lastOuterEndMs: spec.outerEndMs,
                    sumCaseOuterDurationMs: 0,
                };
                suitesByClassname.set(spec.classname, group);
            }
            group.cases.push(spec);
            if (spec.skipped) {
                group.skippedCount += 1;
            } else if (!spec.success) {
                group.failedCount += 1;
            }
            if (spec.outerStartMs < group.firstOuterStartMs) {
                group.firstOuterStartMs = spec.outerStartMs;
            }
            if (spec.outerEndMs > group.lastOuterEndMs) {
                group.lastOuterEndMs = spec.outerEndMs;
            }
            group.sumCaseOuterDurationMs += spec.outerDurationMs;
        }

        const sortedSuites = Array.from(suitesByClassname.values()).sort((a, b) =>
            a.classname.localeCompare(b.classname)
        );
        const hostname = os.hostname();
        const timestampIso = new Date(runStartMs).toISOString();
        const usedFilenames = new Set();

        if (outputDir) {
            fs.mkdirSync(outputDir, { recursive: true });
            clearExistingJunitXml(outputDir);
        }

        const suiteSummaries = [];
        for (const suiteRecord of sortedSuites) {
            const spanMs = Math.max(0, suiteRecord.lastOuterEndMs - suiteRecord.firstOuterStartMs);
            suiteRecord.outerDurationMs = Math.max(spanMs, suiteRecord.sumCaseOuterDurationMs);
            let xmlFileName = null;
            if (outputDir && gatePassed) {
                xmlFileName = buildSuiteXmlFilename(shardId, rootNodeName, suiteRecord.classname, usedFilenames);
                const xmlContent = buildSuiteXml(suiteRecord, hostname, timestampIso);
                writeFileAtomically(path.join(outputDir, xmlFileName), xmlContent);
            }
            suiteSummaries.push({
                classname: suiteRecord.classname,
                shortName: suiteRecord.shortName,
                caseCount: suiteRecord.cases.length,
                failedCount: suiteRecord.failedCount,
                skippedCount: suiteRecord.skippedCount,
                outerDurationMs: suiteRecord.outerDurationMs,
                sumCaseOuterDurationMs: suiteRecord.sumCaseOuterDurationMs,
                firstOuterStartMs: suiteRecord.firstOuterStartMs,
                lastOuterEndMs: suiteRecord.lastOuterEndMs,
                xmlFile: xmlFileName,
            });
        }

        const summary = {
            schemaVersion: 1,
            runId,
            shardId,
            shardCount,
            passed: !hasFailure,
            gatePassed,
            status: hasFailure ? "failed" : "passed",
            timingModel: "outer_mocha_wrapper",
            timingNote:
                "Recorded timestamps reflect outer Karma/Mocha wrapper timing (result.startTime/result.endTime and Karma shard run bounds), not TestBalloon internal action time.",
            runStartMs,
            runEndMs,
            runDurationMs: Math.max(0, runEndMs - runStartMs),
            firstBrowserStartMs,
            firstSpecOuterStartMs,
            lastSpecOuterEndMs,
            attempts: executeAttempt,
            browserRegisterCount,
            browserStartCount,
            registeredBrowserId,
            runCompleteSeen,
            disconnected,
            runError,
            karmaExitCode,
            executedCount: specs.length,
            passedCount,
            failedCount,
            skippedCount,
            expectedSuites,
            violations,
            browserErrors,
            suites: suiteSummaries,
            cases: specs.map((spec) => ({
                classname: spec.classname,
                name: spec.name,
                success: spec.success,
                skipped: spec.skipped,
                outerStartMs: spec.outerStartMs,
                outerEndMs: spec.outerEndMs,
                outerDurationMs: spec.outerDurationMs,
                timeMs: spec.timeMs,
                attempt: spec.attempt,
            })),
        };

        if (summaryFile) {
            writeFileAtomically(summaryFile, `${JSON.stringify(summary, null, 2)}\n`);
        }
    }

    this.onRunComplete = function onRunComplete(browsers, results) {
        runCompleteSeen = true;
        runEndMs = Date.now();
        if (results) {
            disconnected = Boolean(results.disconnected);
            runError = Boolean(results.error);
            if (typeof results.exitCode === "number") {
                karmaExitCode = results.exitCode;
            }
        }
        finalizeOutputs();
    };

    this.onExit = function onExit(done) {
        finalizeOutputs();
        if (typeof done === "function") {
            done(hasFailure ? 1 : 0);
        }
    };
}

KodexShardJunitReporter.$inject = ["config", "formatError"];

const plugin = {
    "reporter:kodex-shard-junit": ["type", KodexShardJunitReporter],
};

Object.defineProperty(plugin, "_internals", {
    value: {
        KodexShardJunitReporter,
        formatSuiteClassname,
        formatLeafName,
        deriveSuiteShortName,
        buildSuiteXmlFilename,
        escapeXmlAttr,
        escapeXmlText,
        buildSuiteXml,
    },
    enumerable: false,
});

module.exports = plugin;
