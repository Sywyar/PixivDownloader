import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

test('回归入口只接受本轮命中的用例并保留 Maven 真实退出码', t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'regression fixture '));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const write = (file, contents) => {
        const dest = path.join(root, file);
        fs.mkdirSync(path.dirname(dest), { recursive: true });
        fs.writeFileSync(dest, contents, { mode: 0o755 });
    };
    for (const name of ['regression.py', 'surefire_reports.py']) {
        write('scripts/ci/' + name, fs.readFileSync(new URL('../' + name, import.meta.url)));
    }
    const module = 'pixivdownload-fixture';
    write('pom.xml', '<project><modules><module>' + module + '</module></modules></project>');
    write(module + '/pom.xml', '<project/>');
    write(module + '/src/test/java/demo/SampleTest.java', 'package demo; class SampleTest { @Test void verify() {} }');
    const report = module + '/target/surefire-reports/TEST-demo.SampleTest.xml';
    write(report, '<testsuite name="demo.SampleTest" tests="1" failures="0" errors="0" skipped="0" time="1"><testcase name="verify"/></testsuite>');
    const win = process.platform === 'win32';
    write(win ? 'bin/mvn.cmd' : 'bin/mvn', win ? '@echo off\r\nnode fixture.cjs %*\r\nexit /b %errorlevel%\r\n' : '#!/bin/sh\nexec node fixture.cjs "$@"\n');
    write('fixture.cjs', `
        const fs = require('node:fs');
        const mode = process.env.MODE;
        if (mode === 'success') {
            const options = process.env.GRADLE_OPTS.trim().split(/\\s+/);
            if (!options.includes('-Dfixture.keep=true') ||
                !options.includes('-Dorg.gradle.project.kotlin.compiler.execution.strategy=in-process')) process.exit(20);
        }
        if (mode.startsWith('active')) {
            const marker = require('node:path').join(process.env.TMPDIR, 'plugin-fixture.process-active');
            fs.writeFileSync(marker, '');
            fs.writeFileSync('owned-marker', marker);
            if (mode === 'active-failed') process.exit(17);
        }
        if (mode === 'fail') process.exit(17);
        if (mode === 'stale') process.exit(0);
        const prefix = '-Dregression.reports=';
        const folder = process.argv.find(arg => arg.startsWith(prefix)).slice(prefix.length);
        const report = '${module}/target/' + folder + '/TEST-demo.SampleTest.xml';
        fs.mkdirSync(require('node:path').dirname(report), {recursive:true});
        if (mode === 'touch') { fs.utimesSync(${JSON.stringify(report)}, new Date(), new Date()); process.exit(0); }
        fs.writeFileSync(report, '<testsuite name="demo.SampleTest" tests="1" failures="0" errors="0" skipped="'
            + (['skip','disabled'].includes(mode) ? 1 : 0) + '" time="1"><testcase name="' + (mode === 'wrong' ? 'unrelated' : 'verify(Path)')
            + '">' + (mode === 'disabled' ? '<skipped message="disabled by mistake"/>' : mode === 'skip' ? '<skipped/>' : mode === 'broken' ? '<failure/>' : '') + '</testcase></testsuite>');
        if (!process.argv.includes('-Dtest=SampleTest#verify,SampleTest$*#verify')) process.exit(19);
    `);
    const invoke = (mode, options = {}) => {
        const env = { ...process.env, ...options, MODE: mode, TEMP: root, TMP: root, TMPDIR: root,
            WORKERD: path.join(root, 'missing-worker') };
        const key = Object.keys(env).find(k => k.toUpperCase() === 'PATH');
        env[key] = path.join(root, 'bin') + path.delimiter + env[key];
        const result = spawnSync(win ? 'python' : 'python3',
            ['scripts/ci/regression.py', ...(mode === 'full' ? ['full'] : ['focus', module, 'SampleTest#verify'])],
            { cwd: root, encoding: 'utf8', env, windowsHide: true });
        assert.ifError(result.error);
        assert.ok(Number.isInteger(result.status));
        return result;
    };
    const incomplete = invoke('full');
    assert.equal(incomplete.status, 1);
    assert.match(incomplete.stderr, /requires workerd/u);
    assert.doesNotMatch(incomplete.stdout, /\[clean\]/u);
    for (const [key, options] of [['MAVEN_ARGS', '--define test=SampleTest#wrong'],
        ['MAVEN_OPTS', '-Dtest=*Test,!SampleTest#verify'], ['JDK_JAVA_OPTIONS', '"-Dgroups=other"'],
        ['JAVA_TOOL_OPTIONS', '-Dpacket.capacity.sample=1'], ['_JAVA_OPTIONS', '-DexcludedGroups=other']]) {
        const rejected = invoke('success', { [key]: options });
        assert.equal(rejected.status, 1);
        assert.ok(rejected.stderr.includes(key) && !rejected.stderr.includes(options));
        assert.doesNotMatch(rejected.stdout, /\[java\]/u);
    }
    const success = invoke('success', {
        MAVEN_OPTS: '-Xmx1g -Dfile.encoding=UTF-8', GRADLE_OPTS: '-Dfixture.keep=true',
    });
    assert.equal(success.status, 0, success.stdout + success.stderr);
    assert.match(success.stdout, /1 executed/u);
    assert.match(success.stdout, /focus: exit=0 elapsed=/u);
    const failed = invoke('fail');
    assert.equal(failed.status, 17);
    assert.match(failed.stdout, /focus: exit=17 elapsed=/u);
    for (const [mode, code] of [['active', 1], ['active-failed', 17]]) {
        const result = invoke(mode);
        assert.equal(result.status, code);
        const marker = fs.readFileSync(path.join(root, 'owned-marker'), 'utf8');
        assert.ok(fs.existsSync(marker));
        assert.ok(result.stderr.includes(path.dirname(marker)));
    }
    for (const mode of ['stale', 'touch', 'wrong', 'skip', 'broken', 'disabled']) {
        const failure = invoke(mode);
        assert.notEqual(failure.status, 0, mode);
        assert.match(failure.stderr, /Missing or empty test selection|reported failure|Unexpected skip/u);
    }
    if (win) t.diagnostic('verified:regression-launcher');
});

