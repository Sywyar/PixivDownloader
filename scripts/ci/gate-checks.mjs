#!/usr/bin/env node
'use strict';

import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import YAML from 'yaml';
import { verifyProtectedCandidate } from './trusted-gate-runner.mjs';

const REPO = 'Sywyar/PixivDownloader';
const REPO_ID = 1089943605;
const APP_ID = 4837005;
const QUALITY = '.github/workflows/quality-gate.yml';
const CALLER = '.github/workflows/pr-quality-gate.yml';
const PREFIX = `repos/${REPO}`;
const MAX_RESPONSE = 32 * 1024 * 1024;

function fail(message) { throw new Error(message); }
function integer(value) {
    if (!/^[1-9][0-9]*$/u.test(String(value)) || !Number.isSafeInteger(Number(value))) fail('invalid GitHub object ID');
    return Number(value);
}
function sha(value) {
    if (!/^[0-9a-f]{40}$/u.test(value)) fail('invalid GitHub commit SHA');
    return value;
}
function git(repo, args) {
    return execFileSync('git', ['-C', repo, ...args], {
        encoding: 'utf8', windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: MAX_RESPONSE,
    }).trim();
}

export function github(endpoint, { pages = false, raw = false, method = 'GET', body, token } = {}) {
    const args = ['api', '--method', method, endpoint];
    if (pages) args.push('--paginate', '--slurp');
    if (raw) args.push('--allow-escape-sequences');
    if (body) args.push('--input', '-');
    const result = execFileSync('gh', args, {
        encoding: 'utf8', windowsHide: true, timeout: 60_000, maxBuffer: MAX_RESPONSE,
        stdio: ['pipe', 'pipe', 'pipe'], input: body ? JSON.stringify(body) : undefined,
        env: { ...process.env, ...(token ? { GH_TOKEN: token } : {}) },
    });
    return raw ? result : JSON.parse(result);
}

export function completePages(pages, key) {
    if (!Array.isArray(pages) || !pages.length) fail('missing API pages');
    const expected = pages[0].total_count;
    if (!Number.isSafeInteger(expected) || expected < 0 || pages.some((page) =>
        page.total_count !== expected || !Array.isArray(page[key]))) fail('inconsistent API pagination');
    const rows = pages.flatMap((page) => page[key]);
    if (rows.length !== expected) fail('incomplete API pagination');
    const ids = rows.filter((row) => row?.id !== undefined).map((row) => row.id);
    if (new Set(ids).size !== ids.length) fail('duplicated API pagination');
    return rows;
}

function assertRun(run) {
    integer(run.id); integer(run.run_attempt); sha(run.head_sha);
    if (run.repository?.id !== REPO_ID || run.repository?.full_name !== REPO
        || run.event !== 'pull_request' || run.path?.split('@')[0] !== CALLER
        || run.name !== 'Pull Request Quality Gate') fail('foreign or unexpected workflow run');
}

function readRun(runId, api) {
    const run = api(`${PREFIX}/actions/runs/${integer(runId)}`);
    if (run.id !== Number(runId)) fail('workflow response does not match the requested run');
    const workflow = api(`${PREFIX}/actions/workflows/${integer(run.workflow_id)}`);
    if (workflow.id !== run.workflow_id || workflow.path !== run.path?.split('@')[0]
        || typeof workflow.name !== 'string') fail('workflow metadata does not match the run');
    // run.name 可包含自定义运行标题；核心消费的是同一原生 workflow 的名称。
    return { ...run, name: workflow.name };
}

function expectedJobs(repo, ref) {
    const source = YAML.parse(git(repo, ['show', `${sha(ref)}:${QUALITY}`]));
    return Object.entries(source.jobs).filter(([, job]) => !job.uses && !job.strategy && job.if === undefined)
        .map(([id, job]) => job.name || id);
}

