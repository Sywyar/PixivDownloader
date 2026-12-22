import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdtempSync, mkdirSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {test} from 'node:test';
import {fileURLToPath} from 'node:url';

const script = fileURLToPath(new URL('../regression_coverage.py', import.meta.url));

test('跨平台对账接受条件展开，拒绝遗漏、重复、实例差异和用错补测环境', t => {
    const folder = mkdtempSync(path.join(tmpdir(), 'regression coverage '));
    t.after(() => rmSync(folder, {recursive: true, force: true}));
    const row = (name, state = 'passed', suite = 'SampleTest') => ['module', 'demo.' + suite, name, state];
    const pg = [row('batch[1]'), row('batch[2]'), row('nativePg', 'windows'),
        row('read', 'passed', 'TranslationJobsTest'), row('read', 'passed', 'TranslationPublicationsTest')];
    const compose = ['pixivdownload-plugin-gui-compose', 'demo.ComposeTest', 'open', 'passed'];
    const groups = {
        general: [row('plain'), row('batch', 'postgres'), row('nativePg', 'postgres'), row('restore', 'recovery')],
        archive: [row('transfer'), row('restore', 'recovered')], process: [row('stop'), row('host', 'release')],
        libraries: [row('desktop', 'windows'), ...pg.slice(-2), compose],
        'windows-compose': [compose],
        'plugin-boot': [row('boot')], 'plugin-boot-lifecycle': [row('restart')],
        'windows-runtime': [row('cleanup')], windows: [row('desktop'), row('nativePg')],
        release: [row('host')], pg17: pg, pg18: pg,
    };
    function record(group, rows, attempt = 1) {
        const dir = path.join(folder, 'cases-' + attempt + '-' + group);
        mkdirSync(dir, {recursive: true});
        writeFileSync(path.join(dir, group + '.json'), JSON.stringify(rows));
    }
    const check = (error) => {
        const result = spawnSync(process.platform === 'win32' ? 'python' : 'python3',
            [script, 'verify', folder], {encoding: 'utf8'});
        if (error) {
            assert.notEqual(result.status, 0);
            assert.match(result.stderr, error);
        } else assert.equal(result.status, 0, result.stderr);
    };
    for (const [group, rows] of Object.entries(groups)) record(group, rows);
    check();
    for (const [group, rows, error] of [
        ['windows', [row('desktop')], /Missing windows.*nativePg/u],
        ['pg17', pg.slice(1), /PostgreSQL invocation mismatch.*batch/u],
        ['release', [row('desktop')], /Missing release.*host/u],
        ['archive', [row('transfer')], /Missing recovery.*restore/u],
        ['process', [row('plain')], /Duplicate case/u],
        ['windows-runtime', [], /Empty group/u],
        ['windows-compose', [row('open')], /Compose invocation mismatch.*ComposeTest/u],
    ]) {
        record(group, rows, 2);
        check(error);
        record(group, groups[group], 2);
    }
    check();
});
