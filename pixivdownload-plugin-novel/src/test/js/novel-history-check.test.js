'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {packetPage, observe} = require('../../../../pixivdownload-plugin-download-workbench/src/test/js/pixiv-packet-fixture');
const pages = ['pixiv-batch.html', 'pixiv-batch-alt.html'];

for (const page of pages) {
    test(page + ' shows novel history and errors returned by the backend for the selected Packet', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        const statuses = ['downloaded','skipped-downloaded','failed','held','cancelled'];
        const errors = [null,null,'pixiv.novel.fetch-failed',null,null];
        await observe(f, statuses.map((status, i) => ({key: {workType: 'novel', id: String(i + 1)},
            status, message: errors[i], presentation: {title: 'Novel ' + i}})));
        assert.deepEqual(Array.from(f.c.state.queue, row => row.status), ['completed','skipped','failed','paused','cancelled']);
        assert.equal(f.c.state.queue[2].failureCode, 'pixiv.novel.fetch-failed');
        assert.equal(f.c.state.queue[2].novelId, '3');
        assert.ok(f.writes.every(r => r.url.startsWith('/api/download/batches')));
    });
    test(page + ' preserves the server failure on novel retry', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        await observe(f, [{key: {workType: 'novel', id: '7'}, status: 'failed', message: 'pixiv.novel.fetch-failed'}],
            () => Response.json({error: 'credentials required'}, {status: 409}));
        const item = f.c.state.queue[0];
        assert.equal(await f.batch.packets.command('retry', item), false);
        assert.deepEqual(f.writes.at(-1).data, {workType: 'novel', id: '7'});
        assert.equal(f.writes.at(-1).url, '/api/download/batches/packet-7/items/retry');
        assert.equal(item.rawStatus, 'failed');
        assert.deepEqual(f.messages, ['credentials required']);
    });
}
