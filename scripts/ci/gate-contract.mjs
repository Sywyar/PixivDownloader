#!/usr/bin/env node
'use strict';

import { execFileSync, spawnSync } from 'node:child_process';
import path from 'node:path';
import process from 'node:process';
import fs from 'node:fs';
import os from 'node:os';
import { withTrustedGate } from './trusted-gate-runner.mjs';
import { resolveTrustedBase } from './resolve-trusted-base.mjs';

const cliArgs = process.argv.slice(2);
const repoIndex = cliArgs.indexOf('--repo-root');
const dispatchRoot = path.resolve(repoIndex >= 0 ? cliArgs[repoIndex + 1] : process.cwd());

if (process.argv.length === 3 && process.argv[2] === '--version') {
    const policy = JSON.parse(fs.readFileSync(new URL('./release-gate-policy.json', import.meta.url), 'utf8'));
    console.log(`gate-contract ${policy.contractVersion}`);
} else if (!/^[1-9][0-9]*$/u.test(configuredEpoch(dispatchRoot))) {
    throw new Error('configured release Gate epoch is required');
} else {
    const args = cliArgs;
    const value = (name) => {
        const index = args.indexOf(name);
        return index >= 0 ? args[index + 1] : null;
    };
    const repo = path.resolve(value('--repo-root') || process.cwd());
    const snapshot = value('--candidate-snapshot');
    const trusted = snapshotBase(repo, git(repo, ['config', '--local', '--get', 'pixiv.release.trustedGateRef']), snapshot);
    let candidate = value('--candidate-ref');
    if (!candidate && ['index', 'worktree'].includes(snapshot)) {
        let tree;
        if (snapshot === 'index') tree = git(repo, ['write-tree']);
        else {
            const temporary = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv-gate-index-'));
            try {
                const env = { GIT_INDEX_FILE: path.join(temporary, 'index') };
                git(repo, ['read-tree', 'HEAD'], env);
                git(repo, ['add', '--all', '--', '.'], env);
                tree = git(repo, ['write-tree'], env);
            } finally { fs.rmSync(temporary, { recursive: true, force: true }); }
        }
        candidate = git(repo, ['commit-tree', tree, '-p', trusted], {
            GIT_AUTHOR_NAME: 'PixivDownloader Gate', GIT_AUTHOR_EMAIL: 'gate@localhost',
            GIT_COMMITTER_NAME: 'PixivDownloader Gate', GIT_COMMITTER_EMAIL: 'gate@localhost',
        }, 'local staged snapshot\n');
    }
    if (!candidate) throw new Error('--candidate-ref or --candidate-snapshot index is required');
    let candidateSha = git(repo, ['rev-parse', '--verify', `${candidate}^{commit}`]);
    let trustedSha = git(repo, ['rev-parse', '--verify', `${trusted}^{commit}`]);
    const policy = JSON.parse(git(repo, ['show', `${candidateSha}:scripts/ci/release-gate-policy.json`]));
    const localTip = !snapshot && process.env.CI !== 'true';
    if (localTip && policy.gateEpoch <= Number(configuredEpoch(repo))) {
        trustedSha = releasePushBase(repo, trustedSha, candidateSha, value('--push-ref'), policy.gateEpoch);
    }
    const crossesEpoch = epochAt(repo, trustedSha) !== policy.gateEpoch;
    if (localTip && crossesEpoch) {
        // 推送前按精确 tip 的树核对拟合并对象，保留首次准入的核心、根与双亲校验。
        const tip = candidateSha;
        candidateSha = git(repo, ['commit-tree', `${tip}^{tree}`, '-p', trustedSha, '-p', tip], {}, 'local proposed merge\n');
        console.log(`LOCAL MERGE CANDIDATE ${candidateSha} (tip ${tip})`);
    }
    withTrustedGate(repo, trustedSha, candidateSha, (directory, env) => {
        const verifyArgs = [path.join(directory, 'scripts/ci/release-gate-verifier.mjs'),
            '--repo-root', repo, '--candidate-ref', candidateSha];
        if (candidateSha === trustedSha) verifyArgs.push('--invariants');
        else verifyArgs.push('--trusted-ref', trustedSha);
        if (snapshot && crossesEpoch) verifyArgs.push('--local-feedback');
        if (args.includes('--signature')) verifyArgs.push('--signature');
        const result = spawnSync(process.execPath, verifyArgs,
            { cwd: repo, env, stdio: 'inherit', windowsHide: true });
        if (result.status !== 0) throw new Error('protected predecessor rejected the candidate');
    }, { localFeedback: Boolean(snapshot) && crossesEpoch });
    console.log(`GATE CONTRACT OK (candidate ${candidateSha})`);
}

function releasePushBase(repo, anchor, candidate, ref, epoch) {
    if (!ref || !/^refs\/(?:heads\/(?:hotfix|release)\/|tags\/v)/u.test(ref)) return anchor;
    const branch = git(repo, ['branch', '--show-current']);
    if (!/^(?:hotfix|release)\//u.test(branch) || git(repo, ['rev-parse', 'HEAD']) !== candidate) return anchor;
    if (ref !== 'refs/heads/' + branch) {
        if (!/^refs\/tags\/v(?:0|[1-9]\d{0,8})(?:\.(?:0|[1-9]\d{0,8})){2}(?:-beta\.[1-9]\d{0,8})?$/u.test(ref)
            || git(repo, ['cat-file', '-t', ref]) !== 'tag'
            || git(repo, ['rev-parse', ref + '^{commit}']) !== candidate) return anchor;
    }
    if (git(repo, ['merge-base', anchor, candidate]) === anchor) return anchor;

    // 历史发行分支使用正式 Release 的受保护前驱，并沿用切出时的 Epoch；共享锚点不回退。
    git(repo, ['merge-base', '--is-ancestor', anchor, 'refs/remotes/origin/master']);
    const { base } = resolveTrustedBase({ repo, candidate, event: 'push', ref });
    git(repo, ['merge-base', '--is-ancestor', base, anchor]);
    if (epochAt(repo, base) !== epoch) throw new Error('release predecessor must match the candidate gate epoch');
    return base;
}

// 主线升级后，仍在旧 Epoch 上的发行分支以切出点核对暂存内容。
function snapshotBase(repo, anchor, snapshot) {
    if (!snapshot || !/^(?:hotfix|release)\//u.test(git(repo, ['branch', '--show-current']))) return anchor;
    const base = git(repo, ['merge-base', 'HEAD', anchor]);
    return epochAt(repo, base) < epochAt(repo, anchor) ? base : anchor;
}

function epochAt(repo, ref) {
    return JSON.parse(git(repo, ['show', ref + ':scripts/ci/release-gate-policy.json'])).gateEpoch;
}

function git(root, args, env = {}, input) {
    return execFileSync('git', args, {
        cwd: root, encoding: 'utf8', stdio: ['pipe', 'pipe', 'pipe'], input,
        env: { ...process.env, ...env },
    }).trim();
}

function configuredEpoch(root) {
    try {
        return git(root, ['config', '--local', '--get', 'pixiv.release.trustedGateEpoch']);
    } catch {
        return '';
    }
}
