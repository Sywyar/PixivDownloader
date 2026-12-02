'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {packetPage, observe} = require('./pixiv-packet-fixture');
const pages = ['pixiv-batch.html', 'pixiv-batch-alt.html'];

for (const page of pages) {
    for (const [value, remember] of [['DEFAULT_NAME', false], ['TRUNCATE', true], ['CANCEL', false], [null, false]]) {
        test(page + ' sends path choice ' + value + ' for the selected work and run', async t => {
            const f = await packetPage(page);
            t.after(f.close);
            const key = {workType: 'novel', id: '9'};
            await observe(f, [{key, status: 'paused', message: 'DOWNLOAD_PATH_ACTION_REQUIRED'}]);
            f.c.window.PixivFeedback = {choose: async options => {
                assert.deepEqual(Array.from(options.choices, c => c.value), ['TRUNCATE','DEFAULT_NAME','CANCEL']);
                assert.equal(options.signal.aborted, false);
                return value ? {value, remember} : null;
            }};
            const row = f.c.state.queue[0];
            assert.equal(await f.batch.packets.command('resolve', row), !!value);
            const posts = f.writes.filter(r => r.method === 'POST');
            assert.equal(posts.length, value ? 1 : 0);
            if (value) {
                assert.equal(posts[0].url, '/api/download/batches/packet-7/resolve');
                assert.deepEqual(posts[0].data, {workType: 'novel', workId: '9', expectedRun: 3,
                    reasonCode: 'DOWNLOAD_PATH_ACTION_REQUIRED', userAction: value, rememberForRun: remember});
            }
            assert.equal(row.rawStatus, 'paused');
        });
    }
    test(page + ' releases the path prompt on pagehide and discards a late choice', async t => {
        const f = await packetPage(page);
        t.after(f.close);
        await observe(f, [{key: {workType: 'illust', id: '9'}, status: 'paused', message: 'DOWNLOAD_PATH_ACTION_REQUIRED'}]);
        let signal, done;
        f.c.window.PixivFeedback = {choose: options => {
            signal = options.signal;
            return new Promise(resolve => { done = resolve; });
        }};
        const pending = f.batch.packets.command('resolve', f.c.state.queue[0]);
        f.c.window.dispatchEvent({type: 'pagehide'});
        assert.ok(signal.aborted);
        done({value: 'TRUNCATE', remember: true});
        assert.equal(await pending, false);
        assert.deepEqual(f.writes.filter(r => r.method !== 'GET'), []);
    });
}
