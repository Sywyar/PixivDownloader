import fs from 'node:fs';
import path from 'node:path';
import { randomBytes } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';
import { sha256 } from './sdk-release.mjs';
import { inspectSdkVersion, SDK_MODULES, SDK_GROUP_ID } from './sdk-version.mjs';
import { runReleaseChecks } from './parallel-release-checks.mjs';
import { verifyLegacyPlugin } from './sdk-legacy-plugin.mjs';

// 先冻结已构建宿主和 SDK，再编译宿主 classpath 中不存在的业务契约。
const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const args = process.argv.slice(2);
const buildConsumer = args[0] === '--build-consumer';
if (buildConsumer) args.shift();
const [hostJar, toolsJar, repository, projectOrZip, sqliteJar, workbenchJar, destination] = args.map(value => path.resolve(value));
const legacy = process.env.SDK_OLD_PLUGIN_JAR;
verifyLegacyPlugin(legacy);
assert.ok(args.length === 7 && destination && !fs.existsSync(destination), 'Expected seven paths and a new work directory');
assert.ok(destination.startsWith(path.join(repo, 'target') + path.sep), 'Work directory must belong to target');
fs.mkdirSync(destination, {recursive:true});
const credentialKeyFile = path.join(destination, 'credential-protection.key');
fs.writeFileSync(credentialKeyFile, randomBytes(32).toString('base64'), {mode:0o600, flag:'wx'});
const environment = {...process.env, PIXIVDOWNLOAD_CREDENTIAL_KEY_FILE:credentialKeyFile};
delete environment.GITHUB_TOKEN;
delete environment.GH_TOKEN;
const frozen = new Map();
function copy(source, target) {
  fs.mkdirSync(path.dirname(target), {recursive:true}); fs.copyFileSync(source, target);
  frozen.set(target, sha256(target));
}
function run(command, args, cwd = repo) {
  const result = spawnSync(command, args, {cwd, env:environment, stdio:'inherit', windowsHide:true});
  assert.equal(result.status, 0, `${command} failed: ${result.error?.message ?? result.status}`);
}
copy(hostJar, path.join(destination, 'host.jar'));
copy(toolsJar, path.join(destination, 'sdk-tools.jar'));
copy(sqliteJar, path.join(destination, 'sqlite.jar'));
copy(workbenchJar, path.join(destination, 'workbench-original.jar'));
copy(path.resolve(legacy), path.join(destination, 'legacy-original.jar'));
const version = inspectSdkVersion(repo).version;
for (const artifact of SDK_MODULES) {
  for (const extension of artifact.endsWith('-bom') ? ['pom'] : ['pom','jar']) {
    const relative = path.join(SDK_GROUP_ID.replaceAll('.', '/'), artifact, version, `${artifact}-${version}.${extension}`);
    copy(path.join(repository, relative), path.join(destination, 'sdk-repository', relative));
  }
}
fs.writeFileSync(path.join(destination, 'frozen.json'), JSON.stringify(Object.fromEntries(frozen), null, 2), 'utf8');
const host = path.join(destination, 'host'); fs.mkdirSync(host);
run('jar', ['--extract', '--file', path.join(destination, 'host.jar')], host);
const consumer = path.join(destination, 'consumer');
const project = buildConsumer ? path.join(consumer, 'project/examples/typed-service-plugin') : projectOrZip;
const classes = path.join(destination, 'acceptance-classes'); fs.mkdirSync(classes);
const classpath = [host, path.join(host, 'BOOT-INF/classes'), path.join(host, 'BOOT-INF/lib/*')].join(path.delimiter);
const tsc = createRequire(import.meta.url).resolve('typescript/bin/tsc');
// 三个独立输出目录。只有 Maven 消费者需要 GitHub 凭据，宿主须等所有编译成功后才能启动。
await runReleaseChecks(start => {
  const builds = [
    start({name: 'service fixtures', command: process.platform === 'win32' ? 'python' : 'python3', cwd: repo, env: environment,
      args: ['pixivdownload-app/src/test/resources/typed-services/build.py', destination, host, path.join(destination, 'sdk-tools.jar'), tsc]}),
    start({name: 'service acceptance', command: 'javac', cwd: repo, env: environment,
      args: ['-proc:none', '-encoding', 'UTF-8', '-cp', classpath, '-d', classes,
        'pixivdownload-app/src/test/java/acceptance/AcceptanceProcess.java',
        'pixivdownload-app/src/test/java/acceptance/TypedServicesAcceptance.java',
        'pixivdownload-app/src/test/java/acceptance/PlatformServicesAcceptance.java']}),
  ];
  if (buildConsumer) builds.push(start({name: 'SDK consumer', command: process.execPath, cwd: repo,
    args: ['scripts/ci/sdk-consumer.mjs', '--typed-service-only', '--repo-root', repo,
      '--sdk-zip', projectOrZip, '--sdk-repository', repository, '--work-dir', consumer]}));
  return builds;
});
const temporary = path.join(destination, 'runtime'); fs.mkdirSync(temporary);
run('java', ['-Dfile.encoding=UTF-8', `-Djava.io.tmpdir=${temporary}`, '-cp', classes + path.delimiter + classpath,
  `-Dacceptance.loginBrowser=${path.join(repo, 'pixivdownload-app/src/test/resources/typed-services/login-browser.mjs')}`,
  'acceptance.TypedServicesAcceptance', project, path.join(destination, 'sqlite.jar'),
  path.join(destination, 'workbench-original.jar'), path.join(destination, 'fault-fixtures'),
  path.join(repo, 'pixivdownload-app/src/test/resources/typed-services/remote-http-probe.mjs'),
  path.join(destination, 'legacy-original.jar')], temporary);
for (const [file, identity] of frozen) assert.equal(sha256(file), identity, `Frozen input changed: ${file}`);
console.log('SDK_TYPED_SERVICES_FROZEN_INPUTS_VERIFIED');