test('应用分片核对实际报告，遗漏、重叠或空分片必须失败', t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'shard fixture '));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const reports = path.join(root, 'target/surefire-reports');
    const source = path.join(root, 'src/test/java/demo');
    fs.mkdirSync(source, { recursive: true });
    fs.mkdirSync(reports, { recursive: true });
    const invoke = shard => spawnSync(process.platform === 'win32' ? 'python' : 'python3', [
        fileURLToPath(new URL('../summarize-surefire.py', import.meta.url)), reports, '--shard', shard
    ], {encoding: 'utf8', windowsHide: true, env: { ...process.env, GITHUB_STEP_SUMMARY: path.join(root, 'summary') }});
    const write = name => fs.writeFileSync(path.join(reports, 'TEST-demo.' + name + '.xml'),
        '<testsuite name="demo.' + name + '" tests="1" failures="0" errors="0" skipped="0" time="1"><testcase name="check"/></testsuite>');
    fs.writeFileSync(path.join(source, 'BootTest.java'),
        '@DisplayName("renamed") @Tag (value = "plugin-boot") @Tag("process")\n'
        + '@org.junit.jupiter.api.Tag\n("boot-lifecycle") class BootTest { @Test void check() {} }');
    fs.writeFileSync(path.join(source, 'DefaultTest.java'),
        '/*\n@Tag("process")\n*/ @Tag("future-tag") class DefaultTest { @Test void check() {} }');
    fs.writeFileSync(path.join(source, 'Example.java'), 'class Example { String example = "@Test"; }');
    assert.match(invoke('general').stderr, /zero test cases/u);
    write('DefaultTest');
    assert.equal(invoke('general').status, 0);
    const report = path.join(reports, 'TEST-demo.DefaultTest.xml');
    const original = fs.readFileSync(report, 'utf8');
    const property = (name, value) => fs.writeFileSync(report, original.replace('<testcase',
        `<properties><property name="${name}" value="${value}"/></properties><testcase`));
    property('regression.test', '');
    assert.equal(invoke('general').status, 0);
    for (const name of ['test', 'regression.test', 'regression.includesFile', 'regression.excludesFile']) {
        property(name, '*Test,!DefaultTest#other');
        assert.match(invoke('general').stderr, /Unexpected Surefire test filter/u);
    }
    property('packet.capacity.sample', '1');
    assert.match(invoke('general').stderr, /Unexpected packet capacity sample/u);
    for (const reason of ['disabled', 'System property [http.api.official-integration] does not exist',
        'System property [history.scale] does not exist']) {
        fs.writeFileSync(report, original.replace('tests="1"', 'tests="2"').replace('skipped="0"', 'skipped="1"')
            .replace('</testsuite>', '<testcase name="other"><skipped message="' + reason + '"/></testcase></testsuite>'));
        assert.match(invoke('general').stderr, /Unexpected skip/u);
    }
    fs.writeFileSync(report, original.replace('tests="1"', 'tests="2"')
        .replace('</testsuite>', '<testcase name="check"/></testsuite>'));
    assert.match(invoke('general').stderr, /Duplicate test case/u);
    for (const [index, expected] of [[1, /Duplicate test case/u], [3, /Invalid invocation indices/u], [2, null]]) {
        fs.writeFileSync(report, original.replace('tests="1"', 'tests="2"')
            .replace('<testcase name="check"/>', '<testcase name="check(int)[' + index + ']" classname="new"/>'
                + '<testcase name="check(int)[1]" classname="old"/>'));
        const result = invoke('general');
        if (expected) assert.match(result.stderr, expected);
        else assert.equal(result.status, 0, result.stderr);
    }
    write('DefaultTest');
    fs.writeFileSync(path.join(source, 'NewTest.java'), 'class NewTest { @Test void check() {} }');
    assert.match(invoke('general').stderr, /missing=.*NewTest/u);
    write('NewTest');
    write('BootTest');
    assert.match(invoke('general').stderr, /unexpected=.*BootTest/u);
    assert.match(invoke('plugin-boot-lifecycle').stderr, /unexpected=.*DefaultTest/u);
});

