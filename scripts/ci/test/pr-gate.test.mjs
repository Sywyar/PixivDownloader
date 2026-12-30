import { test, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { historicalGateFile, historicalWorkflows } from './lib/historical-gate.mjs';
import childProcess, { execFileSync, spawnSync } from 'node:child_process';
import { syncBuiltinESMExports } from 'node:module';
import { prepare } from '../prepare-pr-gate.mjs';
import { github, completePages, publishChecks, publishCurrentChecks, inspectRun, inspectFullRun, checkEvent, sourceEvidence, assertCurrentEvidence } from '../gate-checks.mjs';
import YAML from 'yaml';
const SOURCE_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const SOURCE_POLICY = JSON.parse(historicalGateFile(SOURCE_ROOT, 'scripts/ci/release-gate-policy.json', 8));
const CORE_DIRECTORY = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv historical pr gate '));
for (const rel of SOURCE_POLICY.protectedCore) fs.writeFileSync(path.join(CORE_DIRECTORY, path.basename(rel)),
    historicalGateFile(SOURCE_ROOT, rel, 8));
fs.symlinkSync(path.join(SOURCE_ROOT, 'node_modules'), path.join(CORE_DIRECTORY, 'node_modules'),
    process.platform === 'win32' ? 'junction' : 'dir');
after(() => fs.rmSync(CORE_DIRECTORY, { recursive: true, force: true }));
const core = await import(pathToFileURL(path.join(CORE_DIRECTORY, 'release-gate-verifier.mjs')).href);
const { parseExecutionProof, verifyRunIdentity, verifyRunResults,
    verifyIntegratedTree, verifyAppChecks, verifyCandidate } = core;
const { resolveTrustedBase } = await import(pathToFileURL(path.join(CORE_DIRECTORY, 'resolve-trusted-base.mjs')).href);

const B = 'b'.repeat(40), H = 'a'.repeat(40), M = 'c'.repeat(40), T = 'd'.repeat(40);
const roles = ['java-tests', 'javascript-tests', 'signature-guard', 'trusted-gate-contract',
    'i18n-check', 'check-shared-snippets'];

test('raw job logs preserve control characters in captured data; JSON requests retain the CLI guard', (t) => {
    const log = '\u001b[36;1mrunner command\u001b[0m\nGATE_EXECUTION {}\n';
    t.mock.method(childProcess, 'execFileSync', (command, args, options) => {
        assert.equal(command, 'gh');
        assert.deepEqual(options.stdio, ['pipe', 'pipe', 'pipe']);
        if (args.includes('jobs/123/logs')) {
            assert.ok(args.includes('--allow-escape-sequences'));
            return log;
        }
        assert.ok(!args.includes('--allow-escape-sequences'));
        return '{"id":123}';
    });
    syncBuiltinESMExports();
    t.after(() => { t.mock.restoreAll(); syncBuiltinESMExports(); });
    assert.equal(github('jobs/123/logs', { raw: true }), log);
    assert.deepEqual(github('runs/123'), { id: 123 });
});

function fixture() {
    const caller = { name: 'Pull Request Quality Gate',
        on: { pull_request: { branches: ['master'], types: ['opened', 'reopened', 'synchronize', 'edited'] } },
        permissions: { contents: 'read' },
        jobs: { 'quality-gate': {
            if: "github.event.action != 'edited' || github.event.changes.base != null",
            uses: 'Sywyar/PixivDownloader/.github/workflows/quality-gate.yml@master',
        } } };
    const run = { id: 123, workflow_id: 999, run_attempt: 2, run_started_at: '2026-09-05T08:02:00Z', head_sha: H, name: caller.name,
        display_title: 'PR #42', head_branch: 'feature', head_repository: { id: 12345 },
        repository: { id: 1089943605, full_name: 'Sywyar/PixivDownloader' },
        event: 'pull_request', path: '.github/workflows/pr-quality-gate.yml',
        status: 'completed', conclusion: 'success', referenced_workflows: [{
            path: caller.jobs['quality-gate'].uses, sha: B, ref: 'refs/heads/master',
        }] };
    const proof = { schemaVersion: 1, repository: 'Sywyar/PixivDownloader', repositoryId: '1089943605',
        event: 'pull_request', baseRef: 'master', base: B, head: H, merge: M,
        pullRequest: '42', runId: '123', attempt: '1' };
    const merge = { sha: M, tree: { sha: T }, parents: [{ sha: B }, { sha: H }] };
    const jobs = roles.map((name, i) => ({ id: 20 + i, name: `quality-gate / ${name}`,
        run_id: 123, head_sha: H, status: 'completed', conclusion: 'success',
        started_at: '2026-09-05T08:00:10Z', completed_at: '2026-09-05T08:01:00Z',
        steps: [{ number: 1, name: 'Execute check', status: 'completed', conclusion: 'success',
            started_at: '2026-09-05T08:00:10Z', completed_at: '2026-09-05T08:01:00Z' }] }));
    const workflow = { id: run.workflow_id, name: caller.name, path: run.path };
    return { run, proof, merge, jobs, caller, workflow, protectedBase: B };
}

test('protected job evidence binds head, base, tested merge, integrated tree and App source', () => {
    const f = fixture();
    f.proof = parseExecutionProof(`2026-09-05T08:00:00.1234567Z GATE_EXECUTION ${JSON.stringify(f.proof)}\n`);
    const evidence = verifyRunIdentity(f);
    verifyRunResults(f);
    const integrated = { ...f.merge, sha: 'e'.repeat(40) };
    assert.equal(verifyIntegratedTree(evidence, integrated), integrated.sha);
    const checks = roles.map((name) => ({ name, app: { id: 4837005 }, head_sha: M,
        status: 'completed', conclusion: 'success',
        details_url: 'https://github.com/Sywyar/PixivDownloader/actions/runs/123/attempts/2' }));
    verifyAppChecks({ checks, evidence });
    for (const mutate of [
        (check) => { check.app.id = 15368; },
        (check) => { check.head_sha = H; },
        (check) => { check.conclusion = 'neutral'; },
        (check) => { check.details_url = check.details_url.replace('attempts/2', 'attempts/1'); },
    ]) {
        const changed = structuredClone(checks);
        mutate(changed[0]);
        assert.throws(() => verifyAppChecks({ checks: changed, evidence }));
    }
});

test('foreign, stale, skipped and fabricated jobs cannot substitute for the protected call', () => {
    for (const mutate of [
        (f) => { f.run.repository.id++; },
        (f) => { f.run.event = 'push'; },
        (f) => { f.run.referenced_workflows[0].sha = H; },
        (f) => { f.proof.merge = H; },
        (f) => { f.proof.base = H; },
        (f) => { f.proof.runId = '124'; },
        (f) => { f.proof.attempt = '3'; },
        (f) => { f.caller.jobs.fake = { 'runs-on': 'ubuntu-latest', steps: [{ run: 'true' }] }; },
        (f) => { f.jobs[0].conclusion = 'skipped'; },
        (f) => { f.jobs[0].conclusion = 'neutral'; },
        (f) => { f.jobs[0].head_sha = M; },
        (f) => { f.jobs.pop(); },
        (f) => { f.jobs.push({ ...f.jobs[0], id: 99, name: 'fake proof' }); },
        (f) => { f.jobs[0].id = f.jobs[1].id; },
        (f) => { f.jobs[0].name = f.jobs[1].name; },
        (f) => { f.run.conclusion = 'cancelled'; },
    ]) {
        const f = fixture();
        mutate(f);
        assert.throws(() => { verifyRunIdentity(f); verifyRunResults(f); });
    }
});

test('matching head or tree alone cannot authorize a different merge', () => {
    const f = fixture();
    const evidence = verifyRunIdentity(f);
    for (const mutate of [
        (merge) => { merge.tree.sha = H; },
        (merge) => { merge.parents.reverse(); },
        (merge) => { merge.parents.pop(); },
        (merge) => { merge.parents[0].sha = H; },
    ]) {
        const integrated = structuredClone(f.merge);
        mutate(integrated);
        assert.throws(() => verifyIntegratedTree(evidence, integrated));
    }
});

test('execution records fail closed when missing, duplicated, malformed or from a different event', () => {
    const proof = fixture().proof;
    const line = `GATE_EXECUTION ${JSON.stringify(proof)}`;
    for (const log of ['', `${line}\n${line}`, 'GATE_EXECUTION {}',
        line.replace('pull_request', 'pull_request_target'), line.replace(M, 'not-a-sha')]) {
        assert.throws(() => parseExecutionProof(log));
    }
    assert.deepEqual(parseExecutionProof(`runner setup\n${line}\nrunner cleanup`), proof);
});

test('API pagination and check publication cannot accept a partial response or another App', () => {
    assert.deepEqual(completePages([{ total_count: 2, jobs: [1] }, { total_count: 2, jobs: [2] }], 'jobs'), [1, 2]);
    for (const pages of [[], [{ jobs: [] }], [{ total_count: 2, jobs: [1] }],
        [{ total_count: 2, jobs: [1] }, { total_count: 3, jobs: [2] }],
        [{ total_count: 2, jobs: [{ id: 1 }] }, { total_count: 2, jobs: [{ id: 1 }] }]]) {
        assert.throws(() => completePages(pages, 'jobs'));
    }
    const f = fixture();
    const evidence = { ...verifyRunIdentity(f), checks: roles, status: 'completed', conclusion: 'success' };
    const writes = [];
    const api = (endpoint, options) => {
        if (options.pages) return [{ total_count: 0, check_runs: [] }];
        writes.push({ endpoint, ...options });
        return { app: { id: 4837005 }, head_sha: options.body.head_sha, name: options.body.name };
    };
    publishChecks(evidence, 'test-only-token', api);
    assert.deepEqual(writes.map((write) => write.body.name), roles);
    assert.ok(writes.every((write) => write.method === 'POST' && write.body.head_sha === M));
    assert.throws(() => publishChecks(evidence, '', api));
    assert.throws(() => publishChecks(evidence, 'test-only-token', (endpoint, options) => options.pages
        ? [{ total_count: 0, check_runs: [] }] : { app: { id: 15368 }, head_sha: M, name: roles[0] }));
});

test('publication rechecks the current PR and newest run even when fork run associations are empty', () => {
    const f = fixture();
    f.run.head_branch = 'feature';
    f.run.head_repository = { id: 12345 };
    f.run.pull_requests = [];
    const evidence = { ...verifyRunIdentity(f), pullRequest: 42, status: 'completed', conclusion: 'success' };
    const pr = { number: 42, state: 'open', base: { sha: B, ref: 'master', repo: { id: 1089943605 } },
        head: { sha: H, ref: 'feature', repo: { id: 12345 } }, merge_commit_sha: M };
    const api = (endpoint, options) => endpoint.endsWith('/workflows/999') ? f.workflow
        : endpoint.includes('/jobs?') ? [{ total_count: f.jobs.length, jobs: f.jobs }] : options?.pages
        ? [{ total_count: 1, workflow_runs: [f.run] }]
        : endpoint.endsWith('/pulls/42') ? pr : f.run;
    assertCurrentEvidence(evidence, api);
    f.run.name = 'PR #42';
    assertCurrentEvidence(evidence, api);
    assert.equal(f.run.name, 'PR #42', '读取 workflow 身份不得篡改原生运行标题');
    for (const change of [
        { id: 1000 }, { path: '.github/workflows/foreign.yml' }, { name: 'Foreign workflow' },
    ]) assert.throws(() => assertCurrentEvidence(evidence, (endpoint, options) =>
        endpoint.endsWith('/workflows/999') ? { ...f.workflow, ...change } : api(endpoint, options)));
    for (const mutate of [
        () => { f.run.run_attempt++; },
        () => { pr.base.sha = H; },
        () => { pr.merge_commit_sha = H; },
    ]) {
        const savedRun = structuredClone(f.run), savedPr = structuredClone(pr);
        mutate();
        assert.throws(() => assertCurrentEvidence(evidence, api));
        Object.assign(f.run, savedRun); Object.assign(pr, savedPr);
    }
    assert.throws(() => assertCurrentEvidence(evidence, (endpoint, options) => endpoint.includes('/workflows/pr-quality-gate.yml/runs')
        ? [{ total_count: 2, workflow_runs: [f.run, { ...f.run, id: 124 }] }] : api(endpoint, options)), /newer PR/u);
    assert.throws(() => assertCurrentEvidence(evidence, () => { throw new Error('API unavailable'); }), /API unavailable/u);
    assert.throws(() => assertCurrentEvidence({ ...evidence, status: 'in_progress', conclusion: null }, api), /changed/u);
    assert.throws(() => assertCurrentEvidence({ ...evidence, conclusion: 'failure' }, api), /changed/u);
});

test('PR checks attach to the head, retain tested merge evidence, and reject changed execution', () => {
    const f = fixture(), current = 'e'.repeat(40), later = 'f'.repeat(40);
    const evidence = { ...verifyRunIdentity(f), pullRequest: 42, checks: roles, status: 'completed', conclusion: 'success' };
    const pr = { number: 42, state: 'open', base: { sha: B, ref: 'master', repo: { id: 1089943605 } },
        head: { sha: H, ref: 'feature', repo: { id: 12345 } }, merge_commit_sha: current };
    let merge = { ...structuredClone(f.merge), sha: current }, race, writes = 0;
    const checks = new Map();
    const api = (endpoint, options = {}) => {
        if (endpoint.endsWith('/workflows/999')) return f.workflow;
        if (endpoint.endsWith('/actions/runs/123')) return f.run;
        if (endpoint.endsWith('/pulls/42')) return pr;
        if (endpoint.includes('/git/commits/')) return { ...merge, sha: endpoint.split('/').at(-1) };
        if (endpoint.includes('/workflows/pr-quality-gate.yml/runs')) return [{ total_count: 1, workflow_runs: [f.run] }];
        if (endpoint.includes('/runs/123/jobs')) return [{ total_count: f.jobs.length, jobs: f.jobs }];
        if (endpoint.includes('/check-runs?')) {
            const rows = [...checks.values()].filter(c => c.head_sha === endpoint.split('/commits/')[1].split('/')[0]);
            return [{ total_count: rows.length, check_runs: rows }];
        }
        if (options.method === 'POST' || options.method === 'PATCH') {
            const id = options.method === 'POST' ? checks.size + 1 : Number(endpoint.split('/').at(-1));
            const row = { ...checks.get(id), id, app: { id: 4837005 }, ...options.body };
            checks.set(id, row);
            if (race && ++writes === roles.length * 2) race();
            return row;
        }
        throw new Error(`unexpected regenerated-merge request: ${endpoint}`);
    };
    publishCurrentChecks(evidence, 'test-only-token', core, api);
    verifyAppChecks({ evidence, checks: [...checks.values()].filter(c => c.head_sha === M) });
    const headChecks = [...checks.values()].filter(c => c.head_sha === H);
    assert.deepEqual(headChecks.map(c => c.name), roles, 'PR 原生汇总按 head 关联检查');
    assert.ok(headChecks.every(c => c.conclusion === 'success' && c.app.id === 4837005
        && c.details_url.endsWith('/runs/123/attempts/2') && c.output.summary.includes(`merge ${M}`)));
    assert.throws(() => verifyAppChecks({ evidence, checks: headChecks }), 'head 检查不能替代被测 M 的复验证据');
    assert.equal(checks.size, roles.length * 2);
    checks.clear(); pr.merge_commit_sha = M;
    publishCurrentChecks(evidence, 'test-only-token', core, api);
    assert.equal(checks.size, roles.length * 2);
    pr.merge_commit_sha = current;
    for (const mutate of [m => { m.parents.reverse(); }, m => { m.parents.pop(); }, m => { m.tree.sha = H; }]) {
        const saved = structuredClone(merge); mutate(merge); checks.clear();
        assert.throws(() => publishCurrentChecks(evidence, 'test-only-token', core, api), /parents and tree/u);
        assert.equal(checks.size, 0); merge = saved;
    }
    checks.clear(); race = () => { pr.merge_commit_sha = later; };
    publishCurrentChecks(evidence, 'test-only-token', core, api);
    assert.equal(checks.size, roles.length * 2);
    assert.ok([...checks.values()].every(c => c.conclusion === 'success'), '仅重建相同双亲和树不使 head 检查失效');
    const openPr = structuredClone(pr);
    const mergePr = () => {
        Object.assign(pr, { state: 'closed', merged: true, merged_at: '2026-09-05T08:05:00Z', merge_commit_sha: later });
        pr.base.sha = later;
    };
    checks.clear(); writes = 0; race = mergePr;
    assert.equal(publishCurrentChecks(evidence, 'test-only-token', core, api), false);
    assert.equal(writes, roles.length * 2, '合并后的复核不得撤销已写入的有效成功');
    assert.ok([...checks.values()].every(c => c.conclusion === 'success'));
    assert.equal(assertCurrentEvidence(evidence, api, core), null);
    checks.clear(); writes = 0;
    assert.equal(publishCurrentChecks(evidence, 'test-only-token', core, api), false);
    assert.equal(writes, 0, '发布前已合并的 PR 不再写入准入检查');
    Object.assign(pr, openPr, { merged: false, merged_at: null });
    for (const mutate of [
        () => { pr.base.sha = H; }, () => { pr.head.sha = B; },
        () => { f.run.run_attempt++; }, () => { f.run.conclusion = 'failure'; },
        () => { pr.merge_commit_sha = later; merge.tree.sha = H; },
        () => { pr.state = 'closed'; },
        () => { mergePr(); merge.tree.sha = H; },
        () => { mergePr(); merge.parents.reverse(); },
        () => { mergePr(); pr.merge_commit_sha = M; merge.tree.sha = H; },
        () => { mergePr(); f.run.run_attempt++; },
        () => { mergePr(); pr.head.sha = B; },
    ]) {
        const savedRun = structuredClone(f.run), savedPr = structuredClone(pr), savedMerge = structuredClone(merge);
        checks.clear(); writes = 0; race = mutate;
        assert.throws(() => publishCurrentChecks(evidence, 'test-only-token', core, api));
        assert.equal(checks.size, roles.length * 2);
        assert.ok([...checks.values()].every(c => c.conclusion === 'failure'));
        Object.assign(f.run, savedRun); Object.assign(pr, savedPr); merge = savedMerge;
    }
    checks.clear(); race = undefined; pr.merge_commit_sha = current;
    let requests = 0;
    assert.throws(() => publishCurrentChecks(evidence, 'test-only-token', core, (endpoint, options) => {
        if (options?.method && ++requests === roles.length + 2) throw new Error('partial API write failed');
        return api(endpoint, options);
    }), /partial API write/u);
    assert.equal(checks.size, roles.length * 2);
    assert.ok([...checks.values()].every(c => c.conclusion === 'failure'));
});

test('late text-only PR edits reconcile the latest execution without publishing a false success', async () => {
    const f = fixture();
    Object.assign(f.run, { head_branch: 'feature', head_repository: { id: 12345 } });
    const skipped = { ...f.run, id: 124, pull_requests: [{ number: 42 }] };
    f.run.status = 'in_progress'; f.run.conclusion = null;
    f.run.pull_requests = [{ number: 42 }];
    const api = (endpoint) => {
        if (endpoint.endsWith('/workflows/999')) return f.workflow;
        if (endpoint.endsWith('/actions/runs/123')) return f.run;
        if (endpoint.endsWith('/actions/runs/124')) return skipped;
        if (endpoint.includes('/runs/124/jobs')) return [{ total_count: 1, jobs: [{ id: 99,
            name: 'quality-gate', run_id: 124, head_sha: H, status: 'completed', conclusion: 'skipped' }] }];
        if (endpoint.includes('/runs/123/jobs')) return [{ total_count: 6, jobs: f.jobs }];
        if (endpoint.includes('/workflows/')) return [{ total_count: 2, workflow_runs: [skipped, f.run] }];
        if (endpoint.endsWith('/pulls/42')) return { number: 42, state: 'open', base: { sha: B, ref: 'master', repo: { id: 1089943605 } },
            head: { sha: H, ref: 'feature', repo: { id: 12345 } }, merge_commit_sha: M };
        throw new Error(`unexpected edit API request: ${endpoint}`);
    };
    const result = await checkEvent({ repo: SOURCE_ROOT, eventName: 'workflow_run',
        event: { workflow_run: { id: 124 } }, core, api });
    assert.equal(result.runId, 123);
    assert.equal(result.status, 'in_progress');
    assert.equal(result.conclusion, null);
});

test('fork runs match the PR repository and branch; development targets and closed PRs need no App checks', async () => {
    const f = fixture();
    Object.assign(f.run, { head_branch: 'feature', head_repository: { id: 12345 }, pull_requests: [],
        status: 'in_progress', conclusion: null });
    const pr = { number: 42, state: 'open', base: { sha: B, ref: 'master', repo: { id: 1089943605 } },
        head: { sha: H, ref: 'feature', repo: { id: 12345 } }, merge_commit_sha: M };
    const other = structuredClone(pr); other.number = 43; other.head.repo.id = 54321;
    const development = structuredClone(pr); development.number = 44; development.base.ref = 'refactor/gui';
    const devRun = { ...f.run, id: 125, display_title: 'PR #44' };
    const otherRun = { ...f.run, id: 124, display_title: 'PR #43', head_repository: { id: 54321 } };
    const api = (endpoint) => {
        if (endpoint.endsWith('/workflows/999')) return f.workflow;
        if (endpoint.endsWith('/pulls/42')) return pr;
        if (endpoint.endsWith('/pulls/43')) return other;
        if (endpoint.endsWith('/pulls/44')) return development;
        if (endpoint.includes('/workflows/')) return [{ total_count: 3, workflow_runs: [devRun, otherRun, f.run] }];
        if (endpoint.endsWith('/actions/runs/123')) return f.run;
        if (endpoint.endsWith('/actions/runs/125')) return devRun;
        throw new Error(`unexpected PR association request: ${endpoint}`);
    };
    const inspect = () => checkEvent({ repo: SOURCE_ROOT, eventName: 'workflow_run',
        event: { workflow_run: { id: 123 } }, core, api });
    assert.equal((await inspect()).pullRequest, 42);
    assert.equal((await inspect()).runId, 123, '同 fork 同 head 的开发目标运行不得抢占 master PR');
    assert.equal((await checkEvent({ repo: SOURCE_ROOT, eventName: 'workflow_run',
        event: { workflow_run: { id: 125 } }, core, api })).ignored, true);
    f.run.display_title = 'PR #43';
    assert.equal((await inspect()).ignored, true, '运行名称不能替代 head 仓库与分支核对');
    f.run.display_title = 'PR #42';
    pr.base.ref = 'refactor/gui/swing-plugin-boundary';
    assert.equal((await inspect()).ignored, true);
    pr.base.ref = 'master'; pr.state = 'closed';
    assert.equal((await inspect()).ignored, true);
});

test('PR listener maintenance and helper jobs do not change the protected execution identity', () => {
    for (const change of [
        (f) => { delete f.caller.on.pull_request.branches; },
        (f) => { f.caller.on.pull_request.branches.push('refactor/**'); },
        (f) => { delete f.caller.jobs['quality-gate'].if; },
        (f) => { f.caller.jobs['quality-gate'].if = "github.event.action!='edited'||github.event.changes.base!=null"; },
        (f) => { f.run.referenced_workflows.push({ path: 'owner/repo/.github/workflows/helper.yml@' + H, sha: H }); },
        (f) => { f.jobs.push({ ...f.jobs[0], id: 99, name: 'quality-gate / diagnostic', conclusion: 'skipped', steps: [] }); },
        (f) => { f.jobs.push({ ...f.jobs[0], id: 99, name: 'quality-gate / helper (linux)' }); },
    ]) {
        const f = fixture(); change(f);
        verifyRunIdentity(f); verifyRunResults(f);
    }
    const f = fixture();
    assert.throws(() => verifyRunResults({ ...f, requiredJobs: [...roles, 'new-required-test'], expectedJobs: roles }), /roles/u);
});

test('发布来源只复用门禁定义未变的主线合并，其它来源要求完整运行', async () => {
    const repo = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv source evidence '));
    const git = (args, input) => execFileSync('git', ['-C', repo, ...args],
        { encoding: 'utf8', input, stdio: ['pipe', 'pipe', 'pipe'] }).trim();
    const write = (rel, text) => { fs.mkdirSync(path.dirname(path.join(repo, rel)), { recursive: true }); fs.writeFileSync(path.join(repo, rel), text); };
    const commit = (message) => { git(['add', '-A']); git(['commit', '-qm', message]); return git(['rev-parse', 'HEAD']); };
    const quality = '.github/workflows/quality-gate.yml';
    try {
        git(['init', '-q', '-b', 'master']);
        git(['config', 'user.name', 'Gate test']); git(['config', 'user.email', 'gate@example.test']);
        git(['config', 'commit.gpgsign', 'false']); git(['remote', 'add', 'origin', repo]);
        write('scripts/ci/release-gate-policy.json', JSON.stringify(SOURCE_POLICY));
        write('.github/workflows/pr-quality-gate.yml', YAML.stringify(fixture().caller));
        write(quality, YAML.stringify({ name: 'Quality Gate', jobs: Object.fromEntries(roles.map((name) => [name, {}])) }));
        const base = commit('protected master');
        const localCore = { ...core, verifyCandidate: () => SOURCE_POLICY };
        const integrate = (rel, text) => {
            git(['switch', '-qC', 'topic', base]);
            write(rel, text);
            const head = commit('contribution'), tree = git(['rev-parse', 'HEAD^{tree}']);
            const merge = git(['commit-tree', tree, '-p', base, '-p', head], 'tested merge\n');
            const source = git(['commit-tree', tree, '-p', base, '-p', head], 'integrated merge\n');
            git(['update-ref', 'refs/remotes/origin/master', source]);
            const f = fixture(), manual = [];
            Object.assign(f.run, { run_attempt: 1, run_started_at: '2026-09-05T08:00:00Z', head_sha: head });
            f.run.referenced_workflows[0].sha = base;
            const proof = { ...f.proof, base, head, merge };
            f.jobs.forEach((job) => { job.head_sha = head; });
            const full = { ...f.run, id: 456, workflow_id: 998, event: 'workflow_dispatch', head_sha: source, path: quality, referenced_workflows: [] };
            const fullJobs = f.jobs.map((job) => ({ ...job, run_id: 456, head_sha: source, name: job.name.replace('quality-gate / ', '') }));
            const api = (endpoint) => {
                if (endpoint.endsWith('/workflows/999')) return f.workflow;
                if (endpoint.endsWith('/workflows/998')) return { id: 998, name: 'Quality Gate', path: quality };
                if (endpoint.includes('/workflows/quality-gate.yml/runs')) return [{ total_count: manual.length, workflow_runs: manual }];
                if (endpoint.includes('/workflows/pr-quality-gate.yml/runs')) return [{ total_count: 1, workflow_runs: [f.run] }];
                if (endpoint.endsWith('/logs')) return `GATE_EXECUTION ${JSON.stringify(proof)}`;
                if (/\/runs\/123(?:\/attempts\/1)?$/u.test(endpoint)) return f.run;
                if (/\/runs\/456(?:\/attempts\/1)?$/u.test(endpoint)) return full;
                if (endpoint.includes('/runs/123/')) return [{ total_count: f.jobs.length, jobs: f.jobs }];
                if (endpoint.includes('/runs/456/')) return [{ total_count: fullJobs.length, jobs: fullJobs }];
                for (const id of [merge, source]) if (endpoint.endsWith(`/git/commits/${id}`)) {
                    return { sha: id, tree: { sha: tree }, parents: [{ sha: base }, { sha: head }] };
                }
                if (endpoint.includes(`/commits/${source}/pulls`)) return [[{ number: 42, merged_at: '2026-09-05T09:00:00Z', merge_commit_sha: source,
                    base: { ref: 'master', repo: { id: 1089943605 } }, head: { sha: head, ref: 'feature', repo: { id: 12345 } } }]];
                if (endpoint.includes('/check-runs?')) return [{ total_count: roles.length, check_runs: roles.map((name, id) => ({
                    id: id + 1000, name, head_sha: merge, status: 'completed', conclusion: 'success', app: { id: 4837005 },
                    details_url: 'https://github.com/Sywyar/PixivDownloader/actions/runs/123/attempts/1' })) }];
                throw new Error(`unexpected source API request: ${endpoint}`);
            };
            return { source, head, run: f.run, verifyManually: () => manual.push(full),
                inspect: (candidate = source) => sourceEvidence({ repo, candidate, core: localCore, api }) };
        };
        const ordinary = integrate('feature.txt', 'feature\n');
        const reused = await ordinary.inspect();
        assert.equal(reused.integrated, ordinary.source);
        assert.equal(reused.runId, 123);
        await assert.rejects(ordinary.inspect(base), /two-parent merge/u);
        await assert.rejects(ordinary.inspect(ordinary.head), /two-parent merge/u);
        ordinary.run.conclusion = 'failure';
        await assert.rejects(ordinary.inspect(), /PR evidence unavailable/u);
        ordinary.verifyManually();
        assert.equal((await ordinary.inspect()).verification, 'same-commit-full-quality-gate');

        const changed = integrate(quality, fs.readFileSync(path.join(repo, quality), 'utf8') + '# changed definition\n');
        await assert.rejects(changed.inspect(), /changed the Quality Gate definition/u);
        changed.verifyManually();
        assert.equal((await changed.inspect()).runId, 456);

        git(['switch', '-qC', 'hotfix/test', base]);
        git(['commit', '--allow-empty', '-qm', 'release fix']);
        const hotfix = git(['rev-parse', 'HEAD']);
        await assert.rejects(changed.inspect(hotfix), /not in protected master history/u);
        const output = path.join(repo, 'github-output');
        const check = (...args) => spawnSync(process.execPath, [path.join(SOURCE_ROOT, 'scripts/ci/gate-checks.mjs'), ...args],
            { cwd: repo, encoding: 'utf8', env: { ...process.env, GITHUB_OUTPUT: output } });
        const result = check('--source', hotfix);
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, /^::notice title=Full Quality Gate required::.*protected master history$/mu);
        assert.equal(fs.readFileSync(output, 'utf8'), 'reusable=false\n');
        for (const args of [['--source'], ['--source', hotfix, '--publish']]) assert.equal(check(...args).status, 1);
    } finally { fs.rmSync(repo, { recursive: true, force: true }); }
});

