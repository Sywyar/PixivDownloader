#!/usr/bin/env node
// 生成或核对 Agent skill 的静态分发文件，安装工具无需克隆源码仓库。
// 用法：node scripts/agent-skill-site.mjs <站点根目录> [--check]
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const skills = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', 'skills');
const check = process.argv.includes('--check');
const site = process.argv.slice(2).find(argument => !argument.startsWith('--'));
if (!site || !fs.existsSync(path.join(site, '.nojekyll'))) {
    // GitHub Pages 只有在站点根有 .nojekyll 时才提供点号开头的目录。
    console.error('Expected a site root containing .nojekyll');
    process.exit(2);
}
const output = path.join(site, '.well-known', 'agent-skills');
const list = directory => fs.readdirSync(directory, { recursive: true, withFileTypes: true })
    .filter(entry => entry.isFile())
    .map(entry => path.relative(directory, path.join(entry.parentPath, entry.name)).split(path.sep).join('/')).sort();
const text = file => fs.readFileSync(file, 'utf8').replace(/\r\n/g, '\n');

const expected = new Map();
const index = [];
for (const name of fs.readdirSync(skills).sort()) {
    const files = list(path.join(skills, name));
    for (const file of files) expected.set(`${name}/${file}`, text(path.join(skills, name, file)));
    const description = /^description: (.+)$/m.exec(expected.get(`${name}/SKILL.md`) ?? '')?.[1];
    if (!description) throw new Error(`${name}/SKILL.md has no description`);
    index.push({ name, description, files });
}
expected.set('index.json', JSON.stringify({ skills: index }, null, 2) + '\n');

const existing = fs.existsSync(output) ? list(output) : [];
const stale = existing.filter(file => !expected.has(file));
const changed = [...expected].filter(([file, content]) =>
    !existing.includes(file) || text(path.join(output, file)) !== content).map(([file]) => file);
if (check) {
    for (const file of [...changed, ...stale]) console.error(`out of date: ${file}`);
    process.exit(changed.length + stale.length ? 1 : 0);
}
for (const file of stale) fs.rmSync(path.join(output, file));
for (const file of changed) {
    fs.mkdirSync(path.dirname(path.join(output, file)), { recursive: true });
    fs.writeFileSync(path.join(output, file), expected.get(file));
}
console.log(`updated ${changed.length}, removed ${stale.length}, total ${expected.size}`);
