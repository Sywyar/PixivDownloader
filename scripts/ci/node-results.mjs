// 和 spec 并行输出可核对的用例、平台条件与整轮计数，保留原始失败日志。
export default async function* results(events) {
    for await (const { type, data } of events) {
        if (type === 'test:pass' && data.details.type !== 'suite') {
            const { file, name, skip, details } = data;
            yield JSON.stringify({ file, name, skip, ms: details.duration_ms }) + '\n';
        } else if (type === 'test:diagnostic' && data.file && data.message.startsWith('verified:')) {
            yield JSON.stringify({ file: data.file, verified: data.message.slice('verified:'.length) }) + '\n';
        } else if (type === 'test:summary' && !data.file) {
            yield JSON.stringify(data.counts) + '\n';
        }
    }
}
