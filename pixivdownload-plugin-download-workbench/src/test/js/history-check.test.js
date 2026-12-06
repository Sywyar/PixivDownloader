'use strict';

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const test = require('node:test');
const assert = require('node:assert/strict');
const root = path.resolve(__dirname, '../../../..');
function loadUserscript(file, respond, novel = false) {
    const source = fs.readFileSync(path.join(root, file), 'utf8');
    const name = novel ? 'checkNovelDownloaded' : 'checkDownloaded';
    const start = source.indexOf('    async function ' + name + '(');
    const end = source.indexOf('\n    }', start) + 6;
    const method = source.slice(start, end).trim();
    const context = {GM_xmlhttpRequest: respond, serverBase: 'http://localhost',
        CONFIG: {CHECK_DOWNLOADED_URL: 'http://localhost/api/downloaded'},
        getDownloadedCheckBase: () => 'http://localhost/api/downloaded', handleUnauthorized() {}, t: key => key};
    vm.createContext(context);
    vm.runInContext(method + '; this.check = ' + name + ';', context);
    return context.check;
}

const {packetPage} = require('./pixiv-packet-fixture');

test('delegates both work kinds to the selected backend history policy', async t => {
    const f = await packetPage();
    t.after(f.close);
    f.c.crypto = require('node:crypto').webcrypto;
    vm.runInContext(fs.readFileSync(path.resolve(__dirname,
        '../../main/resources/static/pixiv-batch-alt/alt-candidates.js'), 'utf8'), f.c);
    f.respond(() => Response.json({packet: {id: 'candidate-id'}, added: 2}));
    const items = [{kind: 'illust', id: '42'}, {kind: 'novel', novelId: '42', id: 'n42'}];
    for (const skipHistory of [true, false]) {
        Object.assign(f.c.state.settings, {skipHistory, verifyHistoryFiles: true, redownloadDeleted: true});
        assert.equal(await f.batch.packets.enqueue(items), 2);
        const request = f.writes.at(-1);
        assert.equal(request.method, 'POST');
        assert.equal(request.url.split('?')[0], '/api/download/batches/queue/enqueue');
        const {download, source} = request.data.definition;
        assert.equal(download.skipHistory, skipHistory);
        assert.equal(download.verifyFiles, true);
        assert.equal(download.redownloadDeleted, true);
        assert.deepEqual(source.works.map(work => [work.kind, work.id]), [['illust', '42'], ['novel', '42']]);
    }
    assert.equal(f.writes.length, 2);
});

for (const file of ['Pixiv 单作品图片下载器(Java后端版).user.js']) {
    test(file + '：历史检查失败不能降级成未下载', async () => {
        let respond = request => request.onload({status: 400});
        const check = loadUserscript(file, request => respond(request));
        assert.equal(await check(42, true), null);
        respond = request => request.onload({status: 200, responseText: '{"artworkId":42,"deleted":true}'});
        assert.equal((await check(42)).deleted, true);
        for (const status of [401, 403, 404, 503]) {
            respond = request => request.onload({status});
            await assert.rejects(() => check(42));
        }
        for (const responseText of ['{}', 'invalid json']) {
            respond = request => request.onload({status: 200, responseText});
            await assert.rejects(() => check(42));
        }
        for (const event of ['onerror', 'ontimeout']) {
            respond = request => request[event]();
            await assert.rejects(() => check(42));
        }
    });
}

for (const file of ['Pixiv 单作品图片下载器(Java后端版).user.js']) {
    test(file + '：小说判重保留软删除状态，异常响应中止下载', async () => {
        let response = {status: 200, responseText: '{"downloaded":false,"deleted":false}'};
        const check = loadUserscript(file, request => request.onload(response), true);
        assert.equal(await check(42), null);
        response.responseText = '{"downloaded":true,"deleted":true}';
        assert.equal((await check(42)).deleted, true);
        for (const status of [400, 401, 404, 503]) {
            response = {status};
            await assert.rejects(() => check(42));
        }
        for (const responseText of ['{}', 'invalid json']) {
            response = {status: 200, responseText};
            await assert.rejects(() => check(42));
        }
        for (const event of ['onerror', 'ontimeout']) {
            await assert.rejects(loadUserscript(file, request => request[event](), true)(42));
        }
    });
}

const {packetHarness, batchFiles} = require('./userscript-packet-fixture');
for (const file of batchFiles) {
    test(file + ' submits per-Packet history settings and surfaces rejection without direct work requests', async () => {
        let reject = false;
        const f = packetHarness(file, req => reject && req.method === 'POST'
            ? {status: 503, body: {error: 'History unavailable'}} : undefined);
        for (const skipHistory of [true, false]) {
            Object.assign(f.manager.globalSettings || f.manager, {skipHistory, redownloadDeleted: true});
            assert.equal(await f.manager.explicit([{id:'42', kind:'illust'}]), 1);
            const body = JSON.parse(f.requests.filter(req => req.method === 'POST').at(-1).data);
            assert.equal(body.definition.download.skipHistory, skipHistory);
            assert.equal(body.definition.download.redownloadDeleted, true);
        }
        reject = true;
        assert.equal(await f.manager.explicit([{id:'42', kind:'novel'}]), 0);
        assert.equal(f.ui.messages.at(-1).message, 'History unavailable');
        assert.ok(f.requests.filter(req => req.method === 'POST').every(req => new URL(req.url).pathname.endsWith('/api/download/batches/queue/enqueue')));
    });
}
