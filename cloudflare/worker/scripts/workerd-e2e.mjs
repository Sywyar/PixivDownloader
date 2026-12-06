// 在官方 Workers 运行时里跑合并后的 dist/worker.js，GitHub 和 DeepSeek 由本机模拟，不访问外网。
// 用法：WORKERD=<workerd 路径> node scripts/workerd-e2e.mjs [DRY_RUN 的值，默认 true]
import http from 'node:http'; import fs from 'node:fs'; import os from 'node:os'; import path from 'node:path'; import { spawn } from 'node:child_process'; import { createHmac, generateKeyPairSync, createPublicKey, verify } from 'node:crypto';
import assert from 'node:assert/strict';
const SECRET = 'e2e-secret';
const keys = generateKeyPairSync('rsa', { modulusLength: 2048 }); const pem = keys.privateKey.export({ type: 'pkcs1', format: 'pem' });
const seen = []; let mode = 'ok';
const L = { bug: 'LA_kwDOQPc4Nc8AAAACO2bT0A', high: 'LA_kwDOQPc4Nc8AAAACmZLGGg', prog: 'LA_kwDOQPc4Nc8AAAACmZMgbw', fixed: 'LA_kwDOQPc4Nc8AAAACmZN7ow', wontfix: 'LA_kwDOQPc4Nc8AAAACO2bT-g' };
const hotfixTag = 'v1.15.3';
const hotfixPublishedAt = '2026-11-24T00:00:00Z';
const emptyIssues = { issues: { pageInfo: { hasNextPage: false }, nodes: [] } };
const server = http.createServer((q, s) => { const c = []; q.on('data', (x) => c.push(x)); q.on('end', () => {
  const body = c.length ? JSON.parse(Buffer.concat(c)) : null; seen.push({ host: q.headers.host, path: q.url, method: q.method, auth: q.headers.authorization, body });
  const j = (v, code = 200, h = {}) => { s.writeHead(code, { 'content-type': 'application/json', ...h }); s.end(JSON.stringify(v)); };
  if (mode === 'redirect') return j({}, 302, { location: 'https://evil.example/' });
  if (q.url.includes('/chat/completions')) return j({ choices: [{ message: { content: '{"labels":[1,2]}' } }] });
  if (q.url.startsWith('/app/installations?')) { const [h, p, g] = q.headers.authorization.slice(7).split('.');
    const ok = verify('sha256', Buffer.from(`${h}.${p}`), keys.publicKey, Buffer.from(g, 'base64url')); return ok ? j([{ id: 42, account: { id: 83223374 } }]) : j({}, 401); }
  if (q.url.endsWith('/access_tokens')) return j({ token: 'inst' }, 201);
  const query = body.query; const labels = { pageInfo: { hasNextPage: false }, nodes: [{ id: L.bug, name: 'bug' }, { id: L.high, name: 'priority: high' }, { id: L.wontfix, name: 'wontfix' }] };
  if (query.startsWith('mutation')) return j({ data: { addLabelsToLabelable: {}, updateProjectV2ItemFieldValue: {}, addProjectV2ItemById: { item: { id: 'IT' } } } });
  if (query.includes('labels:nodes(ids:$labels)')) return j({ data: { labels: [emptyIssues, emptyIssues], started: emptyIssues,
    repository: { releases: { nodes: [{ tagName: 'v1.15.2', isDraft: false, isPrerelease: false, publishedAt: '2026-11-23T00:00:00Z' }] } } } });
  if (query.includes('target{... on Commit{oid}')) return j({ data: { repository: { ref: {
    target: { oid: 'a'.repeat(40) }, r0: { status: 'BEHIND', behindBy: 1 },
  } } } });
  if (query.includes('nodes{messageBody}')) return j({ data: { repository: { ref: { compare: { status: 'AHEAD', commits: {
    pageInfo: { hasNextPage: false }, nodes: [{ messageBody: '- 完成 #668' }],
  } } } } } });
  if (query.includes('i668:issueOrPullRequest(number:668)')) return j({ data: { repository: { i668: { __typename: 'Issue', id: 'I668', number: 668,
    state: 'OPEN', labels: { nodes: [{ id: L.bug }] }, comments: { nodes: [] }, closures: { nodes: [] },
  } } } });
  if (query.includes('title body')) return j({ data: { issue: { id: 'I', number: 9, state: 'OPEN', title: 't', body: 'b', author: { __typename: 'User' }, labels: { nodes: [] }, repository: { labels } } } });
  return j({ data: { field: { options: ['47fc9ee4', '614b39e4'].map((id) => ({ id })) }, issue: { id: 'I', number: 124, state: 'OPEN', stateReason: null, labels: { nodes: [{ id: L.prog }] }, projectItems: { nodes: [] } } } });
}); }).listen(9191, '127.0.0.1');
const esc = (v) => JSON.stringify(v);
const vars = { OWNER_ID: '83223374', REPO_ID: '1089943605', REPO_NODE_ID: 'R_x', DEFAULT_BRANCH: 'master', WAITING_REMINDER_DAYS: '14', GITHUB_APP_CLIENT_ID: 'c', GITHUB_APP_PRIVATE_KEY: pem, GITHUB_WEBHOOK_SECRET: SECRET, PROJECT_TOKEN: 'pt', DEEPSEEK_API_KEY: 'k', DRY_RUN: process.argv[2] ?? 'true' };
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'issue-worker-'));
fs.copyFileSync(new URL('../dist/worker.js', import.meta.url), path.join(dir, 'worker.js'));
fs.writeFileSync(path.join(dir, 'conf.capnp'), `using Workerd = import "/workerd/workerd.capnp";
const config :Workerd.Config = ( services = [ (name = "main", worker = .w), (name = "mock", external = (address = "127.0.0.1:9191", http = ())) ], sockets = [ (name = "http", address = "127.0.0.1:9292", http = (), service = "main") ] );
const w :Workerd.Worker = ( modules = [ (name = "worker", esModule = embed "worker.js") ], compatibilityDate = "2026-11-01", globalOutbound = "mock", bindings = [ ${Object.entries(vars).map(([k, v]) => `(name = "${k}", text = ${esc(v)})`).join(', ')} ] );`);
const child = spawn(process.env.WORKERD || 'workerd', ['serve', path.join(dir, 'conf.capnp')], { stdio: ['ignore', 'pipe', 'pipe'] }); let out = ''; child.stdout.on('data', (d) => { out += d; }); child.stderr.on('data', (d) => { out += d; });
const post = async (event, payload) => { const body = JSON.stringify({ repository: { id: 1089943605 }, ...payload }); const r = await fetch('http://127.0.0.1:9292/webhook', { method: 'POST', body, headers: { 'x-github-event': event, 'x-github-delivery': 'abc-1', 'x-hub-signature-256': 'sha256=' + createHmac('sha256', SECRET).update(body).digest('hex') } }); return `${r.status} ${await r.text()}`; };
for (let i = 0; i < 50; i++) { try { await fetch('http://127.0.0.1:9292/'); break; } catch { await new Promise((r) => setTimeout(r, 200)); } }
console.log('ping        ', await post('ping', {}));
console.log('labeled     ', await post('issues', { action: 'labeled', issue: { number: 124, node_id: 'I' } }));
console.log('opened      ', await post('issues', { action: 'opened', issue: { number: 9, node_id: 'I' } })); await new Promise((r) => setTimeout(r, 1500));
const hotfixResult = await post('release', { action: 'released', release: { tag_name: hotfixTag, published_at: hotfixPublishedAt,
  html_url: `https://github.com/example/repo/releases/tag/${hotfixTag}`, draft: false, prerelease: false } });
console.log('hotfix      ', hotfixResult);
mode = 'redirect'; console.log('redirected  ', await post('issues', { action: 'labeled', issue: { number: 124, node_id: 'I' } }));
console.log('followed redirect:', seen.some((x) => x.host === 'evil.example'));
console.log('mutations sent:', seen.filter((x) => x.body?.query?.startsWith('mutation')).map((x) => /\{(\w+)\(/.exec(x.body.query)[1]).join(',') || 'none');
console.log('hosts:', [...new Set(seen.map((x) => x.host))].join(','), '| board token:', seen.find((x) => x.body?.query?.includes('projectItems'))?.auth);
console.log(out.split('\n').filter((l) => /task_f|dry_run_write|rror/.test(l)).map((l) => l.slice(0, 330)).join('\n'));
for (const s of [SECRET, 'PRIVATE KEY', 'Bearer', 'inst"']) if (out.includes(s)) console.log('LEAK', s);
child.kill(); server.close(); fs.rmSync(dir, { recursive: true });
assert.equal(hotfixResult.slice(0, 3), '200');
assert.deepEqual(JSON.parse(hotfixResult.slice(4)).result, { tag: hotfixTag, issues: { 668: 'released' } });
process.exit(0);
