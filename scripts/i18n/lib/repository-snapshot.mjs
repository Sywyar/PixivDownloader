'use strict';
/**
 * 真实 Git 快照物化：让检查器只基于被检查的 Git 快照工作，绝不混入工作树内容。
 *
 * - materializeWorktree()：直接使用仓库工作树（不复制）；
 * - materializeIndex()：git checkout-index --all --prefix=<临时目录>/ 物化 Git index；
 * - materializeRef(ref)：独立临时 index + git read-tree <ref> + git checkout-index，
 *   严格读取给定 commit / tree 的内容；
 *
 * 安全要求：
 * - prefix 必须是绝对路径并以目录分隔符结尾（git checkout-index 契约）；
 * - 不得修改仓库真实 index（GIT_INDEX_FILE 指向临时文件）；
 * - 不得调用会改变当前分支的 checkout；
 * - 临时目录必须位于系统临时目录；删除前做路径边界检查（禁止删除仓库根 / 系统根）；
 * - 不使用 tar / rsync 等非 Windows 默认工具；
 * - 所有调用方必须在 finally 中 cleanup；异常路径也不得残留临时目录。
 */

import { execFileSync } from 'child_process';
import fs from 'fs';
import os from 'os';
import path from 'path';

// 惰性创建：只有真正物化快照时才建临时根（导入本模块的进程不残留空目录）。
let TEMP_ROOT = null;

function tempRoot() {
    if (TEMP_ROOT === null) {
        TEMP_ROOT = fs.mkdtempSync(path.join(os.tmpdir(), 'pixivdownload-i18n-snapshot-'));
    }
    return TEMP_ROOT;
}

function tempDir(label) {
    const dir = fs.mkdtempSync(path.join(tempRoot(), label + '-'));
    return dir;
}

function git(args, cwd, env = {}, input) {
    // -c core.autocrlf=false：物化快照必须与 Git index 字节完全一致，
    // 不做工作树换行转换（否则 CRLF 化文件与生成器输出 LF 比较时永远 stale）。
    return execFileSync('git', ['-c', 'core.autocrlf=false', ...args],
        { cwd, encoding: 'utf8', stdio: ['pipe', 'pipe', 'pipe'], env: { ...process.env, ...env }, input });
}

function assertSafeTempDir(dir) {
    const resolved = path.resolve(dir);
    const tmpResolved = path.resolve(os.tmpdir());
    if (!resolved.startsWith(tmpResolved + path.sep) && resolved !== tmpResolved) {
        throw new Error('refusing to use non-temp directory for snapshot materialization: ' + resolved);
    }
}

/**
 * 删除临时目录（路径边界检查：只允许删除系统临时目录下的内容，且不得是仓库根 / 系统根）。
 * Windows 上子进程句柄可能短暂残留导致 rm 失败，重试几次再放弃。
 */
function removeTempDir(dir) {
    const resolved = path.resolve(dir);
    assertSafeTempDir(resolved);
    fs.rmSync(resolved, { recursive: true, force: true, maxRetries: process.platform === 'win32' ? 5 : 0, retryDelay: 100 });
}

/**
 * 逐级 symlink 检查：从文件系统根到 dir，逐段 lstatSync()，每个已存在组件都不得是
 * symlink（junctions 在 Windows 上同样被 lstat 识别为 symlink）。不能只检查最近
 * 存在的一个节点——中间组件被替换为 symlink 同样构成逃逸面。
 */
function assertNoSymlinkPath(dir) {
    const resolved = path.resolve(dir);
    let current = path.parse(resolved).root;
    const rest = resolved.slice(current.length).split(path.sep).filter(Boolean);
    for (const segment of rest) {
        current = path.join(current, segment);
        let st = null;
        try {
            st = fs.lstatSync(current);
        } catch (e) {
            if (e.code !== 'ENOENT') throw e;
            break; // 组件不存在：后续组件尚未创建，无可检查节点
        }
        if (st.isSymbolicLink()) {
            throw new Error('refusing to materialize through a symlink path component: ' + current);
        }
    }
}