test('Node 入口执行全部真实用例与顶层断言，拒绝漏文件、未知跳过和失败', t => {
    const cwd = fs.mkdtempSync(path.join(os.tmpdir(), 'node checks '));
    t.after(() => fs.rmSync(cwd, { recursive: true, force: true }));
    const worker = path.join(cwd, 'cloudflare/worker');
    const scripts = path.join(cwd, 'scripts/ci');
    fs.mkdirSync(path.join(worker, 'test'), { recursive: true });
    fs.mkdirSync(scripts, { recursive: true });
    for (const name of ['regression.py', 'surefire_reports.py', 'node-tests.mjs', 'node-results.mjs']) {
        fs.copyFileSync(new URL('../' + name, import.meta.url), path.join(scripts, name));
    }
    fs.writeFileSync(path.join(cwd, 'pom.xml'), '<project/>');
    fs.copyFileSync(new URL('../../../cloudflare/worker/package.json', import.meta.url), path.join(worker, 'package.json'));
    const init = spawnSync('git', ['init', '-q'], { cwd, windowsHide: true });
    assert.equal(init.status, 0, init.stderr.toString());
    const invoke = (options, expected = 0, group = 'worker') => {
        const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3',
            ['-B', '-X', 'utf8', 'scripts/ci/regression.py', 'node', group], {
                cwd, windowsHide: true, encoding: 'utf8', env: { ...process.env, NODE_OPTIONS: options },
            });
        assert.ifError(result.error);
        assert.equal(result.status, expected, result.stdout + result.stderr);
        return result.stderr;
    };
    const suite = path.join(worker, 'test/renamed.test.js');
    const log = path.join(worker, 'executed');
    const record = "import {appendFileSync} from 'node:fs'; const mark = v => appendFileSync('executed', v);";
    fs.writeFileSync(suite, record + "import test from 'node:test'; test('new',()=>mark('A')); test('另一个',()=>mark('B'));");
    fs.writeFileSync(path.join(worker, 'test/plain.test.js'), record + "mark('C');");
    for (const options of ['--test-name-pattern=^none', '--test-name-pattern=^new', '--test-shard=1/2', '--test-only']) {
        fs.writeFileSync(log, '');
        invoke(options);
        assert.equal([...fs.readFileSync(log, 'utf8')].sort().join(''), 'ABC');
    }
    fs.writeFileSync(log, '');
    const direct = spawnSync(process.execPath, [path.join(scripts, 'node-tests.mjs'), 'test/*.test.js'], {
        cwd: worker, windowsHide: true, encoding: 'utf8',
        env: { ...process.env, Node_Options: '--test-name-pattern=^new', node_test_context: 'child-v8' },
    });
    assert.equal(direct.status, 0, direct.stdout + direct.stderr);
    assert.equal([...fs.readFileSync(log, 'utf8')].sort().join(''), 'ABC');
    fs.writeFileSync(path.join(worker, 'missing.test.js'), record);
    assert.match(invoke('', 1), /missing=.*missing\.test\.js/u);
    fs.unlinkSync(path.join(worker, 'missing.test.js'));
    fs.writeFileSync(suite, "import test from 'node:test'; test.skip('later',()=>{});");
    assert.match(invoke('', 1), /Unexpected Node test skip/u);
    fs.writeFileSync(suite, "import test from 'node:test'; test('failure',()=>{ throw Error('fixture-failed'); });");
    assert.match(invoke('--test-skip-pattern=failure', 1), /fixture-failed/u);

    const windows = path.join(scripts, 'test');
    fs.mkdirSync(windows);
    for (const role of ['windows-proxy', 'compose-launchers', 'regression-launcher', 'aot-launchers']) {
        fs.writeFileSync(path.join(windows, role + '.windows.test.mjs'),
            "import test from 'node:test'; test('renamed', t => t.diagnostic('verified:" + role + "'));");
    }
    const renamed = path.join(windows, '新名字.windows.test.mjs');
    fs.renameSync(path.join(windows, 'windows-proxy.windows.test.mjs'), renamed);
    invoke('--test-name-pattern=^none', 0, 'windows-node');
    fs.unlinkSync(renamed);
    assert.match(invoke('', 1, 'windows-node'), /Incomplete Node platform results/u);
});


