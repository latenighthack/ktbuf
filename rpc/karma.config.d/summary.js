// summary.js: records Karma's own result counts in build/rpc-karma-summary.json. The Gradle jsBrowserTest task compares
// them with the results Gradle recorded and fails on any mismatch, so a run whose results Gradle could not parse (a
// test-reporter crash, a disconnected browser) cannot pass as BUILD SUCCESSFUL with tests silently missing.
(function () {
    const fs = require('fs');
    const summaryFile = require('path').resolve(config.basePath, '../../../rpc-karma-summary.json');
    function KtbufSummaryReporter() {
        const counts = { success: 0, failed: 0, skipped: 0 };
        this.onSpecComplete = function (browser, result) {
            if (result.skipped || result.pending) counts.skipped++;
            else if (result.success) counts.success++;
            else counts.failed++;
        };
        this.onRunComplete = function (browsers, results) {
            fs.writeFileSync(summaryFile, JSON.stringify(Object.assign({}, counts, {
                error: !!results.error, disconnected: !!results.disconnected, exitCode: results.exitCode
            })));
        };
    }
    config.plugins = config.plugins || [];
    config.plugins.push({ 'reporter:ktbuf-summary': ['type', KtbufSummaryReporter] });
    config.set({ reporters: (config.reporters || []).concat(['ktbuf-summary']) });
})();
