import { availableParallelism } from 'node:os';

// Windows 的 test:js 同时派生大量 Git 和 PowerShell 进程，限制文件并发以降低 AOT 就绪超时风险。
const windowsLimit = 4;
export const testFlags = ['--test'];
if (process.platform === 'win32' && process.env.npm_lifecycle_event === 'test:js' && availableParallelism() > windowsLimit) {
    testFlags.push(`--test-concurrency=${windowsLimit}`);
}

// 和 spec 并行输出可核对的用例、平台条件与整轮计数，保留原始失败日志。
export default async function* results(events) {
    if (process.env.NODE_OPTIONS || process.execArgv.some(arg =>
        !testFlags.includes(arg) && !arg.startsWith('--test-reporter=') && !arg.startsWith('--test-reporter-destination='))) {
        throw new Error('Unexpected Node test options');
    }
    for await (const { type, data } of events) {
        if (type === 'test:pass' && data.details.type !== 'suite') {
            const { file, name, skip, details } = data;
            yield JSON.stringify({ file, name, skip, ms: details.duration_ms }) + '\n';
        } else if (type === 'test:diagnostic' && data.file && data.message.startsWith('verified:')) {
            yield JSON.stringify({ file: data.file, verified: data.message.slice('verified:'.length) }) + '\n';
        } else if (type === 'test:summary') {
            // 直接执行顶层断言的文件没有 node:test 子汇总。被过滤到零项的文件有空汇总。
            if (data.success && data.file && !data.counts.tests) {
                throw new Error('Empty Node test suite: ' + data.file);
            }
            if (!data.file) yield JSON.stringify(data.counts) + '\n';
        }
    }
}
