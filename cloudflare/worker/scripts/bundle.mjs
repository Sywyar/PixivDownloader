// 合并成单个 ES module，供 Cloudflare 网页编辑器粘贴。源码只用 Web 标准 API，没有依赖。
import fs from 'node:fs';

const order = ['rules', 'crypto', 'github', 'tasks', 'triage', 'index'];
const parts = order.map((name) => fs.readFileSync(new URL(`../src/${name}.js`, import.meta.url), 'utf8')
    .replace(/^import [\s\S]*? from '\.\/[a-z]+\.js';\n/gmu, '')
    .replace(/^export (?!default)/gmu, ''));
const names = parts.flatMap((part) => [...part.matchAll(/^(?:async function|function|const|class) ([A-Za-z]\w*)/gmu)].map(([, name]) => name));
const repeated = names.filter((name, index) => names.indexOf(name) !== index);
if (repeated.length) throw new Error(`duplicate top-level names: ${repeated.join(', ')}`);
fs.mkdirSync(new URL('../dist/', import.meta.url), { recursive: true });
fs.writeFileSync(new URL('../dist/worker.js', import.meta.url), parts.join('\n'));
