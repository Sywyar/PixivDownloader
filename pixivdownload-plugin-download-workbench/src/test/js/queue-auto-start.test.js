'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const {fixture, endpoint} = require('./packet-client-fixture');
const types = require('./batch-queue-types-fixture');
const {source, manifest, harness} = require('./schedule-sources-test-support');

function demo(f) {
    f.owners.set('demo', {packetSource: 'demo.ids', packetDefinition: rows => ({ids: rows.map(row => row.id)})});
}
const query = req => Object.fromEntries(new URL(req.url, 'http://localhost').searchParams);

test('an unknown queue type uses the active source contract and keeps legacy imports strict', async t => {
    const f = fixture();
    const initializer = `(() => ({descriptor: {contractVersion: 2, packetSource: 'source-a',
        packetDefinition: items => ({works: items.map(({id}) => ({id}))})}}))`;
    const {qt} = types.harness([types.manifest(1, [types.typeDescriptor()])], {'/modules/demo.js': {initializer}});
    await qt.bootstrap();
    f.window.PixivBatch.queueTypes = qt;
    const schema = {type: 'object', properties: {works: {type: 'array', maxItems: 3}}};
    const whole = source({frontend: null, inputSchemaJson: JSON.stringify(schema)});
    const list = source({frontend: null, publicationId: 12, activationToken: 'activation-b',
        inputSchemaJson: JSON.stringify({...schema, 'x-packet-items': {array: '/works', id: '/id', workType: 'work-a'}})});
    const sources = harness([manifest(1, [whole]), manifest(1, [whole]), manifest(2, [list]), manifest(3, [])], new Map());
    f.window.PixivBatch.scheduleSources = sources;
    t.after(() => { f.api.close(); sources.dispose(); qt.dispose(); });
    await f.mount();
    const items = ['101', '102'].map(id => ({kind: 'demo', id}));
    assert.equal(await f.api.enqueue(items), 1);
    const [first] = f.writes();
    assert.equal(first.payload.activationToken, 'activation-a');
    assert.deepEqual(first.payload.definition, {works: [{id: '101'}, {id: '102'}]});
    assert.equal(query(first).expectedItems, undefined);
    assert.equal(await f.api.enqueue(items, {manual: true}), 0);
    assert.equal(query(f.writes()[1]).expectedItems, '2');
    assert.equal(f.messages.at(-1).message, 'packet.legacy-unconfirmed');
    await sources.refresh(false);
    f.respond(() => Response.json({packet: {id: 'existing'}, added: 0, itemCount: 2}));
    const accepted = [];
    assert.equal(await f.api.enqueue(items, {onAccepted: p => accepted.push(p.id)}), 0);
    assert.deepEqual(accepted, ['existing']);
    assert.equal(f.writes()[2].payload.activationToken, 'activation-b');
    assert.equal(query(f.writes()[2]).expectedItems, '2');
    sources.dispose();
    assert.equal(await f.api.enqueue(items), 0);
    assert.equal(f.messages.at(-1).message, 'packet.incompatible');
    assert.equal(f.writes().length, 3);
});

for (const [idle, downloading] of [[false, false], [true, false], [false, true], [true, true]]) {
    test('enqueue lets the server apply the auto-start settings ' + idle + '/' + downloading, async () => {
        const f = fixture();
        f.state.settings.autoStartOnEnqueue = idle;
        f.state.settings.autoStartWhileDownloading = downloading;
        demo(f);
        await f.mount();
        assert.equal(await f.api.enqueue([{kind: 'demo', id: '42'}]), 1);
        // 是否开始下载由入队请求本身决定，不再另发开始命令。
        const [create, ...after] = f.writes();
        assert.equal(create.url.split('?')[0], endpoint + '/queue/enqueue');
        assert.deepEqual(create.payload.definition, {ids: ['42']});
        assert.deepEqual(query(create), {whenIdle: String(idle), whileDownloading: String(downloading),
            submissionId: 'submission-1', expectedItems: '1'});
        assert.deepEqual(after, []);
        f.api.close();
    });
}
test('manual enqueue only adds candidates under the caller submission id', async () => {
    const f = fixture();
    f.state.settings.autoStartOnEnqueue = true;
    f.state.settings.autoStartWhileDownloading = true;
    demo(f);
    await f.mount();
    const accepted = [];
    assert.equal(await f.api.enqueue([{kind: 'demo', id: '42'}], {manual: true, submissionId: 'legacy-1',
        onAccepted: packet => accepted.push(packet.id)}), 1);
    assert.equal(f.writes().length, 1);
    assert.deepEqual(query(f.writes()[0]), {whenIdle: 'false', whileDownloading: 'false',
        submissionId: 'legacy-1', expectedItems: '1'});
    assert.deepEqual(accepted, ['new-packet']);
    f.api.close();
});
test('rejects an empty success response as a missing receipt', async () => {
    const f = fixture();
    f.state.settings.autoStartOnEnqueue = true;
    demo(f);
    await f.mount();
    f.respond(() => Response.json({}));
    assert.equal(await f.api.enqueue([{kind: 'demo', id: '42'}]), 0);
    assert.equal(f.writes().length, 1);
    assert.equal(f.messages.at(-1).message, 'packet.missing-receipt');
    f.api.close();
});
for (const code of [401, 403, 409, 413, 503]) test('exposes a rejected receipt ' + code, async () => {
    const f = fixture();
    f.state.settings.autoStartOnEnqueue = true;
    demo(f);
    await f.mount();
    f.respond(() => Response.json({error: 'Rejected ' + code}, {status: code}));
    assert.equal(await f.api.enqueue([{kind: 'demo', id: '1'}]), 0);
    assert.equal(f.writes().length, 1);
    assert.equal(f.messages.at(-1).message, 'Rejected ' + code);
    assert.equal(f.state.queue.length, 0);
    f.api.close();
});
