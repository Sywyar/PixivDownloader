'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {packetHarness, batchFiles, packetId, entry} = require('./userscript-packet-fixture');

const member = 'bbbbbbbb-2222-4222-8222-000000000002';

// 组号即首个成员包 ID；组内作品带所属成员包，响应附带被引用的成员包视图。
function groupReply(req) {
    const path = new URL(req.url).pathname;
    if (path.endsWith('/batches/groups')) return {body: {rows: [{id: packetId, autoGroup: true, packetCount: 2, name: 'Auto',
        sourceType: 'explicit-list', createdTime: 0, state: 'PAUSED', total: 2, completed: 0, skipped: 0, failed: 0,
        cancelled: 0, paused: 2, active: 0, pending: 0, completedByType: {}, canResume: true, codes: [], packet: null}],
        total: 1, paused: true, settings: {concurrency: 1, intervalMs: 0}}};
    if (path.endsWith('/groups/' + packetId + '/items')) return {body: {offset: 0, total: 2, offPageActiveWork: null,
        items: [{packetId, key: {workType: 'illust', id: '1'}, status: 'paused'},
            {packetId: member, key: {workType: 'illust', id: '2'}, status: 'paused'}],
        packets: [{...entry(), state: 'PAUSED', runIdentity: '11'}, {...entry(member), state: 'PAUSED', runIdentity: '12'}]}};
    return undefined;
}

// 旧版脚本的存储键：User Batch 按画师分键，其余脚本各用一个固定键。
function legacyKey(r, file) {
    if (file.includes('User Batch')) return 'pixiv_user_77_queue_v1';
    r.context.CONFIG.STORAGE_KEY = 'legacy-queue-key';
    return 'legacy-queue-key';
}

for (const file of batchFiles) {
    test(file + ' lists an auto-submitted group as one packet and routes actions to members or the group', async () => {
        const writes = [];
        const r = packetHarness(file, req => {
            if (req.method !== 'GET') writes.push(new URL(req.url).pathname);
            return groupReply(req);
        });
        r.mount();
        await r.manager.refresh();
        assert.deepEqual(Array.from(r.ui.rows, row => [row.id, row.packetId, row.runIdentity, row.removable]),
            [['1', packetId, '11', true], ['2', member, '12', true]]);
        assert.match(r.manager.pageControls.children[1].children[0].textContent, /^Auto · .* · packet\.group-count$/);
        assert.equal(await r.manager.removeFromQueue('2'), true);
        assert.ok(writes.includes('/api/download/batches/' + member + '/items/delete'));
        assert.equal(await r.manager.command('resume'), true);
        assert.ok(writes.includes('/api/download/batches/groups/' + packetId + '/resume'));
        r.events.get('pagehide')({});
    });

    test(file + ' imports the old GM queue only after the user asks and never auto-starts it', async () => {
        const submitted = [];
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname.endsWith('/queue/enqueue')) submitted.push({whenIdle: url.searchParams.get('whenIdle'),
                whileDownloading: url.searchParams.get('whileDownloading'), works: JSON.parse(req.data).definition.source.works});
            return undefined;
        });
        r.values.set('packetStartIdle', true);
        const key = legacyKey(r, file);
        r.values.set(key, JSON.stringify({queue: [{id: '5', kind: 'illust', status: 'idle'},
            {id: 'n6', kind: 'novel', status: 'failed'}, {id: '7', status: 'completed'}]}));
        r.mount();
        await r.manager.refresh();
        const {legacyImport} = r.manager.legacyControls;
        assert.equal(legacyImport.hidden, false);
        assert.deepEqual(submitted, [], '打开面板不导入');
        assert.equal(await r.manager.importLegacy(), true);
        assert.deepEqual(submitted, [{whenIdle: 'false', whileDownloading: 'false',
            works: [{kind: 'illust', id: '5'}, {kind: 'novel', id: '6'}]}]);
        assert.equal(r.values.has(key), false);
        assert.equal(legacyImport.hidden, true);
        r.events.get('pagehide')({});
    });

    test(file + ' reads and writes the queue-wide image delay through the download plugin', async () => {
        const pacingWrites = [], downloads = [];
        const r = packetHarness(file, req => {
            const url = new URL(req.url);
            if (url.pathname === '/api/batch/pacing') {
                if (req.method !== 'PUT') return {body: {imageDelayMs: 1500, pageDelayMs: null}};
                if (r.values.get('reject-pacing')) return {status: 400, body: {error: 'pacing rejected'}};
                pacingWrites.push(JSON.parse(req.data));
                return {status: 204};
            }
            if (url.pathname.endsWith('/queue/enqueue')) downloads.push(JSON.parse(req.data).definition.download);
            return undefined;
        });
        r.mount();
        await r.manager.refresh();
        await r.manager.refresh();
        await new Promise(resolve => setImmediate(resolve));
        assert.equal(r.requests.filter(req => new URL(req.url).pathname === '/api/batch/pacing').length, 1, '同一服务器只读取一次');
        assert.equal(Number(r.ui.elements.imageDelay.value), 1500);
        assert.equal(r.manager.getImageDelayMs(), 1500);
        await r.manager.saveImageDelay(1500);
        assert.deepEqual(pacingWrites, [], '与后端相同时不提交');
        await r.manager.saveImageDelay(2000);
        assert.deepEqual(pacingWrites, [{imageDelayMs: 2000}], '只提交图片间隔，不覆盖翻页间隔');
        r.values.set('reject-pacing', true);
        await r.manager.saveImageDelay(3000);
        assert.equal(r.manager.getImageDelayMs(), 2000, '写入失败后恢复后端的值');
        assert.equal(await r.manager.explicit([{kind: 'illust', id: '5'}]), 1);
        assert.equal(downloads.length, 1);
        assert.equal('imageDelayMs' in downloads[0], false, '图片间隔对整个队列生效，不随包保存');
        assert.equal('verifyAfterUpload' in downloads[0], false, '上传后校验归存储设置');
        r.events.get('pagehide')({});
    });

    test(file + ' keeps the old GM queue when discarding is cancelled', async () => {
        const r = packetHarness(file);
        const key = legacyKey(r, file);
        r.values.set(key, JSON.stringify({queue: [{id: '5', status: 'idle'}]}));
        r.mount();
        await r.manager.refresh();
        r.context.confirm = () => false;
        assert.equal(await r.manager.discardLegacy(), false);
        assert.equal(r.values.has(key), true);
        r.context.confirm = () => true;
        assert.equal(await r.manager.discardLegacy(), true);
        assert.equal(r.values.has(key), false);
        assert.equal(r.manager.legacyControls.legacyImport.hidden, true);
        r.events.get('pagehide')({});
    });
}