export async function inspectRun({ repo, runId, api = github, core }) {
    const run = readRun(runId, api);
    assertRun(run);
    const jobs = completePages(api(`${PREFIX}/actions/runs/${run.id}/jobs?filter=latest&per_page=100`,
        { pages: true }), 'jobs');
    const contract = jobs.filter((job) => job.name === 'quality-gate / trusted-gate-contract');
    if (contract.length !== 1) fail('missing or ambiguous protected contract job');
    const proof = core.parseExecutionProof(api(`${PREFIX}/actions/jobs/${integer(contract[0].id)}/logs`, { raw: true }));
    if (pullRequestNumber(run) !== Number(proof.pullRequest)) fail('run PR association differs from its execution proof');
    git(repo, ['fetch', '--no-tags', 'origin', sha(proof.merge)]);
    const read = (ref, rel) => git(repo, ['show', `${ref}:${rel}`]);
    const merge = api(`${PREFIX}/git/commits/${sha(proof.merge)}`);
    const caller = YAML.parse(read(proof.merge, CALLER));
    const evidence = core.verifyRunIdentity({ run, merge, caller, proof, protectedBase: proof.base });
    const policy = core.verifyCandidate({ repo, trusted: proof.base, candidate: proof.merge });
    core.verifyRunResults({ run, jobs, requiredJobs: policy.qualityGate.requiredJobs,
        expectedJobs: expectedJobs(repo, proof.base) });
    verifyAttempts(run, jobs, api, contract[0].id, Number(proof.attempt));
    return { ...evidence, pullRequest: integer(proof.pullRequest), checks: policy.ruleset.requiredChecks,
        status: 'completed', conclusion: 'success' };
}

export function verifyAttempts(run, jobs, api, proofJob, proofAttempt) {
    jobs = jobs.filter((job) => job.conclusion === 'success');
    // GitHub 会给复用的 job 分配新 ID；用原生执行时间与步骤记录追溯实际来源。
    const execution = (job) => {
        if (!Number.isFinite(Date.parse(job.started_at)) || !Number.isFinite(Date.parse(job.completed_at))
            || !Array.isArray(job.steps) || !job.steps.length) fail('missing job execution metadata');
        return JSON.stringify([job.name, job.run_id, job.head_sha, job.status, job.conclusion,
            job.started_at, job.completed_at, job.steps.map((step) => [step.number, step.name,
                step.status, step.conclusion, step.started_at, step.completed_at])]);
    };
    const executions = new Map(jobs.map((job) => [job.id, execution(job)]));
    const origins = new Map();
    for (let attempt = run.run_attempt; attempt > 0 && origins.size < jobs.length; attempt -= 1) {
        const current = api(`${PREFIX}/actions/runs/${run.id}/attempts/${attempt}`);
        const started = Date.parse(current.run_started_at);
        if (!Number.isFinite(started)) fail('missing attempt start time');
        const entries = completePages(api(`${PREFIX}/actions/runs/${run.id}/attempts/${attempt}/jobs?per_page=100`,
            { pages: true }), 'jobs');
        const retained = jobs.filter((job) => {
            if (origins.has(job.id) || Date.parse(job.started_at) < started) return false;
            const matches = entries.filter((entry) => entry.name === job.name && entry.status === 'completed'
                && entry.conclusion === 'success' && execution(entry) === executions.get(job.id));
            if (matches.length > 1) fail('ambiguous retained job execution');
            return matches.length === 1;
        });
        if (!retained.length) continue;
        const sources = (value) => (value.referenced_workflows || [])
            .map(({ path, sha, ref }) => JSON.stringify([path, sha, ref])).sort();
        if (current.head_sha !== run.head_sha || current.id !== run.id || current.run_attempt !== attempt
            || current.event !== run.event || current.path !== run.path
            || JSON.stringify(sources(current)) !== JSON.stringify(sources(run))) {
            fail('retained jobs used a different workflow source');
        }
        for (const job of retained) origins.set(job.id, attempt);
    }
    if (origins.size !== jobs.length) fail('cannot identify the execution attempt of every effective job');
    if (proofJob !== undefined && origins.get(proofJob) !== proofAttempt) {
        fail('execution record belongs to a different job attempt');
    }
    const latest = api(`${PREFIX}/actions/runs/${run.id}`);
    if (latest.run_attempt !== run.run_attempt || latest.status !== 'completed' || latest.conclusion !== 'success') {
        fail('workflow changed while its evidence was being verified');
    }
}

