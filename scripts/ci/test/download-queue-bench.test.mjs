import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import test from 'node:test';
import path from 'node:path';
import {TOOL_REPO_ROOT, HARNESS_DIR} from '../../../tools/download-queue-bench/lib/servers.mjs';

test('压测候选包经快照提交，分页和 SSE 计数使用同一份作品状态', {timeout: 12000}, async t => {
    const child = spawn(process.execPath, [path.join(HARNESS_DIR, 'server.mjs'), TOOL_REPO_ROOT, '0'], {windowsHide: true});
    t.after(async () => { if (child.exitCode == null && child.signalCode == null) { const stopped = once(child, 'exit'); child.kill(); await stopped; } });
    const [line] = await once(child.stdout, 'data');
    const base = 'http://127.0.0.1:' + String(line).match(/ on (\d+)/)[1];
    const api = base + '/api/download/batches';
    const post = (url, body) => fetch(url, {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)});
    const keys = ['1', '2', '3'].map(id => ({workType: 'illust', id}));
    await post(base + '/__config', {imageMs: 8, eventMs: 4, pages: 1});
    const request = {name: 'bench', sourceType: 'explicit-list',
        definition: {source: {works: keys.map(key => ({kind: key.workType, id: key.id}))}}};
    const receipt = await (await post(api + '/queue/enqueue', request)).json();
    assert.equal(receipt.added, 3);
    const packet = receipt.packet;
    const list = async query => (await fetch(api + query)).json();
    assert.equal((await list('')).total, 0);
    assert.deepEqual((await list('?finishedLast=true')).packets, [packet]);
    assert.equal((await list('/groups')).total, 0);
    assert.deepEqual((await list('/groups?finishedLast=true')).rows, [{id: packet.id, autoGroup: false, packetCount: 1, packet}]);
    assert.deepEqual((await list('/' + packet.id + '/items')).candidateWorks, keys);
    assert.deepEqual((await list('/' + packet.id + '/items?offset=1&limit=1')).candidateWorks, [keys[1]]);
    assert.deepEqual((await (await post(api + '/queue/membership', {keys: [keys[0]]})).json()).matches,
        [{key: keys[0], packet: packet.id, candidate: true}]);
    assert.equal((await post(api + '/queue/submit', {candidates: []})).status, 409);
    assert.equal((await post(api + '/queue/submit', {candidates: [{id: packet.id, revision: packet.candidateRevision}]})).status, 204);
    const deadline = Date.now() + 5000;
    let summary;
    do {
        summary = await list('');
        if (summary.packets[0].completed) break;
        await new Promise(resolve => setTimeout(resolve, 20));
    } while (Date.now() < deadline);
    assert.equal(summary.packets[0].completed, 1);
    const sorted = await list('/' + packet.id + '/items?finishedLast=true&offset=0&limit=3');
    assert.deepEqual(sorted.items.map(row => row.key.id), ['2', '3', '1']);
    assert.deepEqual((await list('/' + packet.id + '/items?offset=0&limit=1')).items[0].key, keys[0]);
    assert.ok((await (await fetch(base + '/__counters')).json()).sseEvents > 0);
    await post(base + '/__reset', {});
    const direct = await (await post(api, request)).json();
    assert.equal(direct.state, 'QUEUED');
    assert.deepEqual((await list('')).packets, [direct]);
});
