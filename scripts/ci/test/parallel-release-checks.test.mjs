import assert from 'node:assert/strict';
import { test } from 'node:test';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { runReleaseChecks } from '../parallel-release-checks.mjs';

test('独立验收同时开始，全部结束后才汇总任一失败', async t => {
    const work = fs.mkdtempSync(path.join(os.tmpdir(), 'parallel-release-test-'));
    t.after(() => fs.rmSync(work, { recursive: true, force: true }));
    const fixture = path.join(work, 'check.mjs');
    fs.writeFileSync(fixture, `
        import fs from 'node:fs';
        import {setTimeout} from 'node:timers/promises';
        const [name, other, code] = process.argv.slice(2);
        fs.writeFileSync(name + '.started', '');
        const deadline = Date.now() + 10000;
        while (!fs.existsSync(other + '.started')) {
            if (Date.now() > deadline) throw new Error('Checks did not overlap');
            await setTimeout(10);
        }
        if (code === '0') await setTimeout(100);
        fs.writeFileSync(name + '.finished', '');
        process.exitCode = Number(code);
    `, 'utf8');
    for (const codes of [[0, 0], [7, 0], [0, 9], [7, 9]]) {
        const root = path.join(work, codes.join('-'));
        fs.mkdirSync(root);
        const checks = ['boundary', 'aot'].map((name, index, names) => ({ name, command: process.execPath,
            args: [fixture, name, names[1 - index], String(codes[index])], cwd: root }));
        if (codes.some(Boolean)) {
            await assert.rejects(runReleaseChecks(start => checks.map(start)), error => error instanceof AggregateError
                && error.errors.length === codes.filter(Boolean).length);
        } else await runReleaseChecks(start => checks.map(start));
        for (const name of ['boundary', 'aot']) assert.ok(fs.existsSync(path.join(root, name + '.finished')));
    }
    const marker = path.join(work, 'surviving-check');
    await assert.rejects(runReleaseChecks(start => [
        { name: 'missing tool', command: path.join(work, 'missing-executable'), args: [] },
        { name: 'other check', command: process.execPath, args: ['-e', 'require("fs").writeFileSync(process.argv[1], "done")', marker] },
    ].map(start)), AggregateError);
    assert.equal(fs.readFileSync(marker, 'utf8'), 'done');
});

test('取消并行验收会终止所属子进程树并返回失败', { timeout: 30000 }, async t => {
    const work = fs.mkdtempSync(path.join(os.tmpdir(), 'parallel-release-cancel-'));
    t.after(() => fs.rmSync(work, { recursive: true, force: true }));
    const fixture = path.join(work, 'runner.mjs');
    fs.writeFileSync(fixture, `
        import {runReleaseChecks} from ${JSON.stringify(new URL('../parallel-release-checks.mjs', import.meta.url).href)};
        process.on('message', () => process.emit('SIGTERM'));
        const command = 'const {spawn}=require("child_process"); const child=spawn(process.execPath,["-e","setInterval(()=>{},1000)"],{stdio:"ignore"}); require("fs").writeFileSync(process.argv[1],JSON.stringify([process.pid,child.pid])); setInterval(()=>{},1000)';
        try {
            await runReleaseChecks(start => ['first', 'second'].map(name => start({name,command:process.execPath,args:['-e',command,name+'.json']})));
            process.exit(0);
        } catch { process.exit(130); }
    `, 'utf8');
    const runner = spawn(process.execPath, [fixture], { cwd: work, windowsHide: true, stdio: ['ignore', 'inherit', 'inherit', 'ipc'] });
    const exited = new Promise((resolve, reject) => { runner.once('error', reject); runner.once('close', resolve); });
    t.after(() => { if (runner.exitCode === null) runner.kill(); });
    const waitUntil = async predicate => {
        const deadline = Date.now() + 10000;
        while (!predicate()) {
            assert.ok(Date.now() < deadline, 'Owned processes did not reach the expected state');
            await new Promise(resolve => setTimeout(resolve, 20));
        }
    };
    await waitUntil(() => ['first', 'second'].every(name => fs.existsSync(path.join(work, name + '.json'))));
    const pids = ['first', 'second'].flatMap(name => JSON.parse(fs.readFileSync(path.join(work, name + '.json'), 'utf8')));
    runner.send('cancel');
    assert.equal(await exited, 130);
    await waitUntil(() => pids.every(pid => { try { process.kill(pid, 0); return false; } catch (error) { return error.code === 'ESRCH'; } }));
});

