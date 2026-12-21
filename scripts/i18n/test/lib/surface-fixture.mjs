'use strict';
/**
 * 测试夹具共享 helper：把真实仓库的「外围 gate surface」文件复制进 fixture 仓库。
 * 单一事实来源，避免各测试文件手写不同清单（与 scripts/ci/gate-surface.json 一致）。
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { after } from 'node:test';

// 每个文件只提交一次真实的初始历史。每个用例独占工作树、.git 和本地配置。
export function repositoryCopies(initialize) {
    const base = fs.mkdtempSync(path.join(os.tmpdir(), 'pixiv gate '));
    after(() => fs.rmSync(base, { recursive: true, force: true }));
    let initial;
    return (parent = base) => {
        initial ??= initialize(base);
        const repo = fs.mkdtempSync(path.join(parent, 'test repo '));
        fs.cpSync(initial, repo, { recursive: true });
        return repo;
    };
}

/** 除 scripts/ci（已整目录复制）外的额外 gate surface 文件。 */
export const GATE_SURFACE_FILES = [
    'scripts/sync-shared-snippets.ps1',
];

/** 把真实仓库的额外 gate surface 文件复制进 fixture（幂等）。 */
export function copyGateSurfaceFiles(srcRoot, dstRoot) {
    fs.mkdirSync(path.join(dstRoot, 'scripts'), { recursive: true });
    fs.mkdirSync(path.join(dstRoot, '.github', 'workflows'), { recursive: true });
    for (const rel of GATE_SURFACE_FILES) {
        fs.copyFileSync(path.join(srcRoot, rel), path.join(dstRoot, rel));
    }
    for (const name of fs.readdirSync(path.join(srcRoot, '.github', 'workflows'))
        .filter((item) => /\.ya?ml$/u.test(item))) {
        fs.copyFileSync(path.join(srcRoot, '.github', 'workflows', name),
            path.join(dstRoot, '.github', 'workflows', name));
    }
}
