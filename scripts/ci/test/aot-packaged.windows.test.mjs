import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const source = fileURLToPath(new URL('../../aot-packaged.ps1', import.meta.url));
const shells = process.platform === 'win32' ? ['powershell.exe', 'pwsh'] : ['pwsh'];
const jvmEnvironment = ['MAVEN_OPTS', 'MAVEN_DEBUG_OPTS', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'];
for (const shell of shells) test(`完整 AOT 准备与运行编排保留旧实例并复用产物 (${shell})`, async t => {
    const root = fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(), 'aot packaged 中文 [test] ')));
    const scripts = path.join(root, 'scripts');
    const runtime = path.join(root, 'target/runtime');
    const jar = path.join(root, 'app/target/host.jar');
    const stateFile = path.join(runtime, 'current.json');
    t.after(() => fs.promises.rm(root, { recursive: true, force: true }));
    fs.mkdirSync(scripts);
    fs.copyFileSync(source, path.join(scripts, 'aot-packaged.ps1'));
    fs.copyFileSync(path.join(path.dirname(source), 'aot-prepare-process.ps1'), path.join(scripts, 'aot-prepare-process.ps1'));
    const write = (name, text) => fs.writeFileSync(path.join(root, name), text);
    const sources = { host: 'host-one', plugin: 'plugin-one' };
    const update = () => write('sources.json', JSON.stringify(sources));
    update();
    write('user settings.xml', '<settings/>');
    write('global settings.xml', '<settings/>');
    write('hold.mjs', `import fs from 'node:fs';import path from 'node:path';import {spawn} from 'node:child_process';import {fileURLToPath} from 'node:url';
export async function hold(stage){
 const root=path.dirname(fileURLToPath(import.meta.url));
 // Each cancellation has its own readiness file. Removing the marker frees orphans on failure.
 const marker=['launcher','prepare'].map(stop=>path.join(root,'hold-'+stage+'-'+stop)).find(file=>fs.existsSync(file));
 if(!marker)return;
 const guard="setInterval(()=>{if(!require('node:fs').existsSync(process.argv[1]))process.exit(2)},100)";
 const child=spawn(process.execPath,['-e',guard,marker],{stdio:'ignore',windowsHide:true});
 setInterval(()=>{if(!fs.existsSync(marker))process.exit(2)},100);
 fs.writeFileSync(marker+'.tmp',JSON.stringify([process.pid,child.pid,Number(process.env.AOT_FIXTURE_HOST_PID)]),{flag:'wx'});
 fs.renameSync(marker+'.tmp',marker+'.json');
 await new Promise(()=>{});
}
`);
    write('build.mjs', `import fs from 'node:fs';import path from 'node:path';import {spawnSync} from 'node:child_process';import {hold} from './hold.mjs';
fs.appendFileSync('builds.log',JSON.stringify(process.argv.slice(2))+'\\n');
fs.writeFileSync('build-env.json',JSON.stringify(Object.fromEntries(${JSON.stringify(jvmEnvironment)}.map(n=>[n,process.env[n]]))));
await hold('build');
if(fs.existsSync('probe-java')){
 const java=process.env.JAVA_HOME?path.join(process.env.JAVA_HOME,'bin',process.platform==='win32'?'java.exe':'java'):'java';
 const result=spawnSync(java,['-XshowSettings:properties','-version'],{encoding:'utf8',timeout:10000,windowsHide:true});
 fs.writeFileSync('java-probe.json',JSON.stringify({status:result.status,output:result.stderr}));
 if(result.status!==0)process.exit(9);
}
if(fs.existsSync('build-fail')) process.exit(7);
const s=JSON.parse(fs.readFileSync('sources.json','utf8'));
fs.mkdirSync('app/target',{recursive:true});
fs.writeFileSync('app/target/host.jar',s.host);fs.writeFileSync('plugin.jar',s.plugin);
`);
    write('mvnw.cmd', '@echo off\r\nnode "%~dp0build.mjs" %*\r\nexit /b %errorlevel%\r\n');
    write('mvnw', '#!/bin/sh\nexec node "./build.mjs" "$@"\n');
    fs.chmodSync(path.join(root, 'mvnw'), 0o755);
    write('scripts/package-local-plugin-staging.ps1', `
$env:AOT_FIXTURE_HOST_PID = $PID
function Get-Sha256Hex($Path) { (Get-FileHash -Algorithm SHA256 -LiteralPath $Path).Hash.ToLowerInvariant() }
function Assert-BootJarBoundary($Path) { if (-not (Test-Path -LiteralPath $Path)) { throw 'Missing built host' } }
function Get-OfficialDistributionPlugins { param([switch]$IncludeOptional); if (-not $IncludeOptional) { throw 'Missing optional plugins' }; [pscustomobject]@{Module='fixture-plugin'} }
function Find-ModulePluginArtifact($Plugin, $ProjectRoot) { Join-Path $ProjectRoot 'plugin.jar' }
function Get-OfficialPluginArtifactExtension($Plugin) { 'jar' }
function Stage-OfficialPlugins {
 param($AppDir, $Plugins, $ProjectRoot, [switch]$AllowUnsignedLocalPlugins)
 if (-not $AllowUnsignedLocalPlugins) { throw 'Wrong local source policy' }
 if (Test-Path -LiteralPath (Join-Path $ProjectRoot 'stage-fail')) { throw 'Staging failed' }
 [void][IO.Directory]::CreateDirectory((Join-Path $AppDir 'plugins'))
 Copy-Item -LiteralPath (Join-Path $ProjectRoot 'plugin.jar') -Destination (Join-Path $AppDir 'plugins/fixture-plugin.jar')
 return 1
}
`);
    write('scripts/aot-cache.mjs', `import fs from 'node:fs';import path from 'node:path';import {createHash} from 'node:crypto';import {fileURLToPath} from 'node:url';import {hold} from '../hold.mjs';
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'..');
const args=process.argv.slice(2),command=args[0],value=n=>args[args.indexOf(n)+1];
const jar=value('--jar'),cache=value('--cache-dir');
if(command==='key')console.log(createHash('sha256').update(fs.readFileSync(jar)).digest('hex'));
if(command==='prepare'){
 await hold('cache');
 if(fs.existsSync(path.join(root,'cache-fail')))process.exit(8);
 if(!fs.existsSync(cache)){fs.mkdirSync(cache,{recursive:true});fs.writeFileSync(path.join(cache,'trained'),'cache');fs.appendFileSync(path.join(root,'trains.log'),'train\\n');}
}
if(command==='run'){
 fs.writeFileSync(path.join(root,'run.json'),JSON.stringify({cwd:process.cwd(),jar,cache,plugins:value('--plugins-dir'),instance:value('--instance-dir'),env:Object.fromEntries(${JSON.stringify(jvmEnvironment)}.map(n=>[n,process.env[n]]))}));
 if(fs.existsSync(path.join(root,'hold-run')))await new Promise(resolve=>{const timer=setInterval(()=>{if(fs.existsSync(path.join(root,'release-run'))){clearInterval(timer);resolve();}else if(!fs.existsSync(path.join(root,'hold-run')))process.exit(2);},30);});
}
`);
    const args = command => ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', path.join(scripts, 'aot-packaged.ps1'),
        '-Command', command, '-Jar', jar, '-RuntimeDirectory', runtime, '-Offline:true', '-LocalRepository', path.join(root, 'local repo'),
        `-UserSettings:${path.join(root, 'user settings.xml')}`, `-GlobalSettings:${path.join(root, 'global settings.xml')}`];
    const invoke = (command, success = true, environment = {}) => {
        const result = spawnSync(shell, args(command), { encoding: 'utf8', windowsHide: true, timeout: 120_000,
            env: { ...process.env, ...environment } });
        assert.ok(!`${result.stdout}${result.stderr}`.includes('\uFFFD'), 'Console diagnostics must preserve UTF-8 paths');
        assert.ifError(result.error);
        assert.ok(Number.isInteger(result.status), `${shell} ${command} terminated by ${result.signal}`);
        assert.equal(result.status === 0, success, `${result.error ?? ''}\n${result.stdout}\n${result.stderr}`);
        return result;
    };
    invoke('run', false);
    write('build-fail', '');
    invoke('prepare', false);
    assert.equal(fs.existsSync(stateFile), false);
    fs.unlinkSync(path.join(root, 'build-fail'));
    const ordinaryOptions = '-Xmx512m -Dhttps.proxyHost=build-proxy.invalid -Dfile.encoding=UTF-8';
    invoke('prepare', true, { MAVEN_OPTS: ordinaryOptions });
    assert.equal(JSON.parse(fs.readFileSync(path.join(root, 'build-env.json'), 'utf8')).MAVEN_OPTS, ordinaryOptions);
    const first = fs.readFileSync(stateFile, 'utf8');
    const state = JSON.parse(first);
    assert.equal(fs.readFileSync(path.join(runtime, 'artifacts', state.bundle, 'plugins/fixture-plugin.jar'), 'utf8'), sources.plugin);
    const training = path.join(runtime, 'cache', state.cache, 'trained');
    const modified = fs.statSync(training).mtimeMs;
    const preserved = `${ordinaryOptions} -Djavax.net.ssl.trustStore="C:\\test certs\\trust.jks" -javaagent:"C:\\test agents\\coverage.jar" -Dexample="-agentlib:jdwp=property-only"`;
    const options = `"-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=0" -Xrunjdwp:transport=dt_socket,server=y,suspend=y,address=0 -javaagent:"C:\\IDE plugins\\debugger-agent.jar"=settings ${preserved}`;
    // 为每个变量保留不同的标记，避免混淆来源后仍能通过。
    const injected = Object.fromEntries(jvmEnvironment.map(name => [name, `${options} -Daot.origin=${name}`]));
    for (const command of ['prepare', 'run']) {
        const result = invoke(command, true, injected);
        const captured = JSON.parse(fs.readFileSync(path.join(root, command === 'prepare' ? 'build-env.json' : 'run.json'), 'utf8'));
        for (const name of jvmEnvironment) {
            assert.equal((command === 'prepare' ? captured : captured.env)[name], `${preserved} -Daot.origin=${name}`, name);
        }
        assert.ok(!`${result.stdout}${result.stderr}`.includes('trust.jks'), 'Do not log environment values');
    }
    assert.equal(fs.readFileSync(stateFile, 'utf8'), first);
    assert.equal(fs.statSync(training).mtimeMs, modified);
    write('probe-java', '');
    invoke('prepare', true, {
        MAVEN_OPTS: '-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=0',
        JAVA_TOOL_OPTIONS: '-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=0 -Daot.probe.tool=preserved',
        JDK_JAVA_OPTIONS: '-javaagent:"C:\\IDE plugins\\debugger-agent.jar"=settings -Daot.probe.jdk=preserved',
        _JAVA_OPTIONS: '-Xrunjdwp:transport=dt_socket,server=y,suspend=y,address=0 -Daot.probe.legacy=preserved'
    });
    const probe = JSON.parse(fs.readFileSync(path.join(root, 'java-probe.json'), 'utf8'));
    assert.equal(probe.status, 0, probe.output);
    for (const property of ['tool', 'jdk', 'legacy']) assert.ok(probe.output.includes(`aot.probe.${property} = preserved`));
    fs.unlinkSync(path.join(root, 'probe-java'));
    const until = async (predicate, message) => {
        const deadline = Date.now() + 15000;
        while (!predicate() && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 50));
        assert.ok(predicate(), message);
    };
    // Only signal direct children via their handles. Fixture-reported PIDs are observations, never kill targets.
    const start = (command, args, stdio = 'ignore') => {
        const child = spawn(command, args, { stdio, windowsHide: true });
        let closed = false, failure;
        child.on('error', error => { failure = error; });
        child.once('close', () => { closed = true; });
        return { child, closed: () => closed, async stop() {
            if (child.pid && child.exitCode === null && !child.signalCode) child.kill();
            await until(() => closed, 'Child did not close: ' + child.pid);
            if (failure) throw failure;
        } };
    };
    async function withCleanup(action, ...cleanup) {
        const failures = [];
        try { await action(); } catch (error) { failures.push(error); }
        for (const release of cleanup) {
            try { await release(); } catch (error) { failures.push(error); }
        }
        if (failures.length === 1) throw failures[0];
        if (failures.length) throw new AggregateError(failures, 'AOT verification and cleanup failed');
    }
    if (process.platform === 'win32') {
        const alive = pid => {
            assert.ok(Number.isSafeInteger(pid) && pid > 0, 'Invalid fixture PID');
            try { process.kill(pid, 0); return true; }
            catch (error) { if (error.code !== 'ESRCH') throw error; return false; }
        };
        write('launcher.mjs', `import {spawn} from 'node:child_process';
const child=spawn(${JSON.stringify(shell)},${JSON.stringify(args('prepare'))},{stdio:'ignore',windowsHide:true});
child.once('spawn',()=>process.send({pid:child.pid}));
child.once('exit',(code,signal)=>process.send({exit:code??signal}));
process.once('message',()=>process.send({stopped:child.kill()}));
setInterval(()=>{},1000);
`);
        const sentinel = start(process.execPath, ['-e', 'setInterval(()=>{},1000)']);
        await withCleanup(async () => {
            for (const stage of ['build', 'cache']) for (const stop of ['launcher', 'prepare']) {
                const marker = path.join(root, `hold-${stage}-${stop}`);
                const ready = marker + '.json';
                fs.writeFileSync(marker, '', { flag: 'wx' });
                const launcher = start(process.execPath, [path.join(root, 'launcher.mjs')], ['ignore', 'ignore', 'inherit', 'ipc']);
                const scenario = `${shell}, ${stage}, ${stop}`;
                let prepareExit, stopped = false;
                const owned = [];
                launcher.child.on('message', message => {
                    if (message.pid) owned.push(message.pid);
                    if (message.exit !== undefined) prepareExit = message.exit;
                    if (message.stopped) stopped = true;
                });
                await withCleanup(async () => {
                    await until(() => {
                        assert.ok(!launcher.closed(), `Launcher exited before Prepare was ready (${scenario}): ${launcher.child.exitCode ?? launcher.child.signalCode}`);
                        assert.equal(prepareExit, undefined, `Prepare exited before readiness (${scenario}): ${prepareExit}`);
                        return owned.length && fs.existsSync(ready);
                    }, `Prepare must reach the blocked child (${scenario})`);
                    // Prepare may forward to a second PowerShell host that owns the build.
                    const [worker, descendant, host] = JSON.parse(fs.readFileSync(ready, 'utf8'));
                    if (host !== owned[0]) owned.push(host);
                    owned.push(worker, descendant);
                    assert.ok(new Set(owned).size === owned.length && owned.every(alive), `Expected live fixture processes (${scenario}): ${owned}`);
                    invoke('prepare', false);
                    assert.ok(owned.every(alive), `Prepare and descendants must survive lock contention (${scenario}): ${owned}`);
                    if (stop === 'launcher') assert.ok(launcher.child.kill());
                    else launcher.child.send('stop');
                    await until(() => (stop === 'launcher' ? launcher.closed() : stopped) && owned.every(pid => !alive(pid)),
                        `Cancellation (${scenario}) must stop Prepare and descendants: ${owned.join(',')}`);
                    assert.ok(alive(sentinel.child.pid), 'Unrelated processes must survive');
                    assert.equal(fs.readFileSync(stateFile, 'utf8'), first, 'Cancelled Prepare must preserve the published bundle');
                }, launcher.stop, async () => {
                    fs.unlinkSync(marker);
                    await until(() => owned.every(pid => !alive(pid)), `Fixture processes survived cancellation cleanup (${scenario}): ${owned}`);
                    if (fs.existsSync(ready)) fs.unlinkSync(ready);
                    assert.equal(fs.existsSync(ready), false, 'Fixture readiness file survived cleanup');
                });
                invoke('prepare');
                assert.equal(fs.readFileSync(stateFile, 'utf8'), first, 'Retry must acquire the released lock');
            }
        }, sentinel.stop);
    }
    invoke('run', true, { _JAVA_OPTIONS: options });
    const run = JSON.parse(fs.readFileSync(path.join(root, 'run.json'), 'utf8'));
    assert.equal(run.env._JAVA_OPTIONS, preserved);
    assert.equal(run.cwd, path.join(runtime, 'instance'));
    const bundle = path.join(runtime, 'artifacts', state.bundle);
    assert.equal(run.plugins, path.join(bundle, 'plugins'));
    assert.equal(run.jar, path.join(bundle, 'application.jar'));
    assert.equal(run.cache, path.dirname(training));
    assert.equal(run.instance, path.join(runtime, 'instance/ipc'));
    fs.writeFileSync(path.join(run.cwd, 'config.yaml'), 'keep: true');
    invoke('prepare');
    assert.equal(fs.readFileSync(stateFile, 'utf8'), first);
    assert.equal(fs.statSync(training).mtimeMs, modified);
    sources.plugin = 'plugin-two'; update();
    invoke('prepare');
    const second = JSON.parse(fs.readFileSync(stateFile, 'utf8'));
    assert.notEqual(second.bundle, state.bundle);
    assert.equal(second.cache, state.cache);
    assert.equal(fs.readFileSync(path.join(root, 'trains.log'), 'utf8'), 'train\n');
    assert.equal(fs.readFileSync(path.join(run.cwd, 'config.yaml'), 'utf8'), 'keep: true');
    const previous = fs.readFileSync(stateFile, 'utf8');
    sources.host = 'host-two'; update();
    for (const failure of ['build-fail', 'stage-fail', 'cache-fail']) {
        write(failure, ''); invoke('prepare', false);
        assert.equal(fs.readFileSync(stateFile, 'utf8'), previous);
        fs.unlinkSync(path.join(root, failure));
    }
    invoke('prepare');
    const third = JSON.parse(fs.readFileSync(stateFile, 'utf8'));
    assert.notEqual(third.cache, second.cache);
    assert.equal(fs.readFileSync(path.join(root, 'trains.log'), 'utf8'), 'train\ntrain\n');
    const artifact = path.join(runtime, 'artifacts', third.bundle, 'plugins/fixture-plugin.jar');
    fs.writeFileSync(artifact, 'corrupt');
    invoke('run', false); invoke('prepare', false);
    assert.equal(fs.readFileSync(artifact, 'utf8'), 'corrupt');
    fs.writeFileSync(artifact, sources.plugin);
    const savedState = fs.readFileSync(stateFile);
    for (const invalid of ['{', ' '.repeat(1024 * 1024 + 1), JSON.stringify({ ...third, bundle: '../outside' })]) {
        fs.writeFileSync(stateFile, invalid);
        invoke('run', false);
        assert.equal(fs.readFileSync(path.join(run.cwd, 'config.yaml'), 'utf8'), 'keep: true');
    }
    fs.writeFileSync(stateFile, savedState);
    write('hold-run', ''); fs.unlinkSync(path.join(root, 'run.json'));
    const running = start(shell, args('run'));
    await withCleanup(async () => {
        await until(() => fs.existsSync(path.join(root, 'run.json')), 'Run must start before checking its lock');
        invoke('prepare', false);
    }, async () => {
        write('release-run', '');
        await until(running.closed, 'Run did not release its lock');
        assert.equal(running.child.exitCode, 0);
    }, running.stop);
    const buildArgs = JSON.parse(fs.readFileSync(path.join(root, 'builds.log'), 'utf8').trim().split('\n')[0]);
    assert.ok(buildArgs.includes('verify'));
    assert.ok(buildArgs.includes('-o'));
    assert.ok(buildArgs.includes('-P!aot'));
    assert.ok(buildArgs.includes(`-Dmaven.repo.local=${path.join(root, 'local repo')}`));
    assert.equal(buildArgs[buildArgs.indexOf('-s') + 1], path.join(root, 'user settings.xml'));
    assert.equal(buildArgs[buildArgs.indexOf('-gs') + 1], path.join(root, 'global settings.xml'));
    assert.equal(fs.readdirSync(runtime).some(name => name.startsWith('.staging-')), false);
    if (shell === 'powershell.exe') t.diagnostic('verified:aot-launchers');
});
