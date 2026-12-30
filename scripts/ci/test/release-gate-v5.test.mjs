'use strict';

import { test, after } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { historicalGateFile, historicalWorkflows } from './lib/historical-gate.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', '..');
const historical = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv historical verifier '));
const VERIFIER = path.join(historical, 'release-gate-verifier.mjs');
fs.writeFileSync(VERIFIER, historicalGateFile(ROOT, 'scripts/ci/release-gate-verifier.mjs'));
after(() => fs.rmSync(historical, { recursive: true, force: true }));
const POLICY_REL = 'scripts/ci/release-gate-policy.json';

function git(root, args) {
    const result = spawnSync('git', args, { cwd: root, encoding: 'utf8' });
    if (result.status !== 0) throw new Error(result.stderr || result.stdout);
    return result.stdout.trim();
}

function copy(root, rel) {
    const target = path.join(root, ...rel.split('/'));
    fs.mkdirSync(path.dirname(target), { recursive: true });
    if (rel === 'package.json') fs.copyFileSync(path.join(ROOT, rel), target);
    else fs.writeFileSync(target, historicalGateFile(ROOT, rel));
}

function commit(root, message) {
    git(root, ['add', '-A']);
    git(root, ['commit', '-q', '-m', message]);
    return git(root, ['rev-parse', 'HEAD']);
}

function createBaseline() {
    const root = path.join(historical, 'baseline');
    fs.mkdirSync(root);
    git(root, ['init', '-q']);
    git(root, ['config', 'user.email', 'test@example.com']);
    git(root, ['config', 'user.name', 'test']);
    copy(root, POLICY_REL);
    const policy = JSON.parse(fs.readFileSync(path.join(root, POLICY_REL), 'utf8'));
    for (const rel of policy.protectedCore) copy(root, rel);
    for (const rel of historicalWorkflows(ROOT)) {
        copy(root, rel);
    }
    copy(root, 'package.json');
    const base = commit(root, 'trusted root');
    git(root, ['tag', 'release-gate-epoch-5-root', base]);
    git(root, ['update-ref', 'refs/remotes/origin/master', base]);
    return { root, base };
}

// 只复用未变异的历史提交，每个用例独占工作区、索引和引用。
const baseline = createBaseline();
function fixture() {
    const root = fs.mkdtempSync(path.join(historical, 'case '));
    fs.cpSync(baseline.root, root, { recursive: true });
    return { root, base: baseline.base };
}

function verify(root, candidate, trusted, extra = []) {
    const result = spawnSync(process.execPath, [VERIFIER, '--repo-root', root,
        '--candidate-ref', candidate, '--trusted-ref', trusted, ...extra], {
        cwd: root, encoding: 'utf8', maxBuffer: 32 * 1024 * 1024,
        env: { ...process.env, TRUSTED_GATE_PACKAGE_JSON: path.join(ROOT, 'package.json') },
    });
    assert.ifError(result.error);
    assert.ok(Number.isInteger(result.status), `Verifier terminated by ${result.signal}`);
    return result;
}

function mutatePolicy(root, mutate) {
    const file = path.join(root, ...POLICY_REL.split('/'));
    const policy = JSON.parse(fs.readFileSync(file, 'utf8'));
    mutate(policy);
    fs.writeFileSync(file, JSON.stringify(policy, null, 2) + '\n', 'utf8');
}

test('Epoch 5 root policy and immutable core pass the self-protection suite', () => {
    const f = fixture();
    try {
        const result = verify(f.root, f.base, f.base, ['--invariants']);
        assert.equal(result.status, 0, result.stderr);
    } finally {
        fs.rmSync(f.root, { recursive: true, force: true });
    }
});

test('candidate cannot shrink the immutable core or historical root registry', () => {
    for (const [reason, mutate] of [
        [/immutable core declaration/u, (policy) => policy.protectedCore.pop()],
        [/historical root/u, (policy) => delete policy.ruleset.roots['refs/tags/i18n-gate-epoch-2-root']],
    ]) {
        const f = fixture();
        try {
            mutatePolicy(f.root, mutate);
            const candidate = commit(f.root, 'weaken policy');
            const result = verify(f.root, candidate, f.base);
            assert.equal(result.status, 1, result.stderr);
            assert.match(result.stderr, reason);
        } finally {
            fs.rmSync(f.root, { recursive: true, force: true });
        }
    }
});

test('monotonic policy additions do not require another Epoch', () => {
    const f = fixture();
    try {
        mutatePolicy(f.root, (policy) => {
            policy.ruleset.requiredChecks.push('future-security-check');
            policy.ruleset.minimumApprovals = 1;
            policy.qualityGate.allowedPushExclusions = [];
        });
        const qualityGate = path.join(f.root, '.github', 'workflows', 'quality-gate.yml');
        fs.writeFileSync(qualityGate, fs.readFileSync(qualityGate, 'utf8')
            .replace('branches-ignore: [gh-pages]', 'branches-ignore: []'), 'utf8');
        const candidate = commit(f.root, 'strengthen policy');
        const result = verify(f.root, candidate, f.base);
        assert.equal(result.status, 0, result.stderr);
    } finally {
        fs.rmSync(f.root, { recursive: true, force: true });
    }
});

