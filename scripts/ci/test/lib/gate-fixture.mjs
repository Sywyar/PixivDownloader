import { after } from 'node:test';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { historicalGateFile, historicalWorkflows } from './historical-gate.mjs';
import { createApproval, POLICY_PATH, APPROVAL_PATH, UPGRADE_DIRECTORY } from '../../gate-upgrade.mjs';

const ROOT = fileURLToPath(new URL('../../../../', import.meta.url));
const templates = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv-upgrade-'));
after(() => fs.rmSync(templates, { recursive: true, force: true }));

function repository(repo) {
    const git = (...args) => execFileSync('git', ['-C', repo, ...args], {
        encoding: 'utf8', windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'],
    }).trim();
    const write = (file, value) => {
        fs.mkdirSync(path.dirname(path.join(repo, file)), { recursive: true });
        fs.writeFileSync(path.join(repo, file), typeof value === 'string' ? value : JSON.stringify(value, null, 2) + '\n');
    };
    const json = (file) => JSON.parse(fs.readFileSync(path.join(repo, file), 'utf8'));
    const commit = (message) => { git('add', '.'); git('-c', 'commit.gpgsign=false', 'commit', '-qm', message); return git('rev-parse', 'HEAD'); };
    function prepare(nextEpoch) {
        const before = json(POLICY_PATH), next = json(UPGRADE_DIRECTORY + 'release-gate-policy.json');
        next.gateEpoch = nextEpoch; next.rootTag = `refs/tags/release-gate-epoch-${nextEpoch}-root`;
        next.ruleset.roots = { ...before.ruleset.roots,
            [next.rootTag]: { allowDeletion: false, allowNonFastForward: false, allowBypass: false } };
        write(UPGRADE_DIRECTORY + 'release-gate-policy.json', next);
        write(APPROVAL_PATH, createApproval({ repo, trusted: 'HEAD', changes: ['Reviewed credential semantics and upgrade contract'] }));
        const base = commit('approve inactive core');
        git('update-ref', 'refs/remotes/origin/master', base);
        return base;
    }
    function activate(base) {
        const record = json(APPROVAL_PATH);
        execFileSync(process.execPath, [path.join(ROOT, 'scripts/ci/gate-upgrade.mjs'),
            '--activate', '--repo-root', repo, '--trusted-ref', base], { cwd: repo, windowsHide: true });
        fs.cpSync(path.join(ROOT, '.github/workflows'), path.join(repo, '.github/workflows'), { recursive: true });
        const root = commit('activate approved core');
        git('-c', 'tag.gpgsign=false', 'tag', '-a', record.to.root.slice('refs/tags/'.length), '-m', 'fixture sealed root', root);
        const merge = git('commit-tree', `${root}^{tree}`, '-p', base, '-p', root, '-m', 'fixture integration');
        return { root, merge };
    }
    return { repo, git, write, json, commit, prepare, activate };
}

function createBaseline() {
    const { repo, git, write, commit } = repository(path.join(templates, 'initial'));
    fs.mkdirSync(repo);
    git('init', '-q', '-b', 'master');
    git('config', 'user.name', 'Gate test'); git('config', 'user.email', 'gate@example.invalid');
    git('config', 'commit.gpgsign', 'false'); git('config', 'tag.gpgsign', 'false');
    git('config', 'core.autocrlf', 'false'); git('config', 'core.hooksPath', 'no-hooks');
    for (const file of ['.github', 'package.json', 'package-lock.json', 'scripts/ci']) {
        fs.cpSync(path.join(ROOT, file), path.join(repo, file), { recursive: true });
    }
    const previous = historicalGateFile(ROOT, POLICY_PATH, 8).toString('utf8');
    write(POLICY_PATH, previous);
    for (const file of JSON.parse(previous).protectedCore) write(file, historicalGateFile(ROOT, file, 8).toString('utf8'));
    fs.rmSync(path.join(repo, '.github/workflows'), { recursive: true });
    for (const file of historicalWorkflows(ROOT, 8)) write(file, historicalGateFile(ROOT, file, 8).toString('utf8'));
    // 固定的旧核心验证准备提交；新协议的 epoch 由测试数据选择。
    const initial = commit('existing protected gate');
    git('-c', 'tag.gpgsign=false', 'tag', '-a', 'release-gate-epoch-8-root', '-m', 'fixture root', initial);
    git('update-ref', 'refs/remotes/origin/master', initial);
    return { repo, initial };
}

// 各阶段只复制已完成的真实仓库，所有候选变更和验证仍在各自的副本内执行。
let initial, approved, activated;
export function fixture(t, stage = 'initial') {
    initial ??= createBaseline();
    if (stage !== 'initial' && !approved) {
        const repo = path.join(templates, 'approved');
        fs.cpSync(initial.repo, repo, { recursive: true });
        approved = { ...initial, repo, base: repository(repo).prepare(17) };
    }
    if (stage === 'activated' && !activated) {
        const repo = path.join(templates, 'activated');
        fs.cpSync(approved.repo, repo, { recursive: true });
        activated = { ...approved, repo, ...repository(repo).activate(approved.base) };
    }
    const source = { initial, approved, activated }[stage];
    const repo = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv-upgrade-test-'));
    t.after(() => fs.rmSync(repo, { recursive: true, force: true }));
    fs.cpSync(source.repo, repo, { recursive: true });
    return { ...source, ...repository(repo) };
}
