import { spawnSync } from 'node:child_process';
import { globSync } from 'node:fs';
import { relative } from 'node:path';
import { testFlags } from './node-results.mjs';

const files = process.argv.slice(2);
if (!files.length || files.some(file => file.startsWith('-'))) {
    throw new Error('Expected Node test files or globs without selection flags');
}
const selected = new Set();
for (const pattern of files) {
    const matches = globSync(pattern);
    if (!matches.length) throw new Error('Empty Node test selection: ' + pattern);
    for (const match of matches) {
        const file = relative('.', match);
        if (selected.has(file)) throw new Error('Overlapping Node test selection: ' + file);
        selected.add(file);
    }
}

// npm 可以从 .npmrc 重新注入 NODE_OPTIONS。只在新启动的测试进程中使用本次参数。
const report = process.env.PIXIV_NODE_REPORT;
// Windows 环境变量不区分大小写，展开成普通对象会保留其它拼法。
delete process.env.NODE_OPTIONS;
delete process.env.NODE_TEST_CONTEXT;
delete process.env.PIXIV_NODE_REPORT;
const args = [...testFlags];
if (report) {
    args.push('--test-reporter=spec', '--test-reporter-destination=stdout',
        '--test-reporter=' + new URL('./node-results.mjs', import.meta.url).href,
        '--test-reporter-destination=' + report);
}
const child = spawnSync(process.execPath, [...args, '--', ...selected], { stdio: 'inherit', windowsHide: true });
if (child.error) throw child.error;
process.exitCode = child.status ?? 1;