export function inspectFullRun({ repo, runId, candidate, api = github, core }) {
    const run = readRun(runId, api);
    integer(run.run_attempt);
    if (run.id !== Number(runId) || run.repository?.id !== REPO_ID || run.repository?.full_name !== REPO
        || run.event !== 'workflow_dispatch' || run.head_sha !== sha(candidate)
        || run.path?.split('@')[0] !== QUALITY || run.name !== 'Quality Gate') {
        fail('full verification must execute Quality Gate on the same protected master commit');
    }
    const runs = completePages(api(`${PREFIX}/actions/workflows/quality-gate.yml/runs?event=workflow_dispatch&head_sha=${candidate}&per_page=100`,
        { pages: true }), 'workflow_runs');
    if (!runs.length || Math.max(...runs.map((entry) => integer(entry.id))) !== run.id) fail('newer full verification superseded this run');
    git(repo, ['fetch', '--no-tags', 'origin', candidate]);
    if (git(repo, ['merge-base', candidate, 'refs/remotes/origin/master']) !== candidate) {
        return { ignored: true, reason: 'full Quality Gate candidate is not in protected master history', runId: run.id };
    }
    const parent = git(repo, ['rev-parse', `${candidate}^1`]);
    const policy = core.verifyCandidate({ repo, trusted: parent, candidate });
    const jobs = completePages(api(`${PREFIX}/actions/runs/${run.id}/jobs?filter=latest&per_page=100`,
        { pages: true }), 'jobs');
    core.verifyRunResults({ run, jobs, requiredJobs: policy.qualityGate.requiredJobs,
        expectedJobs: expectedJobs(repo, candidate), jobPrefix: '' });
    verifyAttempts(run, jobs, api);
    return { integrated: candidate, runId: run.id, attempt: run.run_attempt, verification: 'same-commit-full-quality-gate' };
}

function pullRequestNumber(run) {
    // fork 的原生关联可能为空；run-name 携带既有 PR 编号，只用于路由，成功仍须执行证明。
    const named = /^PR #([1-9][0-9]*)(?:\s|$)/u.exec(run.display_title || '');
    const numbers = [...new Set((run.pull_requests || []).map((pr) => integer(pr.number)))];
    if (named) return !numbers.length || numbers.includes(integer(named[1])) ? integer(named[1]) : undefined;
    return numbers.length === 1 ? numbers[0] : undefined;
}

function openPullRequest(run, api) {
    const number = pullRequestNumber(run);
    if (!number) fail('PR execution must identify its PR through run-name or native metadata');
    const pr = api(`${PREFIX}/pulls/${number}`);
    return pr.state === 'open' && pr.base?.ref === 'master'
        && pr.base?.repo?.id === REPO_ID && pr.head?.sha === run.head_sha
        && pr.head?.repo?.id === run.head_repository?.id && pr.head?.ref === run.head_branch ? pr : undefined;
}

function skippedCaller(run, api) {
    if (run.status !== 'completed') return false;
    const jobs = completePages(api(`${PREFIX}/actions/runs/${integer(run.id)}/jobs?filter=latest&per_page=100`,
        { pages: true }), 'jobs');
    return jobs.length === 1 && jobs[0].name === 'quality-gate' && jobs[0].status === 'completed'
        && jobs[0].conclusion === 'skipped' && jobs[0].head_sha === run.head_sha && jobs[0].run_id === run.id;
}

function latestExecution(runs, api) {
    // 纯文本编辑只产生跳过的调用；原有运行仍须完整证明同一合并候选。
    return runs.sort((a, b) => integer(b.id) - integer(a.id)).find((run) => !skippedCaller(run, api));
}

function latestPullRequestRun(run, number, api) {
    const runs = completePages(api(`${PREFIX}/actions/workflows/pr-quality-gate.yml/runs?event=pull_request&head_sha=${sha(run.head_sha)}&per_page=100`,
        { pages: true }), 'workflow_runs');
    const matching = runs.filter((entry) => pullRequestNumber(entry) === number
        && entry.head_branch === run.head_branch && entry.head_repository?.id === run.head_repository?.id);
    return latestExecution(matching, api);
}

