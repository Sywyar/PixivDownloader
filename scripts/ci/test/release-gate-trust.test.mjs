'use strict';

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import YAML from 'yaml';
import { historicalGateFile } from './lib/historical-gate.mjs';
import { fixture } from './lib/gate-fixture.mjs';
import { verifyUpgrade, selectGateFiles, POLICY_PATH } from '../gate-upgrade.mjs';
import { verifyProtectedCandidate } from '../trusted-gate-runner.mjs';
import { credentialSources, effectivePermissions, privilegedCredentials, workflowCredentialBindings } from '../gate-credentials.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', '..');
const CONTRACT = path.join(ROOT, 'scripts', 'ci', 'gate-contract.mjs');

function git(root, args) {
    return execFileSync('git', args, { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

function copy(root, rel) {
    const target = path.join(root, ...rel.split('/'));
    fs.mkdirSync(path.dirname(target), { recursive: true });
    if (['package.json', 'package-lock.json', '.gitignore'].includes(rel)) fs.copyFileSync(path.join(ROOT, rel), target);
    else fs.writeFileSync(target, historicalGateFile(ROOT, rel));
}

function commit(root, message) {
    git(root, ['add', '-A']);
    git(root, ['commit', '-q', '-m', message]);
    return git(root, ['rev-parse', 'HEAD']);
}

test('Epoch 5 adoption accepts the required Merge commit and verifies both Epochs', () => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv trust v5 '));
    const remote = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv trust v5 remote '));
    try {
        git(root, ['init', '-q']);
        git(root, ['config', 'user.email', 'test@example.com']);
        git(root, ['config', 'user.name', 'test']);
        copy(root, '.gitignore');
        copy(root, 'package.json');
        copy(root, 'package-lock.json');
        const oldPolicy = JSON.parse(fs.readFileSync(path.join(ROOT, 'scripts/i18n/gate-policy.json'), 'utf8'));
        const oldFiles = new Set([...oldPolicy.minimumTrustedVerifier.requiredFiles,
            ...oldPolicy.requiredWorkflowFiles, 'scripts/ci/github-ruleset-invariants.json',
            'scripts/ci/gate-contract.mjs']);
        for (const rel of oldFiles) copy(root, rel);
        fs.symlinkSync(path.join(ROOT, 'node_modules'), path.join(root, 'node_modules'),
            process.platform === 'win32' ? 'junction' : 'dir');
        const base = commit(root, 'Epoch 4 source');
        git(root, ['branch', '-M', 'master']);
        git(root, ['tag', 'i18n-gate-epoch-4-root', base]);

        git(root, ['switch', '-q', '-c', 'epoch-5']);
        copy(root, 'scripts/ci/release-gate-policy.json');
        const policy = JSON.parse(historicalGateFile(ROOT, 'scripts/ci/release-gate-policy.json').toString('utf8'));
        for (const rel of policy.protectedCore) copy(root, rel);
        for (const rel of Object.keys(policy.workflows)) copy(root, rel);
        commit(root, 'Epoch 5 candidate');
        git(root, ['switch', '-q', 'master']);
        git(root, ['merge', '--no-ff', '-q', '-m', 'Epoch 5 root', 'epoch-5']);
        const candidate = git(root, ['rev-parse', 'HEAD']);
        git(root, ['tag', 'release-gate-epoch-5-root', candidate]);

        git(remote, ['init', '--bare', '-q']);
        git(root, ['remote', 'add', 'origin', remote]);
        git(root, ['push', '-q', 'origin', `${candidate}:refs/heads/master`,
            'refs/tags/i18n-gate-epoch-4-root', 'refs/tags/release-gate-epoch-5-root']);
        git(root, ['update-ref', 'refs/remotes/origin/master', candidate]);
        git(root, ['config', '--local', 'pixiv.i18n.trustedGateEpoch', '4']);
        git(root, ['config', '--local', 'pixiv.i18n.trustedGateRef', base]);

        const env = { ...process.env };
        delete env.CI;
        const result = spawnSync(process.execPath, [path.join(root, 'scripts/ci/release-gate-trust.mjs'), '--adopt-root', '--ref', candidate], {
            cwd: root, env, encoding: 'utf8', maxBuffer: 32 * 1024 * 1024,
        });
        assert.equal(result.status, 0, result.stderr || result.stdout);
        assert.equal(git(root, ['config', '--local', '--get', 'pixiv.release.trustedGateEpoch']), '5');
        assert.equal(git(root, ['config', '--local', '--get', 'pixiv.release.trustedGateRef']), candidate);
        const contract = spawnSync(process.execPath, [CONTRACT, '--repo-root', root,
            '--candidate-ref', candidate], { cwd: root, env, encoding: 'utf8' });
        assert.equal(contract.status, 0, contract.stderr || contract.stdout);
        assert.match(contract.stdout, /TRUSTED RELEASE GATE 5 OK/u);
    } finally {
        fs.rmSync(root, { recursive: true, force: true });
        fs.rmSync(remote, { recursive: true, force: true });
    }
});

test('历史 hotfix 分支及其标签使用受保护的共同祖先且保留本地锚点', (t) => {
    const f = fixture(t);
    const policy = f.json(POLICY_PATH);
    f.git('commit', '--allow-empty', '-qm', 'advance protected master');
    const anchor = f.git('rev-parse', 'HEAD');
    f.git('update-ref', 'refs/remotes/origin/master', anchor);
    f.git('config', 'pixiv.release.trustedGateRef', anchor);
    f.git('config', 'pixiv.release.trustedGateEpoch', String(policy.gateEpoch));
    f.git('switch', '-qc', 'hotfix/test', f.initial);
    f.git('commit', '--allow-empty', '-qm', 'release fix');
    f.git('tag', '-a', 'v1.0.1', '-m', 'release fixture');
    const env = { ...process.env };
    delete env.CI;
    const verify = (ref) => execFileSync(process.execPath, [path.join(ROOT, 'scripts/ci/gate-contract.mjs'),
        '--repo-root', f.repo, '--candidate-ref', 'HEAD', '--push-ref', ref], {
        cwd: f.repo, env, encoding: 'utf8', windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'],
    });
    for (const ref of ['refs/heads/hotfix/test', 'refs/tags/v1.0.1']) {
        assert.match(verify(ref), /GATE CONTRACT OK/);
    }
    assert.equal(f.git('config', '--get', 'pixiv.release.trustedGateRef'), anchor);
    assert.throws(() => verify('refs/heads/topic'), /protected predecessor/);
    f.git('tag', 'v1.0.2');
    assert.throws(() => verify('refs/tags/v1.0.2'), /protected predecessor/);
    f.write(policy.protectedCore[0], '// modified candidate core\n');
    f.commit('change protected core');
    assert.throws(() => verify('refs/heads/hotfix/test'), /immutable release gate core changed/);
});

test('主线升级后，旧 Epoch 上的 hotfix 按切出点核对暂存与推送内容', (t) => {
    const f = fixture(t, 'activated');
    f.git('update-ref', 'refs/remotes/origin/master', f.merge);
    f.git('config', 'pixiv.release.trustedGateRef', f.merge);
    f.git('config', 'pixiv.release.trustedGateEpoch', '17');
    const env = { ...process.env };
    delete env.CI;
    const verify = (...args) => execFileSync(process.execPath, [path.join(ROOT, 'scripts/ci/gate-contract.mjs'),
        '--repo-root', f.repo, ...args], { cwd: f.repo, env, encoding: 'utf8', windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
    const staged = ['--candidate-snapshot', 'index'], push = ['--candidate-ref', 'HEAD', '--push-ref', 'refs/heads/hotfix/test'];
    f.git('switch', '-qc', 'hotfix/test', f.initial);
    const workflow = '.github/workflows/quality-gate.yml';
    f.write(workflow, fs.readFileSync(path.join(f.repo, workflow), 'utf8') + '# release fix\n');
    f.git('add', workflow);
    assert.match(verify(...staged), /TRUSTED RELEASE GATE 9 OK/);
    f.commit('release fix');
    assert.match(verify(...push), /TRUSTED RELEASE GATE 9 OK/);
    f.write('scripts/ci/release-gate-verifier.mjs', '// modified candidate core\n');
    f.git('add', '.');
    assert.throws(() => verify(...staged), /immutable release gate core changed/);
    f.commit('change protected core');
    assert.throws(() => verify(...push), /immutable release gate core changed/);
    f.git('switch', '-qc', 'topic', f.initial);
    f.git('commit', '--allow-empty', '-qm', 'stale topic');
    assert.throws(() => verify('--candidate-ref', 'HEAD', '--push-ref', 'refs/heads/topic'), /gate upgrade/);
});

test('Source Gate 只在受保护检查器给出证据时跳过完整门禁', async (t) => {
    const f = fixture(t, 'activated'), { merge } = f;
    const { validateSourceGate } = await import(pathToFileURL(path.join(f.repo, 'scripts/ci/release-gate-verifier.mjs')).href);
    const file = '.github/workflows/source-gate.yml';
    const source = () => YAML.parse(fs.readFileSync(path.join(ROOT, file), 'utf8'));
    assert.doesNotThrow(() => validateSourceGate(source()));
    const decision = (doc) => doc.jobs.evidence.steps.find(({ id }) => id === 'evidence');
    for (const [name, mutate] of Object.entries({
        '独立触发': (doc) => { doc.on.workflow_dispatch = {}; },
        '替换默认 shell': (doc) => { doc.defaults = { run: { shell: 'true {0}' } }; },
        '证据作业可跳过': (doc) => { doc.jobs.evidence.if = 'false'; },
        '证据失败被忽略': (doc) => { decision(doc)['continue-on-error'] = true; },
        '证据步骤可跳过': (doc) => { decision(doc).if = 'false'; },
        '替换步骤 shell': (doc) => { decision(doc).shell = 'true {0}'; },
        '写死证据输出': (doc) => { doc.jobs.evidence.outputs.reusable = 'true'; },
        '替换检查命令': (doc) => { decision(doc).run = 'echo reusable=true >> "$GITHUB_OUTPUT"'; },
        '移除检查步骤': (doc) => { delete decision(doc).id; },
        '使用候选自己的检查器': (doc) => { doc.jobs.evidence.steps[0].with.ref = '${{ github.sha }}'; },
        '从其它仓库取检查器': (doc) => { doc.jobs.evidence.steps[0].with.repository = 'someone/fork'; },
        '检查前改写检查器': (doc) => { doc.jobs.evidence.steps.splice(3, 0, { run: 'git checkout "$GITHUB_SHA" -- scripts' }); },
        '注入 Node 参数': (doc) => { decision(doc).env.NODE_OPTIONS = '--import ./x.mjs'; },
        '重定向检出来源': (doc) => { doc.jobs.evidence.steps[0].env.GIT_CONFIG_COUNT = '1'; },
        '条件恒为假': (doc) => { doc.jobs['quality-gate'].if = 'false'; },
        '条件反转': (doc) => { doc.jobs['quality-gate'].if = "needs.evidence.outputs.reusable == 'false'"; },
        '门禁不依赖证据': (doc) => { delete doc.jobs['quality-gate'].needs; },
        '门禁失败被忽略': (doc) => { doc.jobs['quality-gate']['continue-on-error'] = true; },
        '替换门禁': (doc) => { doc.jobs['quality-gate'].uses = './.github/workflows/build-cache.yml'; },
        '移除门禁': (doc) => { delete doc.jobs['quality-gate']; },
    })) {
        const doc = source();
        mutate(doc);
        assert.throws(() => validateSourceGate(doc), /source evidence|Source Gate|full Quality Gate/, name);
    }

    f.git('reset', '--hard', merge); f.git('update-ref', 'refs/remotes/origin/master', merge);
    const verify = (message) => verifyProtectedCandidate({ repo: f.repo, trusted: merge, candidate: f.commit(message) });
    const entry = '.github/workflows/build-stable-ffmpeg.yml';
    const release = YAML.parse(fs.readFileSync(path.join(f.repo, entry), 'utf8'));
    release.jobs['quality-gate'].uses = './' + file;
    release.jobs['quality-gate'].permissions = { contents: 'read', actions: 'read', checks: 'read', 'pull-requests': 'read' };
    f.write(entry, YAML.stringify(release));
    const doc = source();
    doc.jobs.candidates = { needs: 'evidence', if: "needs.evidence.outputs.reusable == 'true'",
        'runs-on': 'ubuntu-latest', steps: [{ run: 'echo candidate' }] };
    f.write(file, YAML.stringify(doc));
    assert.equal(verify('release through reused evidence').gateEpoch, 17);
    doc.jobs.candidates.steps[0].env = { KEY: '${{ secrets.PRODUCT_KEY }}' };
    f.write(file, YAML.stringify(doc));
    assert.throws(() => verify('credentials before verification'), /privileged capabilities/);
    f.git('rm', '-qf', file);
    assert.throws(() => verify('remove source gate'), /source-gate\.yml/);
});

test('候选声明、来源、核心字节、依赖、文件模式和 root 不能替代前驱授权', (t) => {
    const f = fixture(t, 'activated'), { base, root, merge } = f;
    const options = { repo: f.repo, trusted: base, candidate: merge };
    assert.doesNotThrow(() => verifyUpgrade(options));
    assert.throws(() => selectGateFiles({ repo: f.repo, trusted: root, candidate: merge }), /protected predecessor/);
    assert.throws(() => verifyUpgrade({ ...options, trusted: f.initial }), /approval|source|match/);
    for (const file of ['scripts/ci/release-gate-verifier.mjs', 'scripts/ci/gate-credentials.mjs', 'package-lock.json']) {
        f.git('reset', '--hard', root);
        f.write(file, fs.readFileSync(path.join(f.repo, file), 'utf8') + '\n');
        const tampered = f.commit('tampered candidate');
        assert.throws(() => verifyUpgrade({ ...options, candidate: tampered }), /approved bytes/);
    }
    f.git('reset', '--hard', root);
    f.git('update-index', '--chmod=+x', 'scripts/ci/release-gate-verifier.mjs');
    f.git('-c', 'commit.gpgsign=false', 'commit', '-qm', 'tampered executable mode');
    assert.throws(() => verifyUpgrade({ ...options, candidate: 'HEAD' }), /approved bytes/);
    f.git('tag', '-d', 'release-gate-epoch-17-root');
    f.git('-c', 'tag.gpgsign=false', 'tag', 'release-gate-epoch-17-root', root);
    assert.throws(() => verifyUpgrade(options), /annotated/);
});

test('内置令牌别名、混合秘密、字面量、OIDC 与运行时令牌按来源分类', () => {
    for (const value of ['${{ github.token }}', '${{ secrets.GITHUB_TOKEN }}', "${{ GiThUb['ToKeN'] }}", "${{ secrets['GITHUB_TOKEN'] }}"]) {
        assert.deepEqual([...credentialSources(value)], ['github']);
        assert.equal(privilegedCredentials(value, { contents: 'read' }), false);
    }
    for (const value of ["${{ github.token || secrets.PAT }}", "${{ secrets['PAT'] }}", '${{ toJSON(secrets) }}', '${{ secrets[inputs.name] }}']) {
        assert.equal(privilegedCredentials(value, { contents: 'read' }), true);
    }
    assert.deepEqual([...credentialSources("${{ format('secrets github.token {0}', github.repository) }} GITHUB_TOKEN")], []);
    assert.equal(privilegedCredentials('${{ github.token }}', 'read-all', { contents: 'write' }), true);
    assert.equal(privilegedCredentials('${{ github.token }}', { contents: 'write' }, { contents: 'read' }), false);
    assert.equal(privilegedCredentials({}, { 'id-token': 'write' }), true);
    assert.equal(privilegedCredentials('${{ env.ACTIONS_ID_TOKEN_REQUEST_TOKEN }}', {}), true);
    assert.equal(privilegedCredentials('${{ env.ACTIONS_RUNTIME_TOKEN }}', {}), true);
    assert.deepEqual(effectivePermissions({ contents: 'write' }, {}, { contents: 'read' }), { contents: 'none', 'id-token': 'none' });
    assert.equal(effectivePermissions('write-all', undefined, { contents: 'read' }).contents, 'read');
    const doc = { jobs: {
        mint: { steps: [{ id: 'app', uses: 'actions/create-github-app-token@' + 'a'.repeat(40) }],
            outputs: { credential: '${{ steps.app.outputs.token }}', ordinary: '${{ steps.app.outputs.app-slug }}' } },
        consume: { env: { TOKEN: "${{ needs['mint'].outputs.credential }}" } },
    } };
    const bindings = workflowCredentialBindings(doc).get('consume');
    assert.equal(privilegedCredentials(doc.jobs.consume, { contents: 'read' }, undefined, bindings), true);
    assert.equal(privilegedCredentials('${{ needs.mint.outputs.ordinary }}', {}, undefined, bindings), false);
    assert.equal(privilegedCredentials('${{ steps.unknown.outputs.token }}', {}), false);
});

test('真实 workflow 审查允许只读内置令牌，并拒绝 composite 隐藏秘密和未门控写权限', (t) => {
    const f = fixture(t, 'activated'), { merge } = f;
    f.git('reset', '--hard', merge); f.git('update-ref', 'refs/remotes/origin/master', merge);
    const action = '.github/actions/gate-credential-fixture/action.yml';
    const workflow = '.github/workflows/gate-credential-fixture.yml';
    f.write(action, "name: fixture\nruns:\n  using: composite\n  steps:\n    - shell: bash\n      run: echo ok\n      env:\n        GH_TOKEN: ${{ secrets['GITHUB_TOKEN'] }}\n");
    f.write(workflow, "name: fixture\non: workflow_dispatch\npermissions:\n  contents: read\njobs:\n  build:\n    runs-on: ubuntu-latest\n    steps:\n      - uses: ./.github/actions/gate-credential-fixture\n");
    const allowed = f.commit('read-only composite');
    assert.equal(verifyProtectedCandidate({ repo: f.repo, trusted: merge, candidate: allowed }).gateEpoch, 17);
    f.write(action, fs.readFileSync(path.join(f.repo, action), 'utf8').replace("secrets['GITHUB_TOKEN']", 'secrets.PAT'));
    const denied = f.commit('secret composite');
    assert.throws(() => verifyProtectedCandidate({ repo: f.repo, trusted: merge, candidate: denied }), /privileged capabilities/);
    f.git('reset', '--hard', allowed);
    f.write(workflow, fs.readFileSync(path.join(f.repo, workflow), 'utf8').replace('contents: read', 'contents: write'));
    const writeToken = f.commit('write token');
    assert.throws(() => verifyProtectedCandidate({ repo: f.repo, trusted: merge, candidate: writeToken }), /privileged capabilities/);
});
