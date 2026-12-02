'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {packetPage} = require('./pixiv-packet-fixture');
const pages = ['pixiv-batch.html', 'pixiv-batch-alt.html'];

for (const page of pages) {
    test(page + ' preserves acquisition mode and source username in mixed Packets', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        for (const [source, mode] of [[undefined, 'single-import'], ['user-novel', 'user'], ['series', 'series'],
            ['search-novel', 'search'], ['quick-fetch', 'quick'], ['single-import-novel', 'single-import']]) {
            const items = [{kind: 'illust', id: '42', pages: [2, 0]},
                {kind: 'novel', id: 'n42', mergeAfterSeriesId: 9}].map(item =>
                ({...item, source, username: 'reader', authorName: 'artist'}));
            assert.equal(await f.batch.packets.enqueue(items), 2, f.messages.join(' '));
            assert.deepEqual(f.writes.at(-1).data.definition.source.works, [
                {kind: 'illust', id: '42', acquisitionMode: mode, username: 'reader', pages: [2, 0]},
                {kind: 'novel', id: '42', acquisitionMode: mode, username: 'reader', mergeAfterSeriesId: '9'}
            ]);
            assert.equal(f.writes.at(-1).url, '/api/download/batches');
        }
    });
}