function assertLatestPullRequestRun(run, number, api) {
    if (latestPullRequestRun(run, number, api)?.id !== run.id) {
        fail('a newer PR execution superseded this run');
    }
}

export async function checkEvent({ repo, event, eventName, core, api = github }) {
    const ownPolicy = JSON.parse(fs.readFileSync(path.join(repo, 'scripts/ci/release-gate-policy.json'), 'utf8'));
    if (eventName === 'workflow_run') {
        let run = readRun(event.workflow_run?.id, api);
        if (run.event === 'workflow_dispatch') {
            return inspectFullRun({ repo, runId: run.id, candidate: run.head_sha, api, core });
        }
        assertRun(run);
        const pr = openPullRequest(run, api);
        if (!pr) return { ignored: true, reason: 'no current master PR for this execution', runId: run.id };
        // 同一 head 的发布由原生 concurrency 串行化；迟到事件也核对最新运行，避免覆盖新结果。
        const latest = latestPullRequestRun(run, pr.number, api);
        if (!latest) return { ignored: true, reason: 'no quality execution for the current PR', runId: run.id };
        run = readRun(latest.id, api);
        assertRun(run);
        if (run.status !== 'completed' || run.conclusion !== 'success') {
            return { merge: sha(pr.merge_commit_sha), head: sha(pr.head.sha), base: sha(pr.base.sha),
                pullRequest: integer(pr.number), runId: run.id, attempt: run.run_attempt,
                checks: ownPolicy.ruleset.requiredChecks,
                status: run.status === 'completed' ? 'completed' : 'in_progress',
                conclusion: run.status === 'completed' ? 'failure' : null };
        }
        const evidence = await inspectRun({ repo, runId: run.id, api, core });
        if (assertCurrentEvidence(evidence, api, core) === null) {
            return { ignored: true, reason: 'PR merged with the verified parents and tree', runId: run.id };
        }
        return evidence;
    }
    if (eventName !== 'push' || event.ref !== 'refs/heads/master') fail('unsupported check event');
    const integrated = api(`${PREFIX}/git/commits/${sha(event.after)}`);
    if (integrated.parents?.length !== 2 || integrated.parents[0]?.sha !== event.before) {
        fail('master update is not the expected two-parent merge');
    }
    try {
    const head = sha(integrated.parents[1].sha);
    const pulls = api(`${PREFIX}/commits/${integrated.sha}/pulls?per_page=100`, { pages: true }).flat();
    const merged = pulls.filter((pr) => pr.merged_at && pr.merge_commit_sha === integrated.sha
        && pr.base?.ref === 'master' && pr.base?.repo?.id === REPO_ID && pr.head?.sha === head);
    if (merged.length !== 1) fail('integrated commit does not identify one merged master PR');
    const pr = merged[0];
    const runs = completePages(api(`${PREFIX}/actions/workflows/pr-quality-gate.yml/runs?event=pull_request&head_sha=${head}&per_page=100`,
        { pages: true }), 'workflow_runs').sort((a, b) => b.id - a.id);
    const selected = latestExecution(runs.filter((run) => pullRequestNumber(run) === pr.number
        && run.head_repository?.id === pr.head?.repo?.id && run.head_branch === pr.head?.ref), api);
    if (!selected) fail('no PR execution for the integrated head');
    const evidence = await inspectRun({ repo, runId: selected.id, api, core });
    core.verifyIntegratedTree(evidence, integrated);
    const checks = completePages(api(`${PREFIX}/commits/${evidence.merge}/check-runs?filter=latest&per_page=100`,
        { pages: true }), 'check_runs');
    if (evidence.pullRequest !== pr.number) fail('execution belongs to a different PR');
    core.verifyAppChecks({ checks, evidence, requiredChecks: evidence.checks });
    return { ...evidence, integrated: integrated.sha };
    } catch (prError) {
        return manualEvidence({ repo, candidate: integrated.sha, api, core, reason: `PR evidence unavailable: ${prError.message}` });
    }
}

