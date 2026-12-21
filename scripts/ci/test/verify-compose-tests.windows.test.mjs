import assert from 'node:assert/strict';
import { test } from 'node:test';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';

const windows = process.platform === 'win32';

function fixture(t) {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'compose verification '));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const scripts = path.join(root, 'scripts/ci');
    const plugin = path.join(root, 'pixivdownload-plugin-gui-compose');
    const reports = path.join(plugin, 'build/test-results/test');
    const source = path.join(plugin, 'src/test/kotlin/example');
    for (const directory of [scripts, reports, source]) fs.mkdirSync(directory, { recursive: true });
    for (const file of ['verify-compose-tests.ps1', 'surefire_reports.py']) {
        fs.copyFileSync(new URL('../' + file, import.meta.url), path.join(scripts, file));
    }
    fs.writeFileSync(path.join(source, 'SampleTest.kt'), 'package example\nclass SampleTest { @Test fun verify() {} }');
    const report = path.join(reports, 'TEST-example.SampleTest.xml');
    const xml = '<testsuite name="本地化名称" tests="1" failures="0" errors="0" skipped="0" time="1">'
        + '<testcase classname="example.SampleTest" name="verify"/></testsuite>';
    return { root, scripts, plugin, report, xml, source };
}

test('Compose 验收传递 Gradle 参数并拒绝旧报告、失败与漏测', t => {
    const { root, scripts, plugin, report, xml } = fixture(t);
    fs.writeFileSync(path.join(plugin, windows ? 'gradlew.bat' : 'gradlew'), windows
        ? '@echo off\r\nnode gradle-fixture.mjs %*\r\nexit /b %ERRORLEVEL%\r\n'
        : '#!/bin/sh\nexec node gradle-fixture.mjs "$@"\n', { mode: 0o755 });
    fs.writeFileSync(path.join(plugin, 'gradle-fixture.mjs'), `
        import fs from 'node:fs';
        fs.writeFileSync('arguments.json', JSON.stringify(process.argv.slice(2)));
        const mode = process.env.COMPOSE_FIXTURE_MODE;
        if (mode === 'exit') process.exit(17);
        if (mode === 'success') fs.writeFileSync(${JSON.stringify(report)}, ${JSON.stringify(xml)});
    `);
    for (const shell of windows ? ['powershell', 'pwsh'] : ['pwsh']) {
        for (const mode of ['success', 'exit', 'missing']) {
            fs.writeFileSync(report, xml);
            const result = spawnSync(shell, ['-NoProfile', '-File', path.join(scripts, 'verify-compose-tests.ps1')], {
                cwd: root, encoding: 'utf8', env: { ...process.env, COMPOSE_FIXTURE_MODE: mode }, windowsHide: true,
            });
            assert.ifError(result.error);
            const args = path.join(plugin, 'arguments.json');
            assert.deepEqual(JSON.parse(fs.readFileSync(args)), ['--daemon', 'mavenTest']);
            fs.unlinkSync(args);
            assert.equal(result.status, { success: 0, exit: 17, missing: 1 }[mode], result.stdout + result.stderr);
            assert.equal(fs.existsSync(report), mode === 'success');
        }
    }
    if (windows) t.diagnostic('verified:compose-launchers');
});

test('Gradle 报告逐一核对测试发现、实际执行类、名称、跳过和失败', t => {
    const { scripts, plugin, report, xml, source } = fixture(t);
    const verify = (content, expectedError) => {
        fs.writeFileSync(report, content);
        const result = spawnSync(windows ? 'python' : 'python3',
            [path.join(scripts, 'surefire_reports.py'), '--gradle', plugin], { encoding: 'utf8', windowsHide: true });
        assert.ifError(result.error);
        assert.equal(result.status, 1);
        assert.match(result.stderr, expectedError);
    };
    const empty = xml.replace(/<testcase [^>]*\/>/u, '');
    verify(empty, /Unexpected tests/u);
    verify(empty.replace('tests="1"', 'tests="0"'), /selection mismatch/u);
    verify(xml.replace('name="verify"', ''), /Unnamed test case/u);
    verify(xml.replace('example.SampleTest', 'example.OtherTest'), /Unexpected class/u);
    verify(xml.replace('/>', '><failure/></testcase>'), /reported failure/u);
    for (const key of ['errors', 'failures', 'skipped']) {
        verify(xml.replace(key + '="0"', key + '="1"'), new RegExp('Unexpected ' + key));
    }
    verify(xml.replace('skipped="0"', 'skipped="1"').replace('/>', '><skipped/></testcase>'), /skipped Gradle tests/u);
    fs.writeFileSync(path.join(source, 'LostTest.kt'), 'class LostTest { @Test fun lost() {} }');
    verify(xml, /missing=.*example\.LostTest/u);
});
