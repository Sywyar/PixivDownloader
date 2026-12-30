import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn, execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { sha256 } from './sdk-release.mjs';

export async function runReleaseChecks(schedule) {
    const children = new Set();
    let cancelled = false;
    function stop() {
        cancelled = true;
        for (const child of children) {
            if (!child.pid) continue;
            try {
                if (process.platform === 'win32') {
                    execFileSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore', windowsHide: true });
                } else process.kill(-child.pid, 'SIGTERM');
            } catch (error) {
                if (error.code !== 'ESRCH' && child.exitCode === null) child.kill();
            }
        }
    }
    process.on('SIGINT', stop);
    process.on('SIGTERM', stop);
    try {
        const start = ({ name, command, args, cwd, env }) => new Promise((resolve, reject) => {
            if (cancelled) return reject(new Error(`Cancelled before starting ${name}`));
            const started = performance.now();
            console.log(`Release verification started: ${name}`);
            const child = spawn(command, args, { cwd, env, stdio: 'inherit', windowsHide: true,
                detached: process.platform !== 'win32' });
            children.add(child);
            child.once('error', reject);
            child.once('close', (code, signal) => {
                children.delete(child);
                console.log(`Release verification finished: ${name}; exit=${code}; signal=${signal}; elapsedMs=${Math.round(performance.now() - started)}`);
                if (code === 0 && !signal) resolve();
                else reject(Object.assign(new Error(`${name} failed: ${signal ?? code}`), { exitCode: code }));
            });
        });
        const results = await Promise.allSettled(schedule(start));
        const failures = [...new Set(results.filter(result => result.status === 'rejected').map(result => result.reason))];
        if (cancelled) failures.push(new Error('Release verification cancelled'));
        if (failures.length) throw new AggregateError(failures, 'Release verification failed');
    } finally {
        process.off('SIGINT', stop);
        process.off('SIGTERM', stop);
    }
}

function bootJar() {
    const dir = path.resolve('pixivdownload-app/target');
    const hosts = fs.readdirSync(dir).filter(name => /^PixivDownload-.*-boot\.jar$/u.test(name));
    assert.equal(hosts.length, 1, 'Expected exactly one boot JAR');
    const jar = path.join(dir, hosts[0]);
    assert.ok(fs.lstatSync(jar).isFile(), 'Expected a regular boot JAR');
    return jar;
}

async function waitForApp(marker, installed) {
    // 通知可能合并或丢失。完整构建结束时也必须有本次 App 成功标记。
    const ready = Promise.withResolvers();
    const watcher = fs.watch(path.dirname(marker), () => {
        if (fs.existsSync(marker)) ready.resolve();
    });
    watcher.on('error', ready.reject);
    try {
        if (!fs.existsSync(marker)) await Promise.race([ready.promise, installed]);
        assert.ok(fs.existsSync(marker), 'Maven did not report successful App installation');
    } finally {
        watcher.close();
    }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    assert.ok(['true', 'packaged', 'false'].includes(process.env.VERIFY_COMPOSE_TESTS ?? 'false'), 'Invalid Compose verification mode');
    const command = process.argv.slice(2);
    const build = command.length > 0;
    if (build) assert.ok(command[0] === 'mvn' && command.includes('install'), 'Expected Maven install');
    else bootJar();
    assert.ok(process.env.JAVA_HOME, 'JAVA_HOME is required');
    const work = fs.mkdtempSync(path.join(process.env.RUNNER_TEMP || os.tmpdir(), 'release-checks-'));
    const marker = path.join(work, 'app-ready');
    const runtime = path.join(work, 'runtime');
    const env = { ...process.env };
    if (build) delete env.GITHUB_TOKEN;
    const failures = [];
    try {
        await runReleaseChecks(start => {
            const installed = build ? start({ name: 'Maven install', command: 'bash',
                args: ['-c', 'exec "$@"', '--', ...command, `-Dreactor.appReady=${marker}`] }) : Promise.resolve();
            return [
                installed.then(() => start({ name: 'packaged boundaries', command: 'bash',
                    args: ['scripts/ci/verify-release-boundaries.sh'], env })),
                (async () => {
                    if (build) await waitForApp(marker, installed);
                    await start({ name: 'JDK AOT cache', command: process.execPath, env,
                        args: ['scripts/ci/aot-cache-acceptance.mjs', bootJar(), process.env.JAVA_HOME, runtime] });
                })(),
            ];
        });
        const report = JSON.parse(fs.readFileSync(path.join(runtime, 'result.json'), 'utf8'));
        assert.equal(report.sourceSha256, sha256(bootJar()), 'AOT did not verify the final boot JAR');
    } catch (error) {
        failures.push(...(error instanceof AggregateError ? error.errors : [error]));
    }
    try {
        fs.rmSync(work, { recursive: true });
    } catch (error) {
        failures.push(error);
    }
    if (failures.length) {
        console.error(new AggregateError(failures, 'Release verification or cleanup failed'));
        process.exitCode = failures[0].exitCode || 1;
    }
}