function manualEvidence({ repo, candidate, api, core, reason }) {
    const full = completePages(api(`${PREFIX}/actions/workflows/quality-gate.yml/runs?event=workflow_dispatch&head_sha=${sha(candidate)}&per_page=100`,
        { pages: true }), 'workflow_runs').sort((a, b) => b.id - a.id);
    if (!full.length) fail(`${reason}; run the existing manual Quality Gate on this master commit`);
    const recovered = inspectFullRun({ repo, runId: full[0].id, candidate, api, core });
    if (recovered.integrated !== candidate) fail('full verification does not cover the protected merge');
    return recovered;
}

// 发布入口只复用同一主线合并已经证明的结果，其它来源由调用方执行完整 Quality Gate。
export async function sourceEvidence({ repo, candidate, core, api = github }) {
    const source = sha(candidate);
    if (git(repo, ['merge-base', source, 'refs/remotes/origin/master']) !== source) {
        fail('source commit is not in protected master history');
    }
    const [, before, head, ...others] = git(repo, ['rev-list', '--parents', '-n', '1', source]).split(' ');
    if (!head || others.length) fail('source commit is not a two-parent merge');
    // PR 使用合并前的门禁定义；定义改变后，只有本提交自己的完整运行能证明新内容。
    const definition = (ref) => git(repo, ['rev-parse', '--verify', `${ref}:${QUALITY}`]);
    if (definition(before) !== definition(source)) {
        return manualEvidence({ repo, candidate: source, api, core, reason: 'the merge changed the Quality Gate definition' });
    }
    return checkEvent({ repo, event: { ref: 'refs/heads/master', before, after: source }, eventName: 'push', core, api });
}

export function assertCurrentEvidence(evidence, api = github, core) {
    const run = readRun(evidence.runId, api);
    assertRun(run);
    const pr = api(`${PREFIX}/pulls/${integer(evidence.pullRequest)}`);
    const merged = pr.state === 'closed' && pr.merged === true && Boolean(pr.merged_at);
    const status = run.status === 'completed' ? 'completed' : 'in_progress';
    const conclusion = status === 'completed' ? (run.conclusion === 'success' ? 'success' : 'failure') : null;
    if (pr.number !== evidence.pullRequest || (pr.state !== 'open' && !merged) || pr.base?.repo?.id !== REPO_ID || pr.base?.ref !== 'master'
        || (!merged && pr.base?.sha !== evidence.base) || pr.head?.sha !== evidence.head
        || pr.head?.repo?.id !== run.head_repository?.id || pr.head?.ref !== run.head_branch
        || pullRequestNumber(run) !== evidence.pullRequest || run.run_attempt !== evidence.attempt || run.head_sha !== evidence.head
        || evidence.status !== status || evidence.conclusion !== conclusion) {
        fail('PR or execution changed before check publication completed');
    }
    assertLatestPullRequestRun(run, evidence.pullRequest, api);
    const currentMerge = sha(pr.merge_commit_sha);
    if (merged || currentMerge !== evidence.merge) {
        if (evidence.conclusion !== 'success' || !core) fail('changed PR merge needs protected execution evidence');
        const merge = api(`${PREFIX}/git/commits/${currentMerge}`);
        if (core.verifyIntegratedTree(evidence, merge) !== currentMerge) fail('PR merge response has a different identity');
    }
    // 合并后 base.sha 可随主线推进；实际 C 的双亲和树仍须由受保护核心核对。
    return merged ? null : currentMerge;
}

export function publishCurrentChecks(evidence, token, core, api = github) {
    if (assertCurrentEvidence(evidence, api, core) === null) return false;
    // 原被测 M 保留复验证据；PR 的原生检查关联使用稳定的 head，临时 M 可被 GitHub 重建。
    const targets = [...new Set([evidence.merge, evidence.head])];
    try {
        for (const target of targets) publishChecks(evidence, token, api, target);
        return assertCurrentEvidence(evidence, api, core) !== null;
    } catch (error) {
        // 多次 API 写入并非原子操作；重跑、更新或部分写入失败时撤销本轮全部目标的成功。
        let revokeError;
        for (const target of targets.toReversed()) {
            try { publishChecks({ ...evidence, status: 'completed', conclusion: 'failure' }, token, api, target); }
            catch (failure) { revokeError ??= failure; }
        }
        throw revokeError ? new AggregateError([error, revokeError], 'check publication and revocation failed') : error;
    }
}