export function assertSnapshotDestination(repoRoot, outputDir) {
    const dest = path.resolve(outputDir);
    const repo = path.resolve(repoRoot);
    if (dest === path.parse(dest).root) throw new Error('output must not be the filesystem root: ' + dest);
    const relative = path.relative(dest, repo);
    if (!relative) throw new Error('output must not be the repository root: ' + dest);
    if (!path.isAbsolute(relative) && relative.split(path.sep)[0] !== '..') {
        throw new Error('output must not be an ancestor of the repository root: ' + dest);
    }
    if (path.relative(repo, dest).split(path.sep)[0].toLowerCase() === '.git') {
        throw new Error('output must not be inside .git: ' + dest);
    }
    assertNoSymlinkPath(dest);
}

/** 检查 ref 在仓库中可解析，避免把任意字符串塞给 git read-tree。 */
function assertRefExists(repoRoot, ref) {
    git(['rev-parse', '--verify', '--quiet', ref + '^{commit}'], repoRoot);
}

/**
 * 物化 Git index 到临时目录。
 * @returns {{root: string, cleanup: () => void}} root 为绝对路径（含尾部语义）
 */
function materializeIndex(repoRoot) {
    const root = tempDir('index');
    const prefix = root.endsWith(path.sep) ? root : root + path.sep;
    git(['checkout-index', '--all', '--prefix=' + prefix], repoRoot);
    return {
        root,
        cleanup() {
            removeTempDir(root);
        },
    };
}

/**
 * 物化给定 commit / ref 的 tree 到临时目录（独立临时 index，不改仓库 index）。
 * @returns {{root: string, cleanup: () => void}}
 */
function materializeRef(repoRoot, ref) {
    assertRefExists(repoRoot, ref);
    const root = tempDir('ref');
    const indexFile = path.join(tempRoot(), 'tmp-index-' + process.pid + '-' + Math.random().toString(36).slice(2));
    try {
        git(['read-tree', ref], repoRoot, { GIT_INDEX_FILE: indexFile });
        const prefix = root.endsWith(path.sep) ? root : root + path.sep;
        git(['checkout-index', '--all', '--prefix=' + prefix], repoRoot, { GIT_INDEX_FILE: indexFile });
    } finally {
        fs.rmSync(indexFile, { force: true });
    }
    return {
        root,
        cleanup() {
            removeTempDir(root);
        },
    };
}

/**
 * 从给定 ref（commit / tree）物化指定相对路径子集。
 * 路径从 git ls-tree -r 精确枚举，只物化匹配路径前缀（允许目录）或精确路径（文件）的条目；
 * 未命中任何条目时返回空快照（root 存在、无文件），由调用方决定兼容语义。
 * 独立临时 index + read-tree + checkout-index --stdin，绝不使用 tar / rsync / zip。
 * @param {string} repoRoot
 * @param {string} ref 必须是仓库内可解析的 commit / tree（会被 rev-parse 验证）
 * @param {Array<string>} paths 相对仓库根的路径前缀（如 'scripts/i18n'）
 * @returns {{root: string, cleanup: () => void}}
 */
function materializePaths(repoRoot, ref, paths) {
    assertRefExists(repoRoot, ref);
    const root = tempDir('paths');
    const indexFile = path.join(tempRoot(), 'tmp-index-' + process.pid + '-' + Math.random().toString(36).slice(2));
    try {
        git(['read-tree', ref], repoRoot, { GIT_INDEX_FILE: indexFile });
        const selected = selectPaths(repoRoot, ref, paths);
        if (selected.length > 0) {
            checkoutIndexTo(repoRoot, root, { indexFile, paths: selected });
            verifyMaterializedTree(repoRoot, ref, root, paths);
        }
    } finally {
        fs.rmSync(indexFile, { force: true });
    }
    return {
        root,
        cleanup() {
            removeTempDir(root);
        },
    };
}