test('User Batch merges every artist\'s old GM queue into one import from any artist page', async () => {
    const submitted = [];
    const r = packetHarness(batchFiles[1], req => {
        const url = new URL(req.url);
        if (url.pathname.endsWith('/queue/enqueue')) submitted.push({submissionId: url.searchParams.get('submissionId'),
            works: JSON.parse(req.data).definition.source.works});
        return undefined;
    });
    r.manager.userId = '99';
    r.values.set('pixiv_user_12_queue_v1', JSON.stringify({queue: [{id: '5', status: 'idle'}, {id: '6', status: 'completed'}]}));
    r.values.set('pixiv_user_34_queue_v1', JSON.stringify({queue: [{id: 'n7', kind: 'novel', status: 'failed'}]}));
    r.values.set('pixiv_user_56_queue_v1', JSON.stringify({queue: []}));
    r.values.set('pixiv_user_batch_kind', 'novel');
    r.mount();
    await r.manager.refresh();
    const {legacyImport} = r.manager.legacyControls;
    assert.equal(legacyImport.hidden, false, '当前画师没有旧队列时，也提示其他画师的旧队列');
    const legacy = r.manager.legacyQueue();
    assert.deepEqual([Array.from(legacy.keys), legacy.total], [['pixiv_user_12_queue_v1', 'pixiv_user_34_queue_v1'], 3]);
    assert.equal(await r.manager.importLegacy(), true);
    assert.deepEqual(submitted.map(entry => entry.works), [[{kind: 'illust', id: '5'}, {kind: 'novel', id: '7'}]]);
    assert.deepEqual(Array.from(r.values.keys()).filter(key => key.startsWith('pixiv_user_')),
        ['pixiv_user_56_queue_v1', 'pixiv_user_batch_kind'], '只删除已提示的旧队列，空队列和设置保留');
    assert.equal(legacyImport.hidden, true);
    r.events.get('pagehide')({});
});