export function publishChecks(evidence, token, api = github, target = evidence.merge) {
    if (!token) fail('missing App check token');
    const existing = completePages(api(`${PREFIX}/commits/${sha(target)}/check-runs?filter=latest&per_page=100`,
        { pages: true }), 'check_runs');
    for (const name of evidence.checks) {
        const matches = existing.filter((check) => check.name === name && check.app?.id === APP_ID);
        if (matches.length > 1) fail('ambiguous App check identity');
        const body = { name, status: evidence.status,
            details_url: `https://github.com/${REPO}/actions/runs/${integer(evidence.runId)}/attempts/${integer(evidence.attempt)}`,
            output: { title: evidence.conclusion === 'success' ? 'Protected execution verified' : 'Quality Gate has not succeeded',
                summary: evidence.conclusion === 'success'
                    ? `Verified PR head ${evidence.head}, base ${evidence.base}, merge ${evidence.merge} and tree ${evidence.tree}.`
                    : 'The current PR execution must finish successfully before these checks can pass.' } };
        if (evidence.conclusion) body.conclusion = evidence.conclusion;
        const result = matches.length
            ? api(`${PREFIX}/check-runs/${integer(matches[0].id)}`, { method: 'PATCH', body, token })
            : api(`${PREFIX}/check-runs`, { method: 'POST', body: { ...body, head_sha: target }, token });
        if (result.app?.id !== APP_ID || result.head_sha !== target || result.name !== name) {
            fail('check response does not match the configured authority and target');
        }
    }
}

async function main() {
    const args = process.argv.slice(2);
    const source = args[0] === '--source' && args.length === 2 ? args[1] : undefined;
    if (!source && args.some((arg) => arg !== '--publish')) fail('usage: gate-checks.mjs [--publish | --source <commit>]');
    const repo = process.cwd();
    const policy = JSON.parse(fs.readFileSync(path.join(repo, 'scripts/ci/release-gate-policy.json'), 'utf8'));
    const installedCore = await import(policy.gateEpoch === 5
        ? './gate-admission/release-gate-verifier.mjs' : './release-gate-verifier.mjs');
    const core = { ...installedCore, verifyCandidate: verifyProtectedCandidate };
    if (source) {
        // 查询失败不代表源码有问题；保留原因，由完整 Quality Gate 重新判断。
        let evidence;
        try { evidence = await sourceEvidence({ repo, candidate: source, core }); }
        catch (error) {
            const reason = error.message.replaceAll('%', '%25').replaceAll('\r', '%0D').replaceAll('\n', '%0A');
            console.log(`::notice title=Full Quality Gate required::${reason}`);
        }
        fs.appendFileSync(process.env.GITHUB_OUTPUT, `reusable=${Boolean(evidence)}\n`, 'utf8');
        if (evidence) console.log(JSON.stringify(evidence));
        return;
    }
    const event = JSON.parse(fs.readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8'));
    const evidence = await checkEvent({ repo, event, eventName: process.env.GITHUB_EVENT_NAME, core });
    if (process.env.GITHUB_OUTPUT && !process.argv.includes('--publish')) {
        fs.appendFileSync(process.env.GITHUB_OUTPUT, `publish=${Boolean(evidence.merge && process.env.GITHUB_EVENT_NAME === 'workflow_run')}\n`, 'utf8');
    }
    if (process.argv.includes('--publish')) {
        if (evidence.ignored) { console.log(JSON.stringify(evidence)); return; }
        if (process.env.GITHUB_EVENT_NAME !== 'workflow_run' || !evidence.merge) fail('master verification does not publish checks');
        if (!publishCurrentChecks(evidence, process.env.GATE_APP_TOKEN, core)) {
            console.log(JSON.stringify({ ignored: true, reason: 'PR merged with the verified parents and tree', runId: evidence.runId }));
            return;
        }
    }
    console.log(JSON.stringify(evidence));
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    main().catch((error) => { console.error(`gate-checks: ${error.message}`); process.exitCode = 1; });
}