test('浏览器历史回归需完整覆盖每种恢复时序，重复与遗漏均失败', t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'bfcache fixture '));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const cases = [];
    for (const timing of ['ready', 'auth', 'page-i18n', 'login-i18n'])
        for (const responseBeforeReturn of timing === 'ready' ? [false] : [false, true])
            for (const changed of [true, false]) for (const direction of ['forward', 'back'])
                cases.push({ timing, direction, changed, responseBeforeReturn,
                    persisted: true, result: 'PASS', accepted: 1, pageErrors: 0 });
    const log = path.join(root, 'results.json');
    const verify = (lines, kind = 'history') => {
        fs.writeFileSync(log, JSON.stringify(lines));
        const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3', ['-B', '-c',
            'import sys, regression; regression.verify_' + kind + '(regression.Path(sys.argv[1]))', log],
        { cwd: fileURLToPath(new URL('..', import.meta.url)), encoding: 'utf8', windowsHide: true });
        assert.ifError(result.error);
        return result;
    };
    assert.equal(verify(cases).status, 0);
    assert.match(verify(cases.slice(1)).stderr, /Missing BFCache cases/u);
    assert.match(verify([...cases, cases[0]]).stderr, /Unexpected BFCache result/u);
    assert.match(verify([{ ...cases[0], result: 'FAIL' }]).stderr, /Unexpected BFCache result/u);
    const results = ['mode-toggle', 'development-pair', 'mixed-pair', 'normal-unset-and-false']
        .map(scenario => ({scenario, passed: ['checked']}));
    const cookies = entries => verify({results: entries, pageErrors: []}, 'cookies');
    assert.equal(cookies(results).status, 0);
    assert.match(cookies([...results, {scenario: 'extra', passed: false}]).stderr, /Unexpected cookie/u);
    for (const passed of [[], 'failed', [false]]) {
        assert.match(cookies([{...results[0], passed}, ...results.slice(1)]).stderr, /Unexpected cookie/u);
    }
    assert.match(verify({results, pageErrors: null}, 'cookies').stderr, /Incomplete cookie/u);
});