/**
 * 从 ls-tree 枚举匹配给定路径前缀 / 精确路径的条目名（确定性排序）。
 */
function selectPaths(repoRoot, ref, paths) {
    const args = ref === null ? ['ls-files', '--cached', '-z'] : ['ls-tree', '-rz', '--name-only', ref];
    const matches = pathSelector(paths);
    return git(args, repoRoot).split('\0').filter(name => name && matches(name));
}

function pathSelector(paths) {
    if (paths == null) return () => true;
    const wanted = paths.map(p => p.split(path.sep).join('/'));
    const prefixes = wanted.map(p => p.endsWith('/') ? p : p + '/');
    return name => wanted.includes(name) || prefixes.some(prefix => name.startsWith(prefix));
}

/**
 * checkout-index 到指定输出目录（core.symlinks=true：POSIX 下按 Git 语义物化符号链接；
 * Windows 无法创建符号链接的场景由调用方预先检测并显式失败，绝不静默跳过）。
 */
function checkoutIndexTo(repoRoot, outputDir, { indexFile, paths } = {}) {
    assertSnapshotDestination(repoRoot, outputDir);
    fs.mkdirSync(outputDir, { recursive: true });
    const prefix = outputDir.endsWith(path.sep) ? outputDir : outputDir + path.sep;
    const args = ['-c', 'core.autocrlf=false', '-c', 'core.symlinks=true', 'checkout-index', '-f'];
    if (paths) {
        args.push('-z', '--stdin');
    } else {
        args.push('--all');
    }
    args.push('--prefix=' + prefix);
    const env = indexFile ? { GIT_INDEX_FILE: indexFile } : {};
    if (paths) {
        git(args, repoRoot, env, paths.join('\0') + '\0');
    } else {
        git(args, repoRoot, env);
    }
}

/** Git index 内容直接物化到用户指定输出目录（不经过临时目录复制）。 */
function materializeIndexTo(repoRoot, outputDir) {
    checkoutIndexTo(repoRoot, outputDir);
    verifyMaterializedIndex(repoRoot, outputDir, null);
    return outputDir;
}

/** 给定 ref 的 tree 直接物化到用户指定输出目录（独立临时 index，不改仓库 index）。 */
function materializeRefTo(repoRoot, ref, outputDir) {
    assertRefExists(repoRoot, ref);
    const indexFile = path.join(tempRoot(), 'tmp-index-' + process.pid + '-' + Math.random().toString(36).slice(2));
    try {
        git(['read-tree', ref], repoRoot, { GIT_INDEX_FILE: indexFile });
        checkoutIndexTo(repoRoot, outputDir, { indexFile });
        verifyMaterializedTree(repoRoot, ref, outputDir, null);
    } finally {
        fs.rmSync(indexFile, { force: true });
    }
    return outputDir;
}

/** 给定 ref 的指定路径子集直接物化到用户指定输出目录。 */
function materializePathsTo(repoRoot, ref, paths, outputDir) {
    assertRefExists(repoRoot, ref);
    const indexFile = path.join(tempRoot(), 'tmp-index-' + process.pid + '-' + Math.random().toString(36).slice(2));
    try {
        git(['read-tree', ref], repoRoot, { GIT_INDEX_FILE: indexFile });
        const selected = selectPaths(repoRoot, ref, paths);
        if (selected.length > 0) {
            checkoutIndexTo(repoRoot, outputDir, { indexFile, paths: selected });
            verifyMaterializedTree(repoRoot, ref, outputDir, paths);
        }
    } finally {
        fs.rmSync(indexFile, { force: true });
    }
    return outputDir;
}

