// 在官方 Workers 运行时里跑合并后的 dist/worker.js，GitHub 和 DeepSeek 由本机模拟，不访问外网。
// 用法：WORKERD=<workerd 路径> node scripts/workerd-e2e.mjs [DRY_RUN 的值，默认 true]
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHmac, generateKeyPairSync, randomUUID, verify } from 'node:crypto';
import { EventEmitter, once } from 'node:events';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { createInterface } from 'node:readline';
import { isDeepStrictEqual } from 'node:util';

const keys = generateKeyPairSync('rsa', { modulusLength: 2048 });
const pem = keys.privateKey.export({ type: 'pkcs1', format: 'pem' });
const vars = {
    OWNER_ID: '83223374', REPO_ID: '1089943605', REPO_NODE_ID: 'R_x', DEFAULT_BRANCH: 'master',
    WAITING_REMINDER_DAYS: '14', GITHUB_APP_CLIENT_ID: 'c', GITHUB_APP_PRIVATE_KEY: pem,
    GITHUB_WEBHOOK_SECRET: randomUUID(), PROJECT_TOKEN: randomUUID(), DEEPSEEK_API_KEY: randomUUID(),
    DRY_RUN: process.argv[2] ?? 'true',
};
const installationToken = randomUUID();
const dryRun = vars.DRY_RUN !== 'false';
const L = { bug: 'LA_kwDOQPc4Nc8AAAACO2bT0A', high: 'LA_kwDOQPc4Nc8AAAACmZLGGg', prog: 'LA_kwDOQPc4Nc8AAAACmZMgbw', wontfix: 'LA_kwDOQPc4Nc8AAAACO2bT-g' };
const hotfixTag = 'v1.15.3';
const hotfixPublishedAt = '2026-11-24T00:00:00Z';
const emptyIssues = { issues: { pageInfo: { hasNextPage: false }, nodes: [] } };
const failures = new Set();
const abort = new AbortController();
const events = new EventEmitter();
const mutations = [];
const writes = [];
let redirect = false, redirects = 0, aiRequests = 0, triage;
function fail(error) {
    failures.add(error);
    abort.abort(error);
}

const server = http.createServer(async (request, response) => {
    try {
        const chunks = [];
        for await (const chunk of request) chunks.push(chunk);
        let body;
        try { body = chunks.length ? JSON.parse(Buffer.concat(chunks)) : null; }
        catch { throw new Error('Invalid JSON sent to the mock'); }
        mock(request, response, body);
    } catch (error) {
        fail(error);
        response.destroy();
    }
});
server.on('error', fail);

