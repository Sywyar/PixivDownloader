import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import YAML from 'yaml';
import { fixture } from './lib/gate-fixture.mjs';
import { verifyUpgrade, materializeGate, POLICY_PATH, APPROVAL_PATH } from '../gate-upgrade.mjs';
import { verifyProtectedCandidate } from '../trusted-gate-runner.mjs';

const ROOT = fileURLToPath(new URL('../../../', import.meta.url));

test('升级复用同一协议，旧核心批准准备提交，普通更新继续通过保护', (t) => {
    const { repo, initial, base } = fixture(t, 'approved');
    assert.equal(verifyProtectedCandidate({ repo, trusted: initial, candidate: base }).gateEpoch, 8);
    const f = fixture(t, 'activated');
    assert.equal(verifyUpgrade({ repo: f.repo, trusted: base, candidate: f.merge }).to.epoch, 17);
    assert.equal(verifyProtectedCandidate({ repo: f.repo, trusted: base, candidate: f.merge }).gateEpoch, 17);
    const workflow = YAML.parse(fs.readFileSync(path.join(ROOT, '.github/workflows/quality-gate.yml'), 'utf8'));
    const steps = workflow.jobs['trusted-gate-contract'].steps.filter(({ run }) =>
        run?.includes('--candidate-ref') && run.includes('--directory'));
    assert.equal(steps.length, 1, 'Expected one verifier materialization command');
    const runner = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv-upgrade-runner-'));
    t.after(() => fs.rmSync(runner, { recursive: true, force: true }));
    execFileSync('bash', ['-e', '-o', 'pipefail', '-c', steps[0].run], { cwd: f.repo, windowsHide: true,
        env: { ...process.env, BASE_SHA: base, CANDIDATE_SHA: f.merge, GITHUB_WORKSPACE: f.repo,
            RUNNER_TEMP: runner, GITHUB_ENV: path.join(runner, 'github-env') } });
    assert.equal(JSON.parse(fs.readFileSync(path.join(runner, 'trusted-gate', POLICY_PATH), 'utf8')).gateEpoch, 17);
    f.git('reset', '--hard', f.merge);
    f.git('update-ref', 'refs/remotes/origin/master', f.merge);
    f.git('config', 'pixiv.release.trustedGateEpoch', '8');
    f.git('config', 'pixiv.release.trustedGateRef', base);
    const local = { ...process.env }; delete local.CI;
    execFileSync(process.execPath, [path.join(ROOT, 'scripts/ci/trust-gate.mjs'), '--adopt-root', '--ref', f.merge],
        { cwd: f.repo, env: local, windowsHide: true });
    assert.equal(f.git('config', '--get', 'pixiv.release.trustedGateEpoch'), '17');
    assert.equal(f.git('config', '--get', 'pixiv.release.trustedGateRef'), f.merge);
    const secondBase = f.prepare(18);
    assert.equal(verifyProtectedCandidate({ repo: f.repo, trusted: f.merge, candidate: secondBase }).gateEpoch, 17);
    const second = f.activate(secondBase);
    assert.equal(verifyProtectedCandidate({ repo: f.repo, trusted: secondBase, candidate: second.merge }).gateEpoch, 18);
});

test('物化内容来自受保护前驱，启用前仅允许明确的本地反馈', (t) => {
    const oldCI = process.env.CI;
    t.after(() => { if (oldCI === undefined) delete process.env.CI; else process.env.CI = oldCI; });
    delete process.env.CI;
    const f = fixture(t, 'approved'), { base } = f;
    for (const file of f.json(APPROVAL_PATH).files) f.write(file.path, fs.readFileSync(path.join(f.repo, file.source), 'utf8'));
    const candidate = f.commit('unsealed activation'), opts = { repo: f.repo, trusted: base, candidate };
    assert.throws(() => verifyUpgrade(opts));
    assert.doesNotThrow(() => verifyUpgrade({ ...opts, localFeedback: true }));
    process.env.CI = 'true';
    assert.throws(() => verifyUpgrade({ ...opts, localFeedback: true }), /forbidden in CI/);
    delete process.env.CI;
    const directory = path.join(f.repo, 'materialized');
    materializeGate({ ...opts, directory, localFeedback: true });
    assert.equal(f.git('hash-object', path.join(directory, 'scripts/ci/release-gate-verifier.mjs')),
        f.json(APPROVAL_PATH).files.find((file) => file.path === 'scripts/ci/release-gate-verifier.mjs').blob);
});