test('平台限定的跳过只匹配所属系统及具体场景', t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'platform checks '));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const check = String.raw`
import sys, os, regression as r, surefire_reports as reports
from types import SimpleNamespace
from unittest.mock import patch
root = r.Path(sys.argv[1])
for name in ['WindowsWindowPlacementTest', 'GuiComposePluginTest']:
    suite = 'top.sywyar.pixivdownload.guicompose.' + name
    report = root / ('TEST-' + suite + '.xml')
    for platform in ['nt', 'posix']:
        for titles, skip in [(['改名'], '<skipped/>'), (['other'], '<skipped/>'),
                             (['first', 'second'], '<skipped/>'), (['other'], '<skipped message="disabled"/>'),
                             (['other'], '<skipped>unknown</skipped>')]:
            cases = ''.join(f'<testcase classname="{suite}" name="{t}">{skip}</testcase>' for t in titles)
            report.write_text(f'<testsuite name="GUI" tests="{len(titles)}" skipped="{len(titles)}" errors="0" '
                              f'failures="0" time="1">{cases}</testsuite>', encoding='utf8')
            allowed = platform == 'posix' and name == 'WindowsWindowPlacementTest' and len(titles) == 1 and skip == '<skipped/>'
            with patch.object(reports, 'os', SimpleNamespace(name=platform)):
                try:
                    r.cases_in(report, gradle=True)
                except ValueError as error:
                    assert 'Unexpected skipped Gradle tests' in str(error) and not allowed
                else:
                    assert allowed
report.write_text('<testsuite name="GUI" tests="2" skipped="0" errors="0" failures="0" time="1">'
                  + f'<testcase classname="{suite}" name="duplicate"/>' * 2 + '</testsuite>', encoding='utf8')
try:
    r.cases_in(report, gradle=True)
except ValueError as error:
    assert 'Duplicate test case' in str(error)
else:
    raise AssertionError('Duplicate Gradle result accepted')
assert not reports.allowed_skip('test.OtherTest', 'System property [test.compose.universal] does not exist')
systems = {'Windows': 'Windows 11', 'Linux': 'Linux', 'Darwin': 'Mac OS X'}
for host, local in systems.items():
    with patch('platform.system', return_value=host):
        for system in [*systems.values(), 'WindowsSomething']:
            reason = 'Disabled on operating system: ' + system
            assert reports.allowed_skip(suite, reason, system=system) == (system == local)
            assert not reports.allowed_skip(suite, reason + '-wrong', system=system)
            assert not reports.allowed_skip(suite, reason)
assert reports.allowed_skip(suite, 'Assumption failed: requires:desktop', full=True) == (os.name != 'nt')
assert not reports.allowed_skip('test.PluginMainStorageTest', 'Assumption failed: assumption is not true')
assert not reports.allowed_skip('test.OtherTest', 'Assumption failed: requires:distribution build')
assert not reports.allowed_skip('test.OtherTest', 'Assumption failed: requires:unknown')
for message in ['test', '调整说明']:
    assert reports.allowed_skip('test.DistributionPackagingBoundaryTest', 'Assumption failed: requires:distribution ' + message)
with patch.dict(os.environ, PIXIV_TEST_POSTGRES_URL='fixture'):
    assert not reports.allowed_skip('test.PluginMainStorageTest', 'Assumption failed: requires:postgres')
    assert not reports.allowed_skip('test.OtherTest', 'Environment variable [PIXIV_TEST_POSTGRES_URL] does not exist')
for name, reason in [('StartupSplashTest', 'Assumption failed: requires:native-splash'),
                     ('DesktopUiRecoveryDialogTest', 'System property [pixivdownload.test.nativeRecovery] does not exist')]:
    assert reports.allowed_skip('test.' + name, reason)
    assert reports.allowed_skip('test.' + name, reason, full=True) == (os.name != 'nt')
def path(name):
    return str(r.ROOT / 'scripts/ci/test' / (name + '.test.mjs'))
scenarios = [dict(file=path(str(i)+'.windows'), verified=key) for i, key in enumerate(
    ['windows-proxy', 'compose-launchers', 'regression-launcher', 'aot-launchers'])]
passed = [dict(file=e['file'], name='renamed') for e in scenarios]
def verify(group, markers, skips, valid, cases=passed, **changes):
    counts = dict(tests=len(cases)+len(skips), passed=len(cases), skipped=len(skips), failed=0, cancelled=0, todo=0)
    counts.update(changes)
    results = root / 'events'
    results.write_text('\n'.join(map(r.json.dumps, [*cases, *markers, *skips, counts])), encoding='utf8')
    try:
        entries = passed if group == 'windows-node' else [*cases, *skips]
        files = {r.Path(e['file']).relative_to(r.ROOT).as_posix() for e in entries}
        r.verify_node(group, results, files)
    except ValueError as error:
        assert 'Node' in str(error) and not valid
    else:
        assert valid
verify('windows-node', scenarios, [], True)
for scenario in scenarios:
    verify('windows-node', scenarios, [], False, [e for e in passed if e['file'] != scenario['file']])
    verify('windows-node', [e for e in scenarios if e != scenario], [], False)
    verify('windows-node', scenarios, [dict(file=scenario['file'], skip='disabled')], False)
verify('windows-node', scenarios, [], False, failed=1)
verify('windows-node', [*scenarios[1:], dict(scenarios[0], file=scenarios[1]['file'])], [], False)
file, reason = ('another.posix', 'posix-wrapper') if os.name == 'nt' else ('another.windows', 'windows-proxy')
event = dict(file=path(file), skip=reason)
required = scenarios if os.name == 'nt' else [dict(file=path('other.posix'), verified='posix-wrapper')]
verify('test-js', required, [event], False, [])
for skips in [[event], [], [event, event], [dict(event, skip=True)], [dict(event, file=path('other'))]]:
    verify('test-js', required, skips, skips == [event], [dict(file=e['file']) for e in required])
for group, keys in r.POSIX_SCENARIOS.items():
    markers = [dict(file=path(str(i)+'.posix'), verified=key) for i,key in enumerate(keys)]
    events = [dict(file=e['file']) for e in markers]
    skips = [dict(file=path('renamed.windows'), skip='windows-proxy')] if group == 'test-js' else []
    with patch.object(r, 'os', SimpleNamespace(name='posix')):
        verify(group, markers, skips, True, events)
        verify(group, markers[:-1], skips, False, events)
`;
    const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3', ['-E', '-B', '-X', 'utf8', '-c', check, root],
        { cwd: fileURLToPath(new URL('..', import.meta.url)), windowsHide: true, encoding: 'utf8' });
    assert.ifError(result.error);
    assert.equal(result.status, 0, result.stdout + result.stderr);
});