/** 真实 index 中的指定路径子集直接物化到用户指定输出目录（ls-files 精确枚举）。 */
function materializeIndexPathsTo(repoRoot, paths, outputDir) {
    const selected = selectPaths(repoRoot, null, paths);
    if (selected.length > 0) {
        checkoutIndexTo(repoRoot, outputDir, { paths: selected });
        verifyMaterializedIndex(repoRoot, outputDir, paths);
    }
    return outputDir;
}

/** 树中是否存在 symlink 条目（mode 120000）。 */
function hasSymlinksInTree(repoRoot, ref) {
    return git(['ls-tree', '-rz', ref], repoRoot).split('\0').some(entry => entry.startsWith('120000 '));
}

// ---------------------------------------------------------------------------
// 精确物化验证：Git mode / blob hash / symlink 类型与内容 / executable bit /
// 不多文件 / 不缺文件（git ls-tree / git ls-files --stage / git hash-object）
// ---------------------------------------------------------------------------

function* walkDir(root, relPrefix) {
    const entries = fs.readdirSync(relPrefix ? path.join(root, ...relPrefix.split('/')) : root, { withFileTypes: true });
    for (const entry of entries) {
        const rel = relPrefix ? relPrefix + '/' + entry.name : entry.name;
        if (entry.isDirectory()) {
            yield* walkDir(root, rel);
        } else {
            yield rel;
        }
    }
}

function collectExpected(repoRoot, ref, paths) {
    const index = ref === null;
    const args = index ? ['ls-files', '--cached', '--stage', '-z'] : ['ls-tree', '-rz', ref];
    const matches = pathSelector(paths);
    const expected = new Map();
    for (const record of git(args, repoRoot).split('\0')) {
        if (!record) continue;
        const tab = record.indexOf('\t');
        if (tab < 0) throw new Error('snapshot verification: malformed Git entry');
        const name = record.slice(tab + 1);
        if (!matches(name)) continue;
        // index 为 mode oid stage，tree 为 mode type oid。不能把合并冲突折叠成一个文件。
        const [mode, second, third] = record.slice(0, tab).split(' ');
        if (index && third !== '0') throw new Error('snapshot verification: unmerged index path: ' + name);
        expected.set(name, { mode, sha: index ? second : third });
    }
    return expected;
}

function verifySymlinkEntry(repoRoot, outputDir, rel, expectedSha) {
    const full = path.join(outputDir, ...rel.split('/'));
    const st = fs.lstatSync(full);
    if (!st.isSymbolicLink()) {
        throw new Error('snapshot verification: expected symlink but got a regular entry: ' + rel);
    }
    const target = fs.readlinkSync(full, { encoding: 'buffer' });
    const targetHash = git(['hash-object', '--stdin'], repoRoot, {}, target).trim();
    if (targetHash !== expectedSha) {
        throw new Error('snapshot verification: symlink content hash mismatch for ' + rel
            + ' (expected ' + expectedSha + ', got ' + targetHash + ')');
    }
}

function regularFile(outputDir, rel, expectedMode) {
    const full = path.resolve(path.join(outputDir, ...rel.split('/')));
    const st = fs.lstatSync(full, { throwIfNoEntry: false });
    if (!st) throw new Error('snapshot verification: missing file: ' + rel);
    if (st.isSymbolicLink()) {
        throw new Error('snapshot verification: expected a regular file but got a symlink: ' + rel);
    }
    if (!st.isFile()) {
        throw new Error('snapshot verification: expected a regular file but got ' + st.mode + ': ' + rel);
    }
    if (process.platform !== 'win32') {
        const hasExec = (st.mode & 0o111) !== 0;
        const wantExec = expectedMode === '100755';
        if (hasExec !== wantExec) {
            throw new Error('snapshot verification: executable bit mismatch for ' + rel
                + ' (expected ' + expectedMode + ', fs mode ' + st.mode.toString(8) + ')');
        }
    }
    return { full, st };
}

