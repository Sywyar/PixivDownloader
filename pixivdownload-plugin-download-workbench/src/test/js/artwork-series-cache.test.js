'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {packetPage} = require('./pixiv-packet-fixture');
const pages = ['pixiv-batch.html', 'pixiv-batch-alt.html'];

for (const page of pages) {
    test(page + ' submits one Packet for a series selection and leaves metadata discovery to its executor', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        const items = ['71', '72'].map(id => ({id, source: 'series', kind: 'illust', series: {
            seriesId: 17, seriesTitle: 'old title', seriesDescription: 'cached browser detail', seriesOrder: 3
        }}));
        assert.equal(await f.batch.packets.enqueue(items), 2);
        assert.equal(f.writes.length, 1);
        assert.deepEqual(f.writes[0].data.definition.source.works, [
            {kind: 'illust', id: '71', acquisitionMode: 'series'}, {kind: 'illust', id: '72', acquisitionMode: 'series'}
        ]);
        f.c.state.settings.fileNameTemplate = '{series_title}';
        assert.equal(await f.batch.packets.enqueue(items), 2);
        assert.equal(f.writes.length, 2);
        assert.notEqual(f.writes[0].data.definition.download.fileNameTemplate, f.writes[1].data.definition.download.fileNameTemplate);
        assert.ok(f.writes.every(r => r.url === '/api/download/batches'));
    });
}