function mock(request, response, body) {
    const send = (value, code = 200, headers = {}) => {
        response.writeHead(code, { 'content-type': 'application/json', ...headers });
        response.end(JSON.stringify(value));
    };
    const { url, headers } = request;
    const authorized = token => headers.authorization === `Bearer ${token}`;
    if (url === '/chat/completions') {
        assert.ok(headers.host === 'api.deepseek.com' && authorized(vars.DEEPSEEK_API_KEY), 'Unexpected AI endpoint or credentials');
        aiRequests++;
        return send({ choices: [{ message: { content: '{"labels":[1,2]}' } }] });
    }
    assert.ok(headers.host === 'api.github.com', 'Unexpected outbound host');
    if (url.startsWith('/app/installations')) {
        const [header, payload, signature] = (headers.authorization ?? '').slice(7).split('.');
        assert.ok(headers.authorization?.startsWith('Bearer ') && signature
            && verify('sha256', Buffer.from(`${header}.${payload}`), keys.publicKey, Buffer.from(signature, 'base64url')),
        'Invalid GitHub App signature');
        if (url === '/app/installations?per_page=100') return send([{ id: 42, account: { id: 83223374 } }]);
        assert.ok(url === '/app/installations/42/access_tokens' && isDeepStrictEqual(body.repository_ids, [1089943605]),
            'Unexpected installation or repository');
        return send({ token: installationToken }, 201);
    }
    assert.ok(url === '/graphql' && typeof body?.query === 'string', 'Unexpected GitHub request');
    const { query } = body;
    const board = /projectItems|addProjectV2ItemById|updateProjectV2ItemFieldValue/u.test(query);
    assert.ok(authorized(board ? vars.PROJECT_TOKEN : installationToken), 'Wrong GitHub credential scope');
    if (redirect) {
        redirects++;
        return send({}, 302, { location: 'https://evil.example/' });
    }
    if (query.startsWith('mutation')) {
        const operation = /\{(\w+)\(/u.exec(query)?.[1];
        assert.ok(!dryRun, 'Dry run sent a GraphQL mutation');
        mutations.push(operation);
        if (operation === 'addLabelsToLabelable') {
            assert.ok(isDeepStrictEqual(body.variables, { id: 'I', labels: [L.bug, L.high] }), 'Incorrect triage labels');
        }
        return send({ data: { addLabelsToLabelable: {}, updateProjectV2ItemFieldValue: {}, addProjectV2ItemById: { item: { id: 'IT' } } } });
    }
    const labels = { pageInfo: { hasNextPage: false }, nodes: [{ id: L.bug, name: 'bug' }, { id: L.high, name: 'priority: high' }, { id: L.wontfix, name: 'wontfix' }] };
    if (query.includes('labels:nodes(ids:$labels)')) return send({ data: { labels: [emptyIssues, emptyIssues], started: emptyIssues,
      repository: { releases: { nodes: [{ tagName: 'v1.15.2', isDraft: false, isPrerelease: false, publishedAt: '2026-11-23T00:00:00Z' }] } } } });
    if (query.includes('target{... on Commit{oid}')) return send({ data: { repository: { ref: {
      target: { oid: 'a'.repeat(40) }, r0: { status: 'BEHIND', behindBy: 1 },
    } } } });
    if (query.includes('nodes{messageBody}')) return send({ data: { repository: { ref: { compare: { status: 'AHEAD', commits: {
      pageInfo: { hasNextPage: false }, nodes: [{ messageBody: '- 完成 #668' }],
    } } } } } });
    if (query.includes('i668:issueOrPullRequest(number:668)')) return send({ data: { repository: { i668: { __typename: 'Issue', id: 'I668', number: 668,
      state: 'OPEN', labels: { nodes: [{ id: L.bug }] }, comments: { nodes: [] }, closures: { nodes: [] },
    } } } });
    if (query.includes('title body')) return send({ data: { issue: { id: 'I', number: 9, state: 'OPEN', title: 't', body: 'b', author: { __typename: 'User' }, labels: { nodes: [] }, repository: { labels } } } });
    if (query.includes('projectItems')) return send({
        data: {
            field: { options: ['47fc9ee4', '614b39e4'].map((id) => ({ id })) },
            issue: { id: 'I', number: 124, state: 'OPEN', stateReason: null, labels: { nodes: [{ id: L.prog }] }, projectItems: { nodes: [] } },
        },
    });
    throw new Error('Unexpected GitHub query');
}

const sensitive = [vars.GITHUB_WEBHOOK_SECRET, vars.PROJECT_TOKEN, vars.DEEPSEEK_API_KEY, installationToken,
    'PRIVATE KEY', 'Bearer ', ...pem.split('\n').filter(line => line.length === 64)];
function readLog(line) {
    if (sensitive.some(value => line.includes(value))) return fail(new Error('Credential material in workerd output'));
    // 不回显原文。workerd 可以直接写入 console 行，也可以用结构化日志包裹它。
    let entry;
    try {
        entry = JSON.parse(line);
        if (!entry.event && typeof entry.message === 'string') entry = JSON.parse(entry.message);
    } catch { return; } // Non-JSON runtime diagnostics.
    if (entry?.event === 'dry_run_write' || entry?.event === 'write_done') writes.push([entry.event, entry.action]);
    if (entry?.task === 'ai_triage' && ['task_finished', 'task_failed'].includes(entry.event)) {
        triage = entry;
        events.emit('triage');
    }
}

const signal = ms => AbortSignal.any([abort.signal, AbortSignal.timeout(ms)]);
async function waitFor(event, ms) {
    try { return await once(events, event, { signal: signal(ms) }); }
    catch (error) {
        if (abort.signal.aborted) throw abort.signal.reason;
        throw new Error(`Timed out waiting for workerd ${event}`, { cause: error });
    }
}
async function post(port, event, payload, status, expected, key = vars.GITHUB_WEBHOOK_SECRET) {
    const body = JSON.stringify({ repository: { id: 1089943605 }, ...payload });
    // 直连本次进程的环回端口，不经过环境代理，也不跟随重定向。
    const request = http.request({
        host: '127.0.0.1', port, path: '/webhook', method: 'POST', agent: false, signal: signal(30_000),
        headers: { 'x-github-event': event, 'x-github-delivery': randomUUID(),
            'x-hub-signature-256': 'sha256=' + createHmac('sha256', key).update(body).digest('hex') },
    });
    request.on('error', fail);
    const reply = once(request, 'response');
    request.end(body);
    const [response] = await reply;
    const chunks = [];
    for await (const chunk of response) chunks.push(chunk);
    const stage = payload.action ?? event;
    assert.equal(response.statusCode, status, `Unexpected ${stage} response status`);
    let data;
    try { data = JSON.parse(Buffer.concat(chunks)); }
    catch { throw new Error(`Invalid ${stage} response`); }
    assert.ok(isDeepStrictEqual(data, expected), `Unexpected ${stage} response`);
}

async function verifyWorker(port) {
    await post(port, 'ping', {}, 401, { ok: false, code: 'invalid_signature' }, 'invalid');
    await post(port, 'ping', {}, 200, { ok: true, task: 'ping' });
    const labeled = { action: 'labeled', issue: { number: 124, node_id: 'I' } };
    await post(port, 'issues', labeled, 200, { ok: true, task: 'sync_board', dryRun, result: { board: 'moved' } });
    await post(port, 'issues', { action: 'opened', issue: { number: 9, node_id: 'I' } }, 202,
        { ok: true, task: 'ai_triage', accepted: true });
    // HTTP 202 只说明已受理，等待 waitUntil 内任务的最终记录。
    if (!triage) await waitFor('triage', 30_000);
    assert.ok(triage.event === 'task_finished' && isDeepStrictEqual(triage.result,
        { issue: 9, result: 'labeled', labels: ['bug', 'priority: high'] }), 'Background triage did not label issue 9');
    assert.equal(aiRequests, 1);
    await post(port, 'release', { action: 'released', release: { tag_name: hotfixTag, published_at: hotfixPublishedAt,
        html_url: `https://github.com/example/repo/releases/tag/${hotfixTag}`, draft: false, prerelease: false } }, 200,
        { ok: true, task: 'release_closeout', dryRun, result: { tag: hotfixTag, issues: { 668: 'released' } } });
    redirect = true;
    await post(port, 'issues', labeled, 500, { ok: false, task: 'sync_board', code: 'github_rejected' });
    assert.equal(redirects, 1, 'Expected one rejected redirect');
    assert.ok(isDeepStrictEqual(mutations, dryRun ? [] : ['addProjectV2ItemById', 'updateProjectV2ItemFieldValue',
        'addLabelsToLabelable', 'updateIssue', 'addComment', 'closeIssue']), 'Unexpected GraphQL mutations');
}

let child, closed, stopping = false;
async function waitForClose(ms) {
    let timer;
    try {
        await Promise.race([closed, new Promise((_, reject) => {
            timer = setTimeout(() => reject(new Error('workerd did not close its process and pipes')), ms);
        })]);
    } finally { clearTimeout(timer); }
}

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'issue-worker-'));
try {
    fs.copyFileSync(new URL('../dist/worker.js', import.meta.url), path.join(dir, 'worker.js'));
    server.listen(0, '127.0.0.1');
    await once(server, 'listening', { signal: signal(10_000) });
    const config = path.join(dir, 'conf.capnp');
    fs.writeFileSync(config, `using Workerd = import "/workerd/workerd.capnp";
const config :Workerd.Config = (
    services = [ (name = "main", worker = .w), (name = "mock", external = (address = "127.0.0.1:${server.address().port}", http = ())) ],
    sockets = [ (name = "http", address = "127.0.0.1:0", http = (), service = "main") ]
);
const w :Workerd.Worker = (
    modules = [ (name = "worker", esModule = embed "worker.js") ],
    compatibilityDate = "2026-11-01", globalOutbound = "mock",
    bindings = [ ${Object.entries(vars).map(([k, v]) => `(name = "${k}", text = ${JSON.stringify(v)})`).join(', ')} ]
);`, { mode: 0o600 });
    child = spawn(process.env.WORKERD || 'workerd', ['serve', '--control-fd=3', config], {
        stdio: ['ignore', 'pipe', 'pipe', 'pipe'], windowsHide: true,
    });
    closed = new Promise(resolve => child.once('close', resolve));
    child.on('error', fail);
    child.once('exit', (status, reason) => {
        if (!stopping) fail(new Error(`workerd exited unexpectedly (${reason ?? status})`));
    });
    for (const stream of [child.stdout, child.stderr]) createInterface({ input: stream }).on('line', readLog).on('error', fail);
    createInterface({ input: child.stdio[3] }).on('error', fail).on('line', line => {
        let message;
        try { message = JSON.parse(line); }
        catch { return fail(new Error('Invalid workerd control message')); }
        if (message?.event === 'listen' && message.socket === 'http') events.emit('ready', message.port);
    });
    const [port] = await waitFor('ready', 10_000);
    assert.ok(Number.isInteger(port) && port > 0 && port <= 65535, 'Invalid workerd HTTP port');
    await verifyWorker(port);
} catch (error) {
    failures.add(error);
} finally {
    if (child) {
        try {
            if (child.pid && child.exitCode === null && child.signalCode === null) {
                stopping = true;
                assert.ok(child.kill(), 'Unable to terminate workerd');
            }
            await waitForClose(10_000);
        } catch (error) {
            failures.add(error);
            try {
                if (child.pid && child.exitCode === null && child.signalCode === null) child.kill('SIGKILL');
                await waitForClose(5_000);
            } catch (killError) { failures.add(killError); }
        }
    }
    if (server.listening) {
        try {
            const closed = once(server, 'close');
            server.close();
            server.closeAllConnections();
            await closed;
        } catch (error) { failures.add(error); }
    }
    try { fs.rmSync(dir, { recursive: true }); }
    catch (error) { failures.add(error); }
}
if (failures.size === 1) throw [...failures][0];
if (failures.size) throw new AggregateError(failures, 'Worker verification or cleanup failed');
assert.ok(isDeepStrictEqual(writes, ['add_to_board', 'move_on_board', 'add_labels', 'set_labels', 'comment', 'close']
    .map(action => [dryRun ? 'dry_run_write' : 'write_done', action])), 'Incomplete or unexpected write audit log');
console.log(`workerd passed (dryRun=${dryRun}, mutations=${mutations.length}, writes=${writes.length})`);