test('protected predecessor admits only its approved core, permits ordinary root repairs, and verifies real execution', async () => {
    const source = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
    const repo = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv gate admission '));
    const git = (args, input) => execFileSync('git', ['-C', repo, ...args],
        { encoding: 'utf8', input, stdio: ['pipe', 'pipe', 'pipe'] }).trim();
    const commit = (message) => { git(['add', '-A']); git(['commit', '-qm', message]); return git(['rev-parse', 'HEAD']); };
    try {
        git(['init', '-q']);
        git(['config', 'user.name', 'Gate test']);
        git(['config', 'user.email', 'gate@example.test']);
        fs.mkdirSync(path.join(repo, '.github/workflows'), { recursive: true });
        for (const rel of historicalWorkflows(source, 8)) fs.writeFileSync(path.join(repo, rel), historicalGateFile(source, rel, 8));
        const policy = structuredClone(SOURCE_POLICY);
        for (const rel of [...policy.protectedCore, 'scripts/ci/release-gate-policy.json', 'package.json', 'package-lock.json']) {
            fs.mkdirSync(path.dirname(path.join(repo, rel)), { recursive: true });
            fs.writeFileSync(path.join(repo, rel), rel.startsWith('scripts/ci/')
                ? historicalGateFile(source, rel, 8) : fs.readFileSync(path.join(source, rel)));
        }
        fs.mkdirSync(path.join(repo, 'scripts/ci/gate-admission'), { recursive: true });
        for (const rel of policy.protectedCore) fs.copyFileSync(path.join(CORE_DIRECTORY, path.basename(rel)),
            path.join(repo, 'scripts/ci/gate-admission', path.basename(rel)));
        policy.gateEpoch = 5;
        policy.contractVersion = 6;
        policy.rootTag = 'refs/tags/release-gate-epoch-5-root';
        delete policy.ruleset.roots['refs/tags/release-gate-epoch-8-root'];
        delete policy.ruleset.requiredCheckSources;
        fs.writeFileSync(path.join(repo, 'scripts/ci/release-gate-policy.json'), JSON.stringify(policy, null, 2));
        const base = commit('protected admission');
        git(['tag', 'release-gate-epoch-5-root', base]);
        git(['update-ref', 'refs/remotes/origin/master', base]);
        const actionComments = (file) => {
            const comments = [];
            const doc = YAML.parseDocument(fs.readFileSync(path.join(repo, file), 'utf8'));
            const retained = file.endsWith('/gate-checks.yml') ? doc.getIn(['jobs', 'checks']) : doc;
            YAML.visit(retained, {
                Pair(_, pair) {
                    if (pair.key?.value === 'uses' && pair.value?.comment) {
                        comments.push([pair.value.value, pair.value.comment]);
                    }
                },
            });
            return comments;
        };
        const workflowFiles = ['.github/workflows/quality-gate.yml', '.github/workflows/gate-checks.yml'];
        const comments = workflowFiles.map(actionComments);
        assert.ok(comments.every((entries) => entries.length > 0));
        prepare(repo);
        assert.deepEqual(workflowFiles.map(actionComments), comments, '生成器保留既有 Action 版本注释');
        const preparedPolicy = JSON.parse(fs.readFileSync(path.join(repo, 'scripts/ci/release-gate-policy.json'), 'utf8'));
        assert.equal(execFileSync(process.execPath, [path.join(CORE_DIRECTORY, 'release-gate-verifier.mjs'), '--version'],
            { encoding: 'utf8' }).trim(), `release-gate-verifier epoch=${preparedPolicy.gateEpoch} contract=${preparedPolicy.contractVersion} schema=${preparedPolicy.schemaVersion}`);
        const root = commit('approved root');
        git(['tag', 'release-gate-epoch-8-root', root]);
        const tree = git(['rev-parse', root + '^{tree}']);
        const merge = git(['commit-tree', tree, '-p', base, '-p', root], 'PR merge\n');
        const qualityJobs = YAML.parse(git(['show', `${base}:.github/workflows/quality-gate.yml`])).jobs;
        for (const role of ['signature-guard', 'trusted-gate-contract']) {
            const runner = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv gate runner '));
            try {
                const materialize = qualityJobs[role].steps.find((step) => step.name === 'Materialize protected verifier');
                const verify = qualityJobs[role].steps.find((step) =>
                    ['Run trusted signature guard', 'Verify trusted release contract'].includes(step.name));
                const result = spawnSync('bash', ['-e', '-o', 'pipefail', '-c', `${materialize.run}\n${verify.run}`], {
                    cwd: repo, encoding: 'utf8', env: { ...process.env, BASE_SHA: base, CANDIDATE_SHA: merge,
                        GATE_MODE: 'NORMAL', NODE_PATH: path.join(source, 'node_modules'),
                        RUNNER_TEMP: runner.replaceAll('\\', '/'), GITHUB_ENV: path.join(runner, 'env').replaceAll('\\', '/') },
                });
                assert.equal(result.status, 0, result.stderr);
                assert.match(fs.readFileSync(path.join(runner, 'env'), 'utf8'), new RegExp(`^GATE_EPOCH=${preparedPolicy.gateEpoch}$`, 'm'));
                for (const rel of policy.protectedCore) assert.equal(
                    fs.readFileSync(path.join(runner, 'trusted-gate', rel), 'utf8'),
                    fs.readFileSync(path.join(CORE_DIRECTORY, path.basename(rel)), 'utf8'));
            } finally {
                fs.rmSync(runner, { recursive: true, force: true });
            }
        }
        assert.equal(verifyCandidate({ repo, trusted: base, candidate: merge }).gateEpoch, 8);
        assert.equal(verifyCandidate({ repo, trusted: base, candidate: root }).gateEpoch, 8);
        const repairFile = path.join(repo, '.github/workflows/root-diagnostics.yml');
        fs.writeFileSync(repairFile, YAML.stringify({ name: 'Diagnostics', on: { workflow_dispatch: {} },
            permissions: { contents: 'read' }, jobs: { report: { 'runs-on': 'ubuntu-latest', steps: [{ run: 'echo report' }] } } }));
        const repair = commit('ordinary maintenance after sealing the core');
        const repairTree = git(['rev-parse', repair + '^{tree}']);
        const advancedBase = git(['commit-tree', git(['rev-parse', base + '^{tree}']), '-p', base], 'protected master advanced\n');
        git(['update-ref', 'refs/remotes/origin/master', advancedBase]);
        git(['config', '--local', 'pixiv.release.trustedGateEpoch', '5']);
        git(['config', '--local', 'pixiv.release.trustedGateRef', advancedBase]);
        const synchronizedHead = git(['commit-tree', repairTree, '-p', repair, '-p', advancedBase], 'synchronize sealed root branch\n');
        const localEnv = { ...process.env }; delete localEnv.CI;
        const tipContract = (ref, env = localEnv) => spawnSync(process.execPath,
            [path.join(source, 'scripts/ci/gate-contract.mjs'), '--repo-root', repo, '--candidate-ref', ref],
            { cwd: repo, env, encoding: 'utf8' });
        for (const tip of [root, repair, synchronizedHead]) {
            const result = tipContract(tip);
            assert.equal(result.status, 0, result.stderr || result.stdout);
            assert.match(result.stdout, /LOCAL MERGE CANDIDATE/u);
        }
        assert.equal(tipContract(synchronizedHead, { ...localEnv, CI: 'true' }).status, 1);
        const unrelated = git(['commit-tree', repairTree, '-p', advancedBase], 'tree without sealed root ancestry\n');
        assert.equal(tipContract(unrelated).status, 1, '相同内容树不能替代 sealed root 祖先关系');
        const repairMerge = git(['commit-tree', repairTree, '-p', advancedBase, '-p', repair], 'retested repaired root descendant\n');
        assert.equal(verifyCandidate({ repo, trusted: advancedBase, candidate: repairMerge }).gateEpoch, 8);
        git(['branch', '-M', 'master']);
        git(['update-ref', 'refs/heads/master', repairMerge]);
        git(['update-ref', 'refs/remotes/origin/master', repairMerge]);
        git(['config', '--local', 'pixiv.release.trustedGateEpoch', '5']);
        git(['config', '--local', 'pixiv.release.trustedGateRef', advancedBase]);
        const adoptionEnv = { ...process.env }; delete adoptionEnv.CI;
        const repairedAdoption = spawnSync(process.execPath,
            [path.join(CORE_DIRECTORY, 'release-gate-trust.mjs'), '--adopt-root', '--ref', repairMerge],
            { cwd: repo, env: adoptionEnv, encoding: 'utf8' });
        assert.equal(repairedAdoption.status, 0, repairedAdoption.stderr || repairedAdoption.stdout);
        assert.equal(git(['config', '--get', 'pixiv.release.trustedGateRef']), repairMerge);
        fs.unlinkSync(repairFile);
        git(['update-ref', 'refs/heads/master', root]);
        git(['read-tree', root]);
        git(['update-ref', 'refs/remotes/origin/master', base]);
        for (const request of [
            { event: 'pull_request', candidate: merge, prBase: base, prHead: root },
            { event: 'push', candidate: root, ref: 'refs/heads/feature' },
            { event: 'workflow_dispatch', candidate: root },
            { event: 'workflow_call', candidate: root, inputBase: base },
        ]) assert.equal(resolveTrustedBase({ repo, ...request }).base, base);
        assert.throws(() => resolveTrustedBase({ repo, event: 'pull_request', candidate: merge, prBase: root, prHead: base }));
        assert.throws(() => resolveTrustedBase({ repo, event: 'workflow_call', candidate: root, inputBase: root }));
        git(['remote', 'add', 'origin', repo]);
        const f = fixture();
        f.run.head_sha = root;
        f.run.referenced_workflows[0].sha = base;
        f.proof = { ...f.proof, base, head: root, merge };
        f.jobs.forEach((job) => { job.head_sha = root; });
        const originalJobs = structuredClone(f.jobs);
        f.jobs.forEach((job) => { job.id += 100; job.run_attempt = 2; });
        Object.assign(f.jobs[0], { started_at: '2026-09-05T08:02:10Z', completed_at: '2026-09-05T08:03:00Z' });
        Object.assign(f.jobs[0].steps[0], { started_at: f.jobs[0].started_at, completed_at: f.jobs[0].completed_at });
        const contractId = f.jobs.find((job) => job.name === 'quality-gate / trusted-gate-contract').id;
        const api = (endpoint, options = {}) => {
            if (endpoint.endsWith('/workflows/999')) return f.workflow;
            if (endpoint.endsWith('/actions/runs/123')) return f.run;
            if (endpoint.includes(`/actions/jobs/${contractId}/logs`)) return `GATE_EXECUTION ${JSON.stringify(f.proof)}`;
            if (endpoint.endsWith(`/git/commits/${merge}`)) return { sha: merge, tree: { sha: tree }, parents: [{ sha: base }, { sha: root }] };
            if (endpoint.endsWith('/attempts/2')) return f.run;
            if (endpoint.endsWith('/attempts/1')) return { ...f.run, run_attempt: 1, run_started_at: '2026-09-05T08:00:00Z' };
            if (options.pages && endpoint.includes('/attempts/2/jobs')) return [{ total_count: 6, jobs: f.jobs }];
            if (options.pages && endpoint.includes('/attempts/1/jobs')) return [{ total_count: 6, jobs: originalJobs }];
            if (options.pages && endpoint.includes('/jobs?filter=latest')) return [{ total_count: 6, jobs: f.jobs }];
            throw new Error(`unexpected test API request: ${endpoint}`);
        };
        f.run.name = 'PR #42';
        const evidence = await inspectRun({ repo, runId: 123, api, core });
        assert.equal(evidence.merge, merge);
        assert.equal(evidence.attempt, 2);
        const regenerated = git(['commit-tree', tree, '-p', base, '-p', root], 'regenerated PR merge\n');
        const regeneratedApi = (endpoint, options) => {
            if (endpoint.endsWith('/pulls/42')) return { number: 42, state: 'open',
                base: { sha: base, ref: 'master', repo: { id: 1089943605 } },
                head: { sha: root, ref: 'feature', repo: { id: 12345 } }, merge_commit_sha: regenerated };
            if (endpoint.endsWith(`/git/commits/${regenerated}`)) return { sha: regenerated,
                tree: { sha: tree }, parents: [{ sha: base }, { sha: root }] };
            if (endpoint.includes('/workflows/pr-quality-gate.yml/runs')) return [{ total_count: 1, workflow_runs: [f.run] }];
            return api(endpoint, options);
        };
        assert.equal((await checkEvent({ repo, eventName: 'workflow_run', core, api: regeneratedApi,
            event: { workflow_run: { id: 123 } } })).merge, merge, '保留真实执行 M 作为主线复验入口');
        const integrated = git(['commit-tree', tree, '-p', base, '-p', root], 'actual integrated merge\n');
        const mergedPr = { number: 42, state: 'closed', merged_at: '2026-09-05T09:00:00Z', merge_commit_sha: integrated,
            base: { ref: 'master', repo: { id: 1089943605 } }, head: { sha: root, ref: 'feature', repo: { id: 12345 } } };
        let prReads = 0;
        const inspectionRace = await checkEvent({ repo, eventName: 'workflow_run', core,
            event: { workflow_run: { id: 123 } }, api: (endpoint, options) => {
                if (endpoint.endsWith('/pulls/42') && ++prReads > 1) return { ...mergedPr, merged: true };
                if (endpoint.endsWith(`/git/commits/${integrated}`)) return { sha: integrated,
                    tree: { sha: tree }, parents: [{ sha: base }, { sha: root }] };
                return regeneratedApi(endpoint, options);
            } });
        assert.equal(prReads, 2);
        assert.equal(inspectionRace.ignored, true, '证据校验过程中完成的同一合并属于迟到事件');
        assert.equal(inspectionRace.merge, undefined, '迟到事件不再请求签发准入检查');
        const masterApi = (endpoint, options) => {
            if (endpoint.endsWith(`/git/commits/${integrated}`)) return { ...f.merge, sha: integrated,
                tree: { sha: tree }, parents: [{ sha: base }, { sha: root }] };
            if (endpoint.includes(`/commits/${integrated}/pulls`)) return [[mergedPr]];
            if (endpoint.includes('/workflows/pr-quality-gate.yml/runs')) return [{ total_count: 2, workflow_runs: [
                { ...f.run, id: 124, display_title: 'PR #43', pull_requests: [] }, { ...f.run, pull_requests: [] },
            ] }];
            if (endpoint.includes('/check-runs?')) return [{ total_count: roles.length, check_runs: roles.map((name, id) => ({
                id: id + 1000, name, head_sha: merge, status: 'completed', conclusion: 'success', app: { id: 4837005 },
                details_url: 'https://github.com/Sywyar/PixivDownloader/actions/runs/123/attempts/2',
            })) }];
            return api(endpoint, options);
        };
        assert.equal((await checkEvent({ repo, eventName: 'push', core, api: masterApi,
            event: { ref: 'refs/heads/master', before: base, after: integrated } })).integrated, integrated);
        await assert.rejects(inspectRun({ repo, runId: 123, core, api: (endpoint, options) => {
            const response = api(endpoint, options);
            return endpoint.endsWith('/actions/runs/123') ? { ...response, display_title: 'PR #43' } : response;
        } }), /PR association differs/u);
        await assert.rejects(inspectRun({ repo, runId: 123, core, api: (endpoint, options) => {
            const response = api(endpoint, options);
            return endpoint.endsWith('/attempts/1') ? { ...response, referenced_workflows: [] } : response;
        } }), /different workflow source/u);
        await assert.rejects(inspectRun({ repo, runId: 123, core, api: (endpoint, options) => {
            if (endpoint.includes(`/actions/jobs/${contractId}/logs`)) {
                return `GATE_EXECUTION ${JSON.stringify({ ...f.proof, attempt: '2' })}`;
            }
            return api(endpoint, options);
        } }), /different job attempt/u);
        git(['branch', '-M', 'master']);
        git(['update-ref', 'refs/heads/master', merge]);
        git(['read-tree', merge]);
        git(['update-ref', 'refs/remotes/origin/master', merge]);
        assert.equal(resolveTrustedBase({ repo, event: 'push', candidate: merge, before: base, ref: 'refs/heads/master' }).base, base);
        const later = git(['commit-tree', tree, '-p', merge], 'later protected merge\n');
        git(['update-ref', 'refs/remotes/origin/master', later]);
        for (const inputBase of [undefined, base]) {
            assert.equal(resolveTrustedBase({ repo, event: 'workflow_dispatch', candidate: merge, inputBase }).base, base);
        }
        const development = git(['commit-tree', tree, '-p', merge], 'development base\n');
        const contribution = git(['commit-tree', tree, '-p', development], 'fork contribution\n');
        const developmentMerge = git(['commit-tree', tree, '-p', development, '-p', contribution], 'fork PR to development\n');
        assert.equal(resolveTrustedBase({ repo, event: 'pull_request', candidate: developmentMerge,
            prBase: development, prHead: contribution }).base, merge);
        assert.throws(() => resolveTrustedBase({ repo, event: 'pull_request', candidate: developmentMerge,
            prBase: development, prHead: contribution, inputBase: development }), /protected predecessor/u);
        assert.equal(verifyCandidate({ repo, trusted: merge, candidate: developmentMerge }).gateEpoch, 8);
        git(['update-ref', 'refs/heads/master', later]);
        const outputDirectory = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv base output '));
        try {
            for (const workflowName of ['release.yml', 'publish-plugins.yml', 'build-stable-ffmpeg.yml']) {
                const doc = YAML.parse(fs.readFileSync(path.join(repo, '.github/workflows', workflowName), 'utf8'));
                const resolve = doc.jobs['trusted-base'].steps.find((step) => step.id === 'base');
                const output = path.join(outputDirectory, workflowName);
                const result = spawnSync('bash', ['-e', '-o', 'pipefail', '-c', resolve.run], {
                    cwd: repo, encoding: 'utf8', env: { ...process.env, DEFAULT_BRANCH: 'master',
                        GITHUB_SHA: merge, GITHUB_EVENT_NAME: 'workflow_dispatch', GITHUB_REF: 'refs/heads/master',
                        GITHUB_OUTPUT: output.replaceAll('\\', '/') },
                });
                assert.equal(result.status, 0, result.stderr);
                assert.equal(fs.readFileSync(output, 'utf8').trim(), `sha=${base}`);
            }
            const doc = YAML.parse(fs.readFileSync(path.join(repo, '.github/workflows/quality-gate.yml'), 'utf8'));
            const resolver = doc.jobs['trusted-gate-contract'].steps.find((step) => step.env?.EVENT_PR_BASE_REF);
            const output = path.join(outputDirectory, 'development-env');
            const result = spawnSync('bash', ['-e', '-o', 'pipefail', '-c', resolver.run], {
                cwd: repo, encoding: 'utf8', env: { ...process.env, DEFAULT_BRANCH: 'master',
                    GITHUB_SHA: developmentMerge, GITHUB_EVENT_NAME: 'pull_request', GITHUB_REF: 'refs/pull/42/merge',
                    EVENT_PR_BASE_SHA: development, EVENT_PR_HEAD_SHA: contribution, EVENT_PR_BASE_REF: 'refactor/feature',
                    RUNNER_TEMP: outputDirectory.replaceAll('\\', '/'), GITHUB_ENV: output.replaceAll('\\', '/') },
            });
            assert.equal(result.status, 0, result.stderr);
            assert.match(fs.readFileSync(output, 'utf8'), new RegExp(`^BASE_SHA=${merge}$`, 'm'));
        } finally { fs.rmSync(outputDirectory, { recursive: true, force: true }); }
        git(['update-ref', 'refs/heads/master', merge]);
        git(['update-ref', 'refs/remotes/origin/master', merge]);
        git(['config', '--local', 'pixiv.release.trustedGateEpoch', '5']);
        git(['config', '--local', 'pixiv.release.trustedGateRef', base]);
        const env = { ...process.env };
        delete env.CI;
        const adopted = spawnSync(process.execPath,
            [path.join(CORE_DIRECTORY, 'release-gate-trust.mjs'), '--adopt-root', '--ref', merge],
            { cwd: repo, env, encoding: 'utf8' });
        assert.equal(adopted.status, 0, adopted.stderr || adopted.stdout);
        assert.equal(git(['config', '--get', 'pixiv.release.trustedGateEpoch']), '8');
        assert.equal(git(['config', '--get', 'pixiv.release.trustedGateRef']), merge);
        assert.equal(fs.existsSync(path.join(repo, '.git/config.lock')), false);
        const full = { ...f.run, event: 'workflow_dispatch', head_branch: 'master', head_sha: merge,
            path: '.github/workflows/quality-gate.yml', name: 'Manual verification', referenced_workflows: [] };
        const fullJobs = f.jobs.map((job) => ({ ...job, name: job.name.replace('quality-gate / ', ''), head_sha: merge }));
        const originalFullJobs = originalJobs.map((job) => ({ ...job, name: job.name.replace('quality-gate / ', ''), head_sha: merge }));
        const fullApi = (endpoint, options = {}) => {
            if (endpoint.endsWith('/workflows/999')) return { id: 999, name: 'Quality Gate', path: full.path };
            if (endpoint.includes('/workflows/pr-quality-gate.yml/runs')) return [{ total_count: 0, workflow_runs: [] }];
            if (endpoint.includes('/workflows/quality-gate.yml/runs')) return [{ total_count: 1, workflow_runs: [full] }];
            if (endpoint.endsWith('/actions/runs/123') || endpoint.endsWith('/attempts/2')) return full;
            if (endpoint.endsWith('/attempts/1')) return { ...full, run_attempt: 1, run_started_at: '2026-09-05T08:00:00Z' };
            if (endpoint.endsWith(`/git/commits/${merge}`)) return { sha: merge, tree: { sha: tree }, parents: [{ sha: base }, { sha: root }] };
            if (options.pages && endpoint.includes('/attempts/2/jobs')) return [{ total_count: 6, jobs: fullJobs }];
            if (options.pages && endpoint.includes('/attempts/1/jobs')) return [{ total_count: 6, jobs: originalFullJobs }];
            if (options.pages && endpoint.includes('/jobs?filter=latest')) return [{ total_count: 6, jobs: fullJobs }];
            throw new Error(`unexpected full-gate API request: ${endpoint}`);
        };
        assert.equal(inspectFullRun({ repo, runId: 123, candidate: merge, api: fullApi, core }).integrated, merge);
        full.head_branch = 'v1.14.0';
        assert.equal(inspectFullRun({ repo, runId: 123, candidate: merge, api: fullApi, core }).integrated, merge);
        full.head_sha = later; full.head_branch = 'feature';
        assert.equal(inspectFullRun({ repo, runId: 123, candidate: later, api: fullApi, core }).ignored, true);
        full.head_sha = merge; full.head_branch = 'master';
        const recovered = await checkEvent({ repo, eventName: 'push', event: { ref: 'refs/heads/master', before: base, after: merge }, api: fullApi, core });
        assert.equal(recovered.verification, 'same-commit-full-quality-gate');
        assert.throws(() => inspectFullRun({ repo, runId: 123, candidate: root, api: fullApi, core }), /same protected master commit/u);
        fullJobs[0].conclusion = 'skipped';
        assert.throws(() => inspectFullRun({ repo, runId: 123, candidate: merge, api: fullApi, core }), /unsuccessful/u);
        fullJobs[0].conclusion = 'success';
        const wrong = git(['commit-tree', tree, '-p', root, '-p', base], 'wrong parent order\n');
        assert.throws(() => verifyCandidate({ repo, trusted: base, candidate: wrong }), /two-parent merge/u);
        fs.appendFileSync(path.join(repo, 'scripts/ci/release-gate-verifier.mjs'), '\n// changed authority\n');
        const unapproved = commit('unapproved core');
        assert.throws(() => verifyCandidate({ repo, trusted: base, candidate: unapproved }), /unapproved admission core/u);
        git(['update-ref', 'refs/remotes/origin/master', unapproved]);
        const rejected = spawnSync(process.execPath,
            [path.join(CORE_DIRECTORY, 'release-gate-trust.mjs'), '--advance', '--ref', unapproved],
            { cwd: repo, env, encoding: 'utf8' });
        assert.equal(rejected.status, 1, rejected.stderr);
        assert.equal(git(['config', '--get', 'pixiv.release.trustedGateEpoch']), '8');
        assert.equal(git(['config', '--get', 'pixiv.release.trustedGateRef']), merge);
        fs.writeFileSync(path.join(repo, 'scripts/ci/release-gate-verifier.mjs'),
            fs.readFileSync(path.join(CORE_DIRECTORY, 'release-gate-verifier.mjs')));
        git(['update-ref', 'refs/remotes/origin/master', merge]);
        const branch = git(['symbolic-ref', 'HEAD']);
        git(['update-ref', branch, merge]);
        const workflow = path.join(repo, '.github/workflows/quality-gate.yml');
        fs.writeFileSync(workflow, fs.readFileSync(workflow, 'utf8').replace(
            'mvn -B -ntp test', 'mvn -ntp -B test'));
        const maintenance = commit('ordinary command ordering');
        assert.equal(verifyCandidate({ repo, trusted: merge, candidate: maintenance }).gateEpoch, 8);
        const extraPath = path.join(repo, '.github/workflows/diagnostics.yml');
        const extra = { name: 'Diagnostics', on: { workflow_dispatch: {} }, permissions: { contents: 'read' },
            jobs: { report: { 'runs-on': 'ubuntu-latest', if: 'always()', steps: [{ run: 'echo report' }] } } };
        fs.writeFileSync(extraPath, YAML.stringify(extra));
        assert.equal(verifyCandidate({ repo, trusted: merge, candidate: commit('read-only diagnostics') }).gateEpoch, 8);
        for (const mutate of [
            (doc) => { doc.env = { KEY: '${{ secrets.PRODUCT_KEY }}' }; },
            (doc) => { doc.jobs.report.environment = 'release'; doc.jobs.report.permissions = { contents: 'write' }; },
            (doc) => {
                doc.jobs.gate = { uses: './.github/workflows/quality-gate.yml' };
                doc.jobs.report.needs = 'gate';
                doc.jobs.publish = { needs: 'report', environment: 'release', 'runs-on': 'ubuntu-latest',
                    permissions: { contents: 'write' }, steps: [{ run: 'echo publish' }] };
            },
        ]) {
            const changed = structuredClone(extra); mutate(changed);
            fs.writeFileSync(extraPath, YAML.stringify(changed));
            const candidate = commit('invalid privilege path');
            assert.throws(() => verifyCandidate({ repo, trusted: merge, candidate }),
                /diagnostics\.yml job .*privileged capabilities/u);
        }
        fs.unlinkSync(extraPath);
        const publisherPath = path.join(repo, '.github/workflows/gate-checks.yml');
        const publisher = fs.readFileSync(publisherPath, 'utf8');
        for (const mutate of [
            (doc) => { doc.jobs.checks.env = { KEY: '${{ secrets.PRODUCT_KEY }}' }; },
            (doc) => { doc.jobs.checks.permissions = { contents: 'write' }; },
            (doc) => { doc.jobs.checks.steps.find((step) => step.with?.['client-id']).with['permission-contents'] = 'write'; },
        ]) {
            const changed = YAML.parse(publisher); mutate(changed);
            fs.writeFileSync(publisherPath, YAML.stringify(changed));
            assert.throws(() => verifyCandidate({ repo, trusted: merge, candidate: commit('invalid publisher privilege') }), /publisher/u);
        }
        fs.writeFileSync(publisherPath, publisher);
        const quality = YAML.parse(fs.readFileSync(workflow, 'utf8'));
        const helpers = structuredClone(quality);
        helpers.jobs.diagnostics = { 'runs-on': 'ubuntu-latest', if: 'always()', steps: [{ run: 'echo diagnostic' }] };
        helpers.jobs.matrix = { 'runs-on': '${{ matrix.os }}', strategy: { matrix: { os: ['ubuntu-latest', 'windows-latest'] } },
            steps: [{ run: 'echo helper' }] };
        fs.writeFileSync(workflow, YAML.stringify(helpers));
        assert.equal(verifyCandidate({ repo, trusted: merge, candidate: commit('ordinary quality helpers') }).gateEpoch, 8);
        fs.writeFileSync(workflow, YAML.stringify(quality));

        const wrapperFile = path.join(repo, '.github/workflows/wrapped-quality.yml');
        const consumerFile = path.join(repo, '.github/workflows/privileged-consumer.yml');
        const wrapper = { name: 'Wrapped quality', on: { workflow_call: {} }, permissions: { contents: 'read' }, jobs: {
            gate: { uses: './.github/workflows/quality-gate.yml' },
            noop: { 'runs-on': 'ubuntu-latest', steps: [{ run: 'true' }] },
        } };
        fs.writeFileSync(consumerFile, YAML.stringify({ name: 'Consumer', on: { workflow_dispatch: {} },
            permissions: { contents: 'read' }, jobs: { gate: { uses: './.github/workflows/wrapped-quality.yml' },
                publish: { needs: 'gate', environment: 'release', permissions: { contents: 'write' },
                    'runs-on': 'ubuntu-latest', steps: [{ run: 'true' }] } } }));
        for (const change of [
            (doc) => { doc.jobs.gate.if = 'false'; },
            (doc) => { doc.jobs.noop.if = 'false'; doc.jobs.gate.needs = 'noop'; },
        ]) {
            const doc = structuredClone(wrapper); change(doc);
            fs.writeFileSync(wrapperFile, YAML.stringify(doc));
            assert.throws(() => verifyCandidate({ repo, trusted: merge, candidate: commit('skippable wrapped quality') }), /before Quality Gate success/u);
        }
        fs.writeFileSync(wrapperFile, YAML.stringify(wrapper));
        assert.equal(verifyCandidate({ repo, trusted: merge, candidate: commit('unconditional wrapped quality') }).gateEpoch, 8);
        fs.unlinkSync(wrapperFile); fs.unlinkSync(consumerFile);

        const policyFile = path.join(repo, 'scripts/ci/release-gate-policy.json');
        const policyText = fs.readFileSync(policyFile, 'utf8');
        const promoted = JSON.parse(policyText);
        promoted.qualityGate.requiredJobs.push('new-required-test');
        promoted.ruleset.requiredChecks.push('new-required-test');
        promoted.ruleset.requiredCheckSources['new-required-test'] = 4837005;
        const newQuality = structuredClone(quality);
        newQuality.jobs['new-required-test'] = { 'runs-on': 'ubuntu-latest', steps: [{ run: 'false' }] };
        fs.writeFileSync(policyFile, JSON.stringify(promoted));
        fs.writeFileSync(workflow, YAML.stringify(newQuality));
        const requiredHead = commit('new required execution role');
        const requiredTree = git(['rev-parse', requiredHead + '^{tree}']);
        const requiredMerge = git(['commit-tree', requiredTree, '-p', merge, '-p', requiredHead], 'required role candidate\n');
        const required = fixture();
        required.run.head_sha = requiredHead;
        required.run.referenced_workflows[0].sha = merge;
        required.proof = { ...required.proof, base: merge, head: requiredHead, merge: requiredMerge };
        required.jobs.forEach((job) => { job.head_sha = requiredHead; });
        const requiredApi = (endpoint) => {
            if (endpoint.endsWith('/workflows/999')) return required.workflow;
            if (endpoint.endsWith('/actions/runs/123')) return required.run;
            if (endpoint.includes('/jobs?')) return [{ total_count: 6, jobs: required.jobs }];
            if (endpoint.endsWith('/logs')) return `GATE_EXECUTION ${JSON.stringify(required.proof)}`;
            if (endpoint.endsWith(`/git/commits/${requiredMerge}`)) return { sha: requiredMerge, tree: { sha: requiredTree },
                parents: [{ sha: merge }, { sha: requiredHead }] };
            throw new Error(`unexpected required-role API request: ${endpoint}`);
        };
        await assert.rejects(inspectRun({ repo, runId: 123, api: requiredApi, core }), /protected Quality Gate roles removed new-required-test/u);
        fs.writeFileSync(policyFile, policyText);
        quality.jobs['java-tests'].steps[0]['continue-on-error'] = '${{ true }}';
        fs.writeFileSync(workflow, YAML.stringify(quality));
        assert.throws(() => verifyCandidate({ repo, trusted: merge, candidate: commit('suppressed quality failure') }), /suppress/u);
    } finally {
        fs.rmSync(repo, { recursive: true, force: true });
    }
});