function verifyBlobs(repoRoot, files) {
    if (!files.length) return;
    // --stdin-paths 按行读取带引号的路径。禁用 attributes 和换行转换，仍逐个比较原始 blob。
    const paths = files.map(file => JSON.stringify(file.full)).join('\n') + '\n';
    const hashes = git(['hash-object', '--no-filters', '--stdin-paths'], repoRoot, {}, paths).trimEnd().split('\n');
    if (hashes.length !== files.length) throw new Error('snapshot verification: incomplete Git hash results');
    for (const [i, { full, rel, sha, st }] of files.entries()) {
        const after = fs.lstatSync(full);
        if (['dev', 'ino', 'mode', 'size', 'mtimeMs', 'ctimeMs'].some(key => st[key] !== after[key])) {
            throw new Error('snapshot verification: file changed during verification: ' + rel);
        }
        if (hashes[i] !== sha) {
            throw new Error('snapshot verification: blob hash mismatch for ' + rel
                + ' (expected ' + sha + ', got ' + hashes[i] + ')');
        }
    }
}

/**
 * 验证 ref 的指定路径子集在 outputDir 中精确物化：
 * - Git mode 与文件类型（blob / symlink）；
 * - 普通文件 blob hash（git hash-object 与 ls-tree sha 一致）；
 * - symlink 类型 + 内容（readlink 内容 hash 与 blob sha 一致）；
 * - executable bit（非 Windows 平台）；
 * - 不得缺文件、不得多文件。
 * 任何不一致抛 Error（fail closed）。
 */
function verifyMaterializedTree(repoRoot, ref, outputDir, paths) {
    if (!ref) throw new Error('snapshot verification: tree reference required');
    verifySnapshot(repoRoot, ref, outputDir, paths);
}

function verifyMaterializedIndex(repoRoot, outputDir, paths) {
    verifySnapshot(repoRoot, null, outputDir, paths);
}

function verifySnapshot(repoRoot, ref, outputDir, paths) {
    assertSnapshotDestination(repoRoot, outputDir);
    const expected = collectExpected(repoRoot, ref, paths);
    for (const rel of walkDir(outputDir, '')) {
        if (!expected.has(rel)) {
            throw new Error('snapshot verification: extra file not in the requested paths: ' + rel);
        }
    }
    const files = [];
    for (const [rel, { mode, sha }] of expected) {
        if (mode === '120000') verifySymlinkEntry(repoRoot, outputDir, rel, sha);
        else files.push({ rel, sha, ...regularFile(outputDir, rel, mode) });
    }
    verifyBlobs(repoRoot, files);
}

/** index 中是否存在 symlink 条目（mode 120000）。 */
function hasSymlinksInIndex(repoRoot) {
    return git(['ls-files', '--stage', '-z'], repoRoot).split('\0').some(entry => entry.startsWith('120000 '));
}

/** worktree 模式：直接使用仓库根（不做复制）；cleanup 为 no-op。 */
function materializeWorktree(repoRoot) {
    return {
        root: repoRoot,
        cleanup() {
            // nothing to clean: worktree 属于用户
        },
    };
}

/** 会话级临时目录清理（进程退出时由调用方显式调用；幂等）。 */
function cleanupAll() {
    if (TEMP_ROOT !== null) {
        removeTempDir(TEMP_ROOT);
        TEMP_ROOT = null;
    }
}

export {
    materializeWorktree, materializeIndex, materializeRef, materializePaths, cleanupAll,
    materializeIndexTo, materializeRefTo, materializePathsTo, materializeIndexPathsTo,
    hasSymlinksInTree, hasSymlinksInIndex,
    verifyMaterializedTree, verifyMaterializedIndex,
};

export default {
    materializeWorktree, materializeIndex, materializeRef, materializePaths, cleanupAll,
    materializeIndexTo, materializeRefTo, materializePathsTo, materializeIndexPathsTo,
    hasSymlinksInTree, hasSymlinksInIndex,
    verifyMaterializedTree, verifyMaterializedIndex,
};