test('提前验收只消费成功的宿主，完整安装、AOT 回执和最终产物必须一致', t => {
    const runner = fileURLToPath(new URL('../parallel-release-checks.mjs', import.meta.url));
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'release pipeline '));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const bin = path.join(root, 'bin');
    fs.mkdirSync(bin);
    fs.writeFileSync(path.join(bin, 'mvn'), '#!/bin/sh\nexec node build.mjs "$@"\n', { mode: 0o755 });
    const jar = 'pixivdownload-app/target/PixivDownload-test-boot.jar';
    fs.writeFileSync(path.join(root, 'build.mjs'), `
        import fs from 'node:fs';
        import assert from 'node:assert/strict';
        import { setTimeout } from 'node:timers/promises';
        const mode = process.env.MODE;
        assert.deepEqual(process.argv.slice(2, -1), ['-Dprobe=with spaces', 'install']);
        const prefix = '-Dreactor.appReady=';
        assert.ok(process.argv.at(-1).startsWith(prefix));
        assert.equal(process.env.GITHUB_TOKEN, 'build only');
        if (mode === 'failed') process.exit(17);
        fs.writeFileSync('${jar}', 'host');
        if (mode === 'missing') { fs.writeFileSync('installed', ''); process.exit(0); }
        fs.writeFileSync(process.argv.at(-1).slice(prefix.length), 'ready', { flag: 'wx' });
        const deadline = Date.now() + 10000;
        while (!fs.existsSync('trained')) {
            if (Date.now() >= deadline) throw new Error('AOT did not start during install');
            await setTimeout(10);
        }
        if (mode === 'late failure') process.exit(17);
        if (mode === 'changed') fs.writeFileSync('${jar}', 'other');
        if (mode === 'duplicate') fs.writeFileSync('${jar.replace('test-', 'second-')}', 'other');
        fs.writeFileSync('installed', '');
    `);
    for (const mode of ['success', 'failed', 'missing', 'late failure', 'changed', 'duplicate', 'no receipt', 'AOT failed']) {
        const cwd = path.join(root, mode);
        const scripts = path.join(cwd, 'scripts/ci');
        fs.mkdirSync(scripts, { recursive: true });
        fs.mkdirSync(path.join(cwd, 'pixivdownload-app/target'), { recursive: true });
        fs.copyFileSync(path.join(root, 'build.mjs'), path.join(cwd, 'build.mjs'));
        fs.writeFileSync(path.join(scripts, 'verify-release-boundaries.sh'),
            'set -eu\ntest -f installed && test -z "${GITHUB_TOKEN:-}" || exit 4\ntouch packaged\n');
        fs.writeFileSync(path.join(scripts, 'aot-cache-acceptance.mjs'), `
            import fs from 'node:fs';
            import { createHash } from 'node:crypto';
            import assert from 'node:assert/strict';
            const [jar, , work] = process.argv.slice(2);
            assert.ok(!process.env.GITHUB_TOKEN && !fs.existsSync('installed'));
            fs.mkdirSync(work);
            const sourceSha256 = createHash('sha256').update(fs.readFileSync(jar)).digest('hex');
            if (process.env.MODE !== 'no receipt') fs.writeFileSync(work + '/result.json', JSON.stringify({sourceSha256}));
            fs.writeFileSync('trained', '');
            if (process.env.MODE === 'AOT failed') process.exit(9);
        `);
        const result = spawnSync(process.execPath, [runner, 'mvn', '-Dprobe=with spaces', 'install'], {
            cwd, encoding: 'utf8', windowsHide: true, timeout: 30000,
            env: {...process.env, PATH: bin + path.delimiter + process.env.PATH, GITHUB_TOKEN: 'build only',
                MODE: mode, RUNNER_TEMP: cwd, JAVA_HOME: cwd, VERIFY_COMPOSE_TESTS: 'packaged'},
        });
        const detail = `${mode}\n${result.stdout}\n${result.stderr}`;
        assert.ifError(result.error);
        assert.equal(result.status === 0, mode === 'success', detail);
        if (mode === 'failed' || mode === 'late failure') assert.equal(result.status, 17, detail);
        if (mode === 'AOT failed') assert.equal(result.status, 9, detail);
        if (mode === 'missing') assert.match(result.stderr, /Maven did not report/u, detail);
        assert.equal(fs.existsSync(path.join(cwd, 'trained')), !['failed', 'missing'].includes(mode), detail);
        assert.equal(fs.existsSync(path.join(cwd, 'packaged')), !['failed', 'late failure'].includes(mode), detail);
        assert.ok(!fs.readdirSync(cwd).some(name => name.startsWith('release-checks-')), detail);
    }
});
