const peerUrl = require('fs').readFileSync(require('path').resolve(config.basePath, '../../../transport-peer-url.txt'), 'utf8').trim();
const serverUrl = require('fs').readFileSync(require('path').resolve(config.basePath, '../../../strict-server-url.txt'), 'utf8').trim();
config.set({ client: Object.assign({}, config.client, {
    args: [peerUrl, serverUrl], mocha: Object.assign({}, config.client && config.client.mocha, { timeout: 10000 })
}) });