test('required predecessor-verifier jobs cannot retire without another Epoch', () => {
    const f = fixture();
    try {
        const qualityGate = path.join(f.root, '.github', 'workflows', 'quality-gate.yml');
        const body = fs.readFileSync(qualityGate, 'utf8')
            .replace(/\n  signature-guard:[\s\S]*?(?=\n  i18n-check:)/u, '\n');
        fs.writeFileSync(qualityGate, body, 'utf8');
        const candidate = commit(f.root, 'retire Epoch 4 bootstrap');
        const result = verify(f.root, candidate, f.base);
        assert.notEqual(result.status, 0);
        assert.match(result.stderr, /quality-gate\.yml jobs removed signature-guard/u);
    } finally {
        fs.rmSync(f.root, { recursive: true, force: true });
    }
});

test('all workflow files are discovered and write-capable jobs require Gate plus Environment', () => {
    const f = fixture();
    try {
        const workflow = path.join(f.root, '.github', 'workflows', 'manual-publish.yml');
        fs.writeFileSync(workflow, [
            'name: Manual publish',
            'on: workflow_dispatch',
            'permissions:',
            '  contents: write',
            'jobs:',
            '  publish:',
            '    runs-on: ubuntu-latest',
            '    steps:',
            '      - run: echo publish',
            '',
        ].join('\n'), 'utf8');
        const candidate = commit(f.root, 'add unsafe workflow');
        const result = verify(f.root, candidate, f.base);
        assert.notEqual(result.status, 0);
        assert.match(result.stderr, /manual-publish\.yml.*publish/u);
    } finally {
        fs.rmSync(f.root, { recursive: true, force: true });
    }
});

test('a new read-only workflow is ordinary maintenance', () => {
    const f = fixture();
    try {
        const workflow = path.join(f.root, '.github', 'workflows', 'manual-audit.yaml');
        fs.writeFileSync(workflow, [
            'name: Manual audit',
            'on: workflow_dispatch',
            'permissions:',
            '  contents: read',
            'jobs:',
            '  audit:',
            '    runs-on: ubuntu-latest',
            '    steps:',
            '      - run: echo audit',
            '',
        ].join('\n'), 'utf8');
        const candidate = commit(f.root, 'add read-only workflow');
        const result = verify(f.root, candidate, f.base);
        assert.equal(result.status, 0, result.stderr);
    } finally {
        fs.rmSync(f.root, { recursive: true, force: true });
    }
});

test('secret source names in ordinary workflows can change without another Epoch', () => {
    const f = fixture();
    try {
        const release = path.join(f.root, '.github', 'workflows', 'release.yml');
        const before = fs.readFileSync(release, 'utf8');
        const after = before.replace(/\$\{\{\s*secrets\.[A-Z_][A-Z0-9_]*\s*\}\}/u,
            '${{ secrets.RENAMED_RELEASE_TOKEN }}');
        assert.notEqual(after, before);
        fs.writeFileSync(release, after, 'utf8');
        const candidate = commit(f.root, 'rename secret sources');
        const result = verify(f.root, candidate, f.base);
        assert.equal(result.status, 0, result.stderr);
    } finally {
        fs.rmSync(f.root, { recursive: true, force: true });
    }
});

test('top-level writes, inherited secrets and modified trusted core fail closed', () => {
    for (const [reason, mutate] of [
        [/shared-snippets-check\.yml.*privileged/u, (root) => {
            const workflow = path.join(root, '.github', 'workflows', 'shared-snippets-check.yml');
            fs.writeFileSync(workflow, fs.readFileSync(workflow, 'utf8')
                .replace('contents: read', 'contents: write'), 'utf8');
        }],
        [/manual-secrets\.yml.*secrets: inherit/u, (root) => {
            const workflow = path.join(root, '.github', 'workflows', 'manual-secrets.yml');
            fs.writeFileSync(workflow, [
                'name: Secret pass-through',
                'on: workflow_dispatch',
                'permissions:',
                '  contents: read',
                'jobs:',
                '  call:',
                '    uses: ./.github/workflows/quality-gate.yml',
                '    secrets: inherit',
                '',
            ].join('\n'), 'utf8');
        }],
        [/bracket-secret\.yml.*privileged/u, (root) => {
            const workflow = path.join(root, '.github', 'workflows', 'bracket-secret.yml');
            fs.writeFileSync(workflow, [
                'name: Bracket secret',
                'on: workflow_dispatch',
                'permissions:',
                '  contents: read',
                'jobs:',
                '  publish:',
                '    runs-on: ubuntu-latest',
                "    env: { TOKEN: \"${{ secrets['TOKEN'] }}\" }",
                '    steps:',
                '      - run: echo publish',
                '',
            ].join('\n'), 'utf8');
        }],
        [/immutable release gate core changed.*release-gate-verifier/u, (root) => fs.appendFileSync(path.join(root, 'scripts', 'ci', 'release-gate-verifier.mjs'),
            '\n// candidate change\n', 'utf8')],
        [/no longer executes the protected predecessor verifier/u, (root) => {
            const workflow = path.join(root, '.github', 'workflows', 'quality-gate.yml');
            fs.writeFileSync(workflow, fs.readFileSync(workflow, 'utf8')
                .replaceAll('release-gate-verifier.mjs', 'candidate.mjs'), 'utf8');
        }],
        [/immutable release gate core changed.*resolve-trusted-base/u, (root) => fs.appendFileSync(path.join(root, 'scripts', 'ci', 'resolve-trusted-base.mjs'),
            '\n// candidate change\n', 'utf8')],
    ]) {
        const f = fixture();
        try {
            mutate(f.root);
            const candidate = commit(f.root, 'weaken authority');
            const result = verify(f.root, candidate, f.base);
            assert.equal(result.status, 1, result.stderr);
            assert.match(result.stderr, reason);
        } finally {
            fs.rmSync(f.root, { recursive: true, force: true });
        }
    }
});
