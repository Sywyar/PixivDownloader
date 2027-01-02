'use strict';

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', '..');
const require = createRequire(path.join(ROOT, 'package.json'));
const YAML = require('yaml');
const SURVEY_PROFILE = /-Pofficial-surveys\b/u;
const POLICY = JSON.parse(fs.readFileSync(path.join(ROOT, 'scripts/ci/release-gate-policy.json'), 'utf8'));
const documents = new Map();

function load(rel) {
    const file = path.resolve(ROOT, rel);
    if (!documents.has(file)) documents.set(file, YAML.parse(fs.readFileSync(file, 'utf8')));
    return structuredClone(documents.get(file));
}

function requiredIndex(steps, predicate) {
    const index = steps.findIndex(predicate);
    assert.ok(index >= 0, 'Missing step: ' + predicate);
    return index;
}

function executionSteps(job) {
    return (job.steps || []).flatMap((step) => step.uses?.startsWith('./.github/actions/')
        ? [step, ...executionSteps({ steps: load(`${step.uses}/action.yml`).runs.steps })]
        : [step]);
}

function assertPlatformAcceptance(job, platforms) {
    const { distribution, scenario_group: groups, include } = job.strategy.matrix;
    assert.deepEqual(distribution, platforms);
    assert.deepEqual(groups, ['startup', 'failures', 'recovery']);
    // 每个平台都要有对应架构的 runner，否则矩阵会多出没有 runs-on 的行。
    const runners = { 'windows-installer': 'windows-latest', 'linux-x64': 'ubuntu-24.04', 'linux-arm64': 'ubuntu-24.04-arm',
        'macos-x64': 'macos-15-intel', 'macos-arm64': 'macos-15' };
    assert.deepEqual(include, platforms.map(platform => ({ distribution: platform, runner: runners[platform] })));
    assert.equal(job.strategy['fail-fast'], false);
    const acceptance = job.steps.find(step => step.uses === './.github/actions/test-release-artifacts');
    assert.equal(acceptance.with.distribution, '${{ matrix.distribution }}');
    assert.equal(acceptance.with.scenario_group, '${{ matrix.scenario_group }}');
}

function ancestors(jobs, id, visited = new Set()) {
    assert.ok(jobs[id], `dependency ${id} exists`);
    if (visited.has(id)) return visited;
    visited.add(id);
    for (const dependency of [jobs[id].needs || []].flat()) ancestors(jobs, dependency, visited);
    return visited;
}

function triggers(doc) {
    return Object.keys(doc.on ?? doc.true ?? {});
}

function secretNames(job) {
    return [...new Set([...JSON.stringify(job).matchAll(/secrets\.([A-Z0-9_]+)/g)]
        .map((match) => match[1]))];
}

function assertActionPins(text) {
    const doc = YAML.parseDocument(text);
    assert.deepEqual(doc.errors, []);
    const jobs = doc.get('jobs')?.items.map(({ value }) => value) || [doc.get('runs')];
    let count = 0;
    for (const job of jobs) {
        for (const step of job?.get('steps')?.items || []) {
            const uses = step.get('uses', true);
            if (!uses || uses.value.startsWith('./')) continue;
            assert.match(uses.value, /@[0-9a-f]{40}$/u, 'external Action must use a full commit SHA');
            assert.match(uses.comment?.trim().split(/\s+/u)[0] || '',
                /^v[1-9][0-9]*(?:\.[0-9]+\.[0-9]+)?$/u, 'external Action must keep a readable version comment');
            count++;
        }
    }
    return count;
}

test('Action 引用按 YAML step 校验完整 SHA 与版本注释，reusable 调用由可信合同校验', () => {
    const action = `actions/checkout@${'a'.repeat(40)}`;
    const workflow = `jobs:\n  reusable:\n    uses: owner/repo/.github/workflows/check.yml@master\n  direct:\n    steps:\n      - uses: ${action} # v8\n`;
    assert.equal(assertActionPins(workflow), 1);
    assert.equal(assertActionPins(workflow.replace('# v8', '# v8.0.1')), 1);
    assert.equal(assertActionPins(`runs:\n  using: composite\n  steps:\n    - uses: ${action} # v8\n`), 1);
    assert.throws(() => assertActionPins(workflow.replace(action, 'actions/checkout@master')), /full commit SHA/u);
    for (const comment of ['', '# v8.0']) {
        assert.throws(() => assertActionPins(workflow.replace('# v8', comment)), /version comment/u);
    }
    const githubRoot = path.join(ROOT, '.github');
    let count = 0;
    for (const rel of fs.readdirSync(githubRoot, { recursive: true })) {
        if (!(path.dirname(rel) === 'workflows' && /\.ya?ml$/u.test(rel))
            && !/^action\.ya?ml$/u.test(path.basename(rel))) continue;
        count += assertActionPins(fs.readFileSync(path.join(githubRoot, rel), 'utf8'));
    }
    assert.ok(count > 0);
    const dependabot = load('.github/dependabot.yml');
    assert.equal(dependabot.version, 2);
    assert.ok(dependabot.updates.some((entry) => entry['package-ecosystem'] === 'github-actions'
        && entry.directory === '/' && entry.schedule?.interval === 'weekly'));
});

test('PR concurrency cancels only earlier validation of the same PR and workflow', () => {
    const evaluate = (text, github) => text.replace(/\$\{\{(.*?)\}\}/g,
        (_, expression) => String(vm.runInNewContext(expression, { github })));
    if (POLICY.gateEpoch >= 8) {
        const caller = load('.github/workflows/pr-quality-gate.yml');
        assert.deepEqual(triggers(caller), ['pull_request']);
        assert.equal(caller.concurrency['cancel-in-progress'], true);
        const first = { event: { pull_request: { number: 1 } } };
        const second = { event: { pull_request: { number: 2 } } };
        assert.equal(evaluate(caller['run-name'], first), 'PR #1');
        assert.equal(evaluate(caller['run-name'], second), 'PR #2');
        assert.notEqual(evaluate(caller.concurrency.group, first), evaluate(caller.concurrency.group, second));
        const textEdit = { event: { ...first.event, action: 'edited', changes: {} } };
        const baseEdit = { event: { ...textEdit.event, changes: { base: {} } } };
        assert.notEqual(evaluate(caller.concurrency.group, first), evaluate(caller.concurrency.group, textEdit));
        assert.equal(evaluate(caller.concurrency.group, first), evaluate(caller.concurrency.group, baseEdit));
        assert.equal(evaluate(caller.concurrency.group, first), evaluate(caller.concurrency.group,
            { event: { ...first.event, action: 'synchronize' } }));
        assert.equal(load('.github/workflows/quality-gate.yml').concurrency, undefined);
        return;
    }
    for (const rel of ['.github/workflows/quality-gate.yml', '.github/workflows/shared-snippets-check.yml']) {
        const { concurrency } = load(rel);
        const run = { workflow: rel, event_name: 'pull_request', event: { pull_request: { number: 1 } }, run_id: 10 };
        const group = (context) => evaluate(concurrency.group, context);
        assert.equal(group(run), group({ ...run, run_id: 11 }));
        assert.notEqual(group(run), group({ ...run, event: { pull_request: { number: 2 } } }));
        assert.notEqual(group(run), group({ ...run, workflow: 'another workflow' }));
        assert.equal(evaluate(concurrency['cancel-in-progress'], run), 'true');
        for (const event_name of ['push', 'workflow_dispatch', 'schedule']) {
            const other = { ...run, event_name, event: { pull_request: {} } };
            assert.notEqual(group(other), group({ ...other, run_id: 11 }));
            assert.equal(evaluate(concurrency['cancel-in-progress'], other), 'false');
        }
    }
});

test('check publication serializes writers for the same head without canceling active publication', () => {
    const { concurrency } = load('.github/workflows/gate-checks.yml');
    const group = (github) => concurrency.group.replace(/\$\{\{(.*?)\}\}/g,
        (_, expression) => String(vm.runInNewContext(expression, { github })));
    const upstream = { event: { workflow_run: { id: 10, head_sha: 'same-head' } }, sha: 'protected-base' };
    assert.equal(concurrency['cancel-in-progress'], false);
    assert.equal(group(upstream), group({ ...upstream, event: { workflow_run: { ...upstream.event.workflow_run, run_attempt: 2 } } }));
    const sameHead = { ...upstream, event: { workflow_run: { id: 11, head_sha: 'same-head' } } };
    assert.equal(group(upstream), group(sameHead));
    assert.equal(concurrency.queue, 'max');
    assert.notEqual(group(upstream), group({ ...upstream, event: { workflow_run: { id: 12, head_sha: 'other-head' } } }));
    const master = { event: { workflow_run: {} }, sha: 'integrated-commit' };
    assert.notEqual(group(upstream), group(master));
    assert.notEqual(group(master), group({ ...master, sha: 'next-integrated-commit' }));
});

test('主线手动全量验证只在完成后核对证据，PR 进行中事件仍撤销旧成功检查', () => {
    if (POLICY.gateEpoch === 5) return;
    const condition = load('.github/workflows/gate-checks.yml').jobs.checks.if;
    for (const [event_name, event, head_branch, action, expected] of [
        ['push', '', '', '', true],
        ['workflow_run', 'pull_request', 'feature', 'in_progress', true],
        ['workflow_run', 'pull_request', 'feature', 'completed', true],
        ['workflow_run', 'workflow_dispatch', 'master', 'in_progress', false],
        ['workflow_run', 'workflow_dispatch', 'master', 'completed', true],
        ['workflow_run', 'workflow_dispatch', 'feature', 'completed', true],
    ]) {
        assert.equal(vm.runInNewContext(condition, { github: {
            event_name, event: { action, workflow_run: { event, head_branch } },
        } }), expected);
    }
});

test('Quality Gate preserves required roles and the active event contract', () => {
    const doc = load('.github/workflows/quality-gate.yml');
    assert.equal(doc.name, 'Quality Gate');
    assert.deepEqual(doc.permissions, { contents: 'read' });
    for (const id of [
        'java-tests', 'javascript-tests', 'signature-guard', 'trusted-gate-contract', 'i18n-check',
    ]) assert.ok(doc.jobs[id], `required job ${id}`);
    for (const event of POLICY.qualityGate.requiredTriggers) {
        assert.ok(triggers(doc).includes(event), `required event ${event}`);
    }
    if (POLICY.gateEpoch === 5) assert.deepEqual(doc.on.push['branches-ignore'], ['gh-pages']);
    else {
        assert.ok(doc.jobs['check-shared-snippets']);
        assert.deepEqual(triggers(doc).sort(), ['workflow_call', 'workflow_dispatch']);
    }
    const javaSteps = Object.values(doc.jobs).flatMap(executionSteps);
    const sdkResolve = javaSteps.find((step) => step.env?.INPUT_TRUSTED_BASE_SHA !== undefined);
    const sdkPackage = javaSteps.find((step) => /-DaltDeploymentRepository=/.test(step.run || ''));
    const sdkContract = javaSteps.find((step) => /sdk-contract\.mjs/.test(step.run || ''));
    assert.equal(sdkResolve.env.INPUT_TRUSTED_BASE_SHA, '${{ inputs.trusted_base_sha }}');
    assert.match(sdkResolve.run, /resolve-trusted-base\.mjs/u);
    assert.ok(sdkPackage, 'SDK consumer artifacts must be built');
    const prepare = (deploy = 0, gradle = 0) => execFileSync('bash', ['-e', '-o', 'pipefail', '-c', `
        mvn() { printf 'MAVEN_ARGUMENT:%s\\n' "$@"; return ${deploy}; }
        function ./gradlew { return ${gradle}; }
        ${sdkPackage.run}
    `], {
        cwd: ROOT, encoding: 'utf8', stdio: 'pipe',
        env: { ...process.env, GITHUB_WORKSPACE: ROOT.replaceAll('\\', '/'), SOURCE_SHA: 'a'.repeat(40) },
    });
    assert.throws(() => prepare(9), error => error.status === 9);
    assert.throws(() => prepare(0, 7), error => error.status === 7);
    assert.throws(() => prepare(9, 7), error => error.status === 9 && /Maven=9 Gradle=7/u.test(error.stderr));
    const sdkArguments = prepare().trim().split('\n').filter(line => line.startsWith('MAVEN_ARGUMENT:'))
        .map(line => line.slice('MAVEN_ARGUMENT:'.length));
    assert.deepEqual(sdkArguments[sdkArguments.indexOf('-pl') + 1].split(','), [
        'pixivdownload-sdk-info', 'pixivdownload-plugin-api', 'pixivdownload-core-api',
        'pixivdownload-sdk-bom', 'pixivdownload-sdk',
    ], 'Maven receives every public SDK module as one argument');
    assert.ok(sdkArguments.includes('deploy'), 'SDK artifacts must reach the staging repository');
    assert.match(sdkContract.run, /git archive "\$SDK_BASE_SHA"/u);
    assert.match(sdkContract.run, /sdk-api-surface\.mjs/u);
    assert.match(sdkContract.run, /sdk-contract\.mjs/u);
    assert.match(sdkContract.run, /--base-sdk-root\b/u);
    assert.match(sdkContract.run, /--candidate-sdk-root\b/u);
    assert.doesNotMatch(sdkContract.run, /continue-on-error|always\(\)|failure\(\)|cancelled\(\)/u);
    for (const id of ['signature-guard', 'trusted-gate-contract']) {
        const resolve = doc.jobs[id].steps.find((step) => step.env?.EVENT_PR_BASE_REF !== undefined);
        const scripts = doc.jobs[id].steps.map((step) => step.run || '').join('\n');
        assert.doesNotMatch(resolve.run, /\$\{\{/);
        assert.equal(resolve.env.EVENT_PR_BASE_REF, '${{ github.event.pull_request.base.ref }}');
        assert.equal(resolve.env.INPUT_TRUSTED_BASE_SHA, '${{ inputs.trusted_base_sha }}');
        assert.match(scripts, /resolve-trusted-base\.mjs/);
        assert.match(scripts, /git show "\$BASE_SHA:\$rel"/);
    }
});

test('SDK 门禁必须取得固定旧插件并执行浏览器验收，入口失败不能变成成功', t => {
    const { jobs } = load('.github/workflows/quality-gate.yml');
    const steps = Object.values(jobs).flatMap(executionSteps);
    const fixtures = steps.find(step => /sdk-legacy-plugin\.mjs/.test(step.run || ''));
    const services = steps.find(step => /sdk-typed-services\.mjs/.test(step.run || ''));
    const browser = steps.find(step => /page-editor-acceptance\.mjs/.test(step.run || ''));
    assert.ok(fixtures && services && browser);
    for (const step of [fixtures, services, browser]) {
        assert.equal(step.if, undefined);
        assert.equal(step['continue-on-error'], undefined);
    }
    assert.ok(jobs['sdk-services'].steps.indexOf(fixtures) < jobs['sdk-services'].steps.indexOf(services));
    assert.equal(services.env.SDK_OLD_PLUGIN_JAR, 'target/sdk-legacy-original.jar');
    assert.equal(services.env.GITHUB_TOKEN, '${{ github.token }}');
    const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'sdk-service-'));
    t.after(() => fs.rmSync(directory, {recursive: true, force: true}));
    const plugins = 'target/sdk-runtime-inputs/plugins';
    fs.mkdirSync(path.join(directory, plugins), {recursive: true});
    const inputs = ['database-sqlite', 'download-workbench'].map(id => `${plugins}/pixivdownload-plugin-${id}-1.jar`);
    for (const input of inputs) fs.writeFileSync(path.join(directory, input), '');
    assert.throws(() => execFileSync('bash', ['-e', '-o', 'pipefail', '-c', `
        node() {
            case "$1" in
                scripts/ci/sdk-version.mjs) echo '{"version":"1.2.3"}' ;;
                -pe) command node "$@" ;;
                *) printf '%s\\n' "$@"; return 23 ;;
            esac
        }
        ${services.run}
    `], {cwd: directory, encoding: 'utf8', stdio: 'pipe'}), error => {
        assert.equal(error.status, 23);
        assert.deepEqual(error.stdout.trim().split(/\r?\n/u), [
            'scripts/ci/sdk-typed-services.mjs', '--build-consumer', 'target/sdk-runtime-inputs/host.jar',
            'target/sdk-tools.jar', 'target/sdk-staging', 'target/sdk-release/PixivDownloader-Plugin-SDK-1.2.3.zip',
            ...inputs, 'target/sdk-typed-services',
        ]);
        return true;
    });
    for (const id of ['sdk-services', 'sdk-pages', 'page-bfcache']) {
        const steps = jobs[id].steps;
        const at = steps.findIndex(step => step.uses === './.github/actions/setup-chromium');
        assert.ok(at > requiredIndex(steps, step => step.run?.startsWith('npm ci')) && at < steps.length - 1);
        assert.equal(steps[at].if, undefined);
    }
    const browserSetup = load('.github/actions/setup-chromium/action.yml');
    assert.equal(browserSetup.inputs.warm.default, 'false');
    const install = browserSetup.runs.steps.find(step => step.run?.includes('playwright install --with-deps chromium'));
    assert.ok(install && !install.if, 'cache hits must not skip browser or OS dependency validation');
    assert.throws(() => execFileSync('bash', ['-e', '-o', 'pipefail', '-c',
        `node() { printf '%s\\n' "$@"; return 17; }\n${browser.run}`], {cwd: ROOT, encoding: 'utf8'}),
        error => error.status === 17 && error.stdout.includes('scripts/ci/page-editor-acceptance.mjs'));
});

test('模板构建收到与 SDK 暂存相同的精确源码参数', () => {
    const sequential = load('.github/actions/verify-sdk/action.yml');
    assert.equal(sequential.inputs.source_sha.required, true);
    assert.deepEqual(sequential.runs.steps.slice(0, 2).map(step => step.uses), [
        './.github/actions/build-sdk', './.github/actions/verify-sdk-consumers',
    ]);
    assert.equal(sequential.runs.steps[0].with.source_sha, '${{ inputs.source_sha }}');
    assert.equal(sequential.runs.steps[1].with.source_sha, '${{ inputs.source_sha }}');
    const sequentialCommands = executionSteps({ steps: sequential.runs.steps }).map(step => step.run || '').join('\n');
    for (const command of ['sdk-legacy-plugin.mjs', 'sdk-typed-services.mjs', 'page-editor-acceptance.mjs', 'page-bfcache-acceptance.mjs']) {
        assert.ok(sequentialCommands.includes(command), `protected predecessor still executes ${command}`);
    }
    const steps = load('.github/actions/build-sdk/action.yml').runs.steps;
    const stage = steps.find(step => /altDeploymentRepository=sdk-staging/u.test(step.run || ''));
    const consumerAction = load('.github/actions/verify-sdk-consumers/action.yml');
    assert.equal(consumerAction.inputs.source_sha.required, true);
    const templates = consumerAction.runs.steps.find(step => /plugin-templates\/pom.xml/u.test(step.run || ''));
    assert.equal(stage.env.SOURCE_SHA, '${{ inputs.source_sha }}');
    assert.equal(templates.env.SOURCE_SHA, stage.env.SOURCE_SHA);
    const sourceSha = 'a'.repeat(40);
    const received = execFileSync('bash', ['-e', '-o', 'pipefail', '-c',
        `mvn() { printf 'MAVEN_ARGUMENT:%s\\n' "$@"; }\nnode() { :; }\n${templates.run}`], {
        cwd: ROOT, encoding: 'utf8', env: { ...process.env, SOURCE_SHA: sourceSha, GITHUB_WORKSPACE: ROOT },
    }).trim().split('\n').map(line => line.slice('MAVEN_ARGUMENT:'.length));
    assert.ok(received.includes(`-Dpixivdownload.source.sha=${sourceSha}`));
    assert.equal(received[received.indexOf('-f') + 1], 'plugin-templates/pom.xml');
    assert.ok(received.includes('verify'));
    assert.ok(received.some(argument => argument.startsWith('-Dpixivdownload.sdk.tools=')));
    assert.ok(!received.includes('-pl'), '所有模板及 SDK 模块都参与构建');
    assert.throws(() => execFileSync('bash', ['-e', '-o', 'pipefail', '-c',
        `mvn() { return 17; }\nnode() { echo unexpected-node-call; }\n${templates.run}`], {
        cwd: ROOT, encoding: 'utf8', env: { ...process.env, SOURCE_SHA: sourceSha, GITHUB_WORKSPACE: ROOT },
    }), error => error.status === 17 && !error.stdout.includes('unexpected-node-call'));
});

test('Java tests and ProGuard run independently and both gate the required Java result', () => {
    const { jobs } = load('.github/workflows/quality-gate.yml');
    const owner = (pattern) => {
        const matches = Object.keys(jobs).filter((id) => executionSteps(jobs[id]).some((step) => pattern.test(step.run || '')));
        assert.equal(matches.length, 1, `one execution owner for ${pattern}`);
        return matches[0];
    };
    const tests = Object.keys(jobs).filter(id => executionSteps(jobs[id]).some(step =>
        /\bmvn\b[^\n]*\btest\b[^\n]*-Duser\.language=/u.test(step.run || '')));
    assert.deepEqual(tests.sort(), ['java-app-tests', 'java-library-tests']);
    const appCommand = executionSteps(jobs['java-app-tests']).find(step => /\bmvn\b.*\btest\b/u.test(step.run || '')).run;
    const libraryCommand = executionSteps(jobs['java-library-tests']).find(step => /\bmvn\b.*\btest\b/u.test(step.run || '')).run;
    const app = jobs['java-app-tests'];
    assert.equal(app.strategy['fail-fast'], false);
    assert.deepEqual(app.strategy.matrix.include, [
        { shard: 'general', filter: '-DexcludedGroups=plugin-boot | process' },
        { shard: 'plugin-boot', filter: '-Dgroups=plugin-boot & !boot-lifecycle' },
        { shard: 'plugin-boot-lifecycle', filter: '-Dgroups=plugin-boot & boot-lifecycle' },
        { shard: 'process', filter: '-Dgroups=process & !plugin-boot & !archive' },
        { shard: 'archive', filter: '-Dgroups=process & !plugin-boot & archive' },
    ]);
    const testStep = app.steps.find(step => step.run === appCommand);
    assert.equal(testStep.env.JUNIT_FILTER, '${{ matrix.filter }}');
    assert.match(appCommand, /-am -Pci-app-tests process-test-classes/u);
    assert.ok(app.steps.some(step => step.run === 'python3 scripts/ci/summarize-surefire.py pixivdownload-app/target/surefire-reports --shard "$TEST_SHARD"'
        && step.env.TEST_SHARD === '${{ matrix.shard }}'));
    const browser = app.steps.find(step => step.run === 'python3 scripts/ci/regression.py browser');
    assert.ok(app.steps.indexOf(browser) > app.steps.indexOf(testStep));
    for (const matrix of app.strategy.matrix.include) {
        const enabled = step => !step.if || vm.runInNewContext(step.if, {matrix});
        assert.equal(enabled(browser), matrix.shard === 'archive');
        const prepare = app.steps.slice(0, app.steps.indexOf(testStep)).filter(enabled);
        const {shard, filter} = matrix;
        const modules = vm.runInNewContext(testStep.env.APP_MODULES.slice(3, -2), {matrix});
        const fixtures = prepare.filter(step => step.run?.includes('process-classes')).map(step => step.run);
        const command = ['mvn() { printf "%s\\n" "$@"; echo; }', ...fixtures, appCommand].join('\n');
        const calls = execFileSync('bash', ['-eu', '-c', command], {encoding: 'utf8', env: { ...process.env,
            JUNIT_FILTER: filter, APP_MODULES: modules, GITHUB_WORKSPACE: '/repo with spaces',
        }}).trim().split('\n\n').map(call => call.split('\n'));
        const args = calls.pop();
        const expected = shard === 'plugin-boot' ? [] :
            [shard === 'plugin-boot-lifecycle' ? 'pixivdownload-plugin-gallery' : 'pixivdownload-official-plugins'];
        assert.deepEqual(calls.map(call => {
            assert.ok(call.includes('-am') && call.includes('process-classes'));
            return call[call.indexOf('-pl') + 1];
        }), expected);
        const projects = args[args.indexOf('-pl') + 1].split(',');
        assert.ok(projects.includes('pixivdownload-app'));
        if (shard === 'archive') assert.ok(projects.includes('pixivdownload-plugin-download-workbench'),
            'OpenAPI recovery loads the workbench media fixture from target/test-classes');
        assert.deepEqual(args.filter(arg => /^-D(?:excludedGroups|groups)=/u.test(arg)), [filter]);
        assert.ok(args.includes('-DfailIfNoTests=true'));
        assert.ok(args.includes('-Dhttp.api.official-integration=true'));
        assert.ok(args.includes('-Dhooks.browser=true'));
        assert.ok(args.includes('-Dhttp.api.official-root=/repo with spaces'));
        if (enabled(browser) || ['general', 'process'].includes(matrix.shard)) {
            assert.ok(prepare.some(step => step.run?.startsWith('npm ci ')));
            assert.ok(prepare.some(step => step.uses === './.github/actions/setup-chromium'));
        }
    }
    assert.ok(libraryCommand.includes('-Dhistory.scale=true'));
    assert.ok(jobs['java-library-tests'].steps.some(step =>
        step.run === 'python3 scripts/ci/surefire_reports.py --libraries'));
    assert.deepEqual(jobs['java-unit-tests'].needs, ['java-app-tests', 'java-library-tests', 'platform-tests']);
    assert.match(libraryCommand, /-pl '!pixivdownload-app' test/u);
    assert.match(appCommand, /-DforkCount=2(?:\s|$)/u);
    assert.match(libraryCommand, /-DforkCount=1(?:\s|$)/u);
    for (const command of [appCommand, libraryCommand]) {
        assert.doesNotMatch(command, /-D(?:test=|skipTests|maven\.test\.skip|surefire\.(?:includes|excludes))/u);
    }
    const build = owner(SURVEY_PROFILE);
    const sdk = owner(/sdk-contract\.mjs/u);
    for (const testJob of tests) {
        assert.notEqual(testJob, build);
        assert.notEqual(testJob, sdk);
        assert.equal(jobs[testJob].needs, undefined);
    }
    for (const [a, b] of [...tests.flatMap(id => [[id, sdk], [id, build]]), [build, sdk]]) {
        assert.equal(ancestors(jobs, a).has(b), false);
        assert.equal(ancestors(jobs, b).has(a), false);
    }
    const required = ancestors(jobs, 'java-tests');
    for (const id of [...tests, 'java-unit-tests', build, owner(/parallel-release-checks\.mjs/u), owner(/sdk-contract\.mjs/u),
        'sdk-consumers', 'sdk-services', 'sdk-pages', 'page-bfcache', 'windows-runtime-tests']) {
        assert.ok(required.has(id), `java-tests must require ${id}`);
    }
    for (const id of ['sdk-consumers', 'sdk-services', 'sdk-pages']) {
        assert.deepEqual([jobs[id].needs].flat(), [sdk]);
        const restore = jobs[id].steps.find(step => step.uses === './.github/actions/restore-sdk-verification');
        assert.equal(restore?.with?.artifact_id, '${{ needs.sdk-build.outputs.verification_id }}');
        assert.equal(restore?.with?.sha256, '${{ needs.sdk-build.outputs.verification_sha256 }}');
    }
    assert.equal(jobs['windows-runtime-tests'].needs, undefined);
    assert.deepEqual(jobs['sdk-pages'].strategy.matrix.group, ['operations', 'components', 'custom']);
    assert.equal(jobs['sdk-pages'].strategy['fail-fast'], false);
    const pageStep = jobs['sdk-pages'].steps.find(step => /page-editor-acceptance\.mjs/u.test(step.run || ''));
    assert.equal(pageStep.env.ACCEPTANCE_GROUP, '${{ matrix.group }}');
    for (const group of jobs['sdk-pages'].strategy.matrix.group) {
        const received = execFileSync('bash', ['-e', '-o', 'pipefail', '-c',
            `node() { printf '%s\\n' "$@"; }\n${pageStep.run}`], {
            cwd: ROOT, encoding: 'utf8', env: {...process.env, ACCEPTANCE_GROUP: group},
        }).trim().split('\n');
        assert.equal(received.at(-2), '--group');
        assert.equal(received.at(-1), group);
    }
    assert.equal(jobs['page-bfcache'].needs, undefined);
    assert.ok(executionSteps(jobs['page-bfcache']).some(step => step.run === 'python3 scripts/ci/regression.py history'));
    assert.doesNotMatch(fs.readFileSync(path.join(ROOT, 'scripts/ci/page-editor-acceptance.mjs'), 'utf8'), /page-bfcache-acceptance\.mjs/u);
    for (const id of required) {
        assert.equal(jobs[id].if, undefined, `${id} must preserve dependency success`);
        assert.ok(Number.isInteger(jobs[id]['timeout-minutes']) && jobs[id]['timeout-minutes'] > 0);
        assert.ok(jobs[id]['continue-on-error'] === undefined || jobs[id]['continue-on-error'] === false);
    }
});

test('Each PostgreSQL and Windows run gates Java with an independent case report', () => {
    const {jobs} = load('.github/workflows/quality-gate.yml');
    const platform = jobs['platform-tests'];
    assert.equal(platform.strategy['fail-fast'], false);
    assert.equal(platform['runs-on'], '${{ matrix.os }}');
    const execute = platform.steps.find(step => step.run?.includes('platform_tests.py'));
    assert.equal(execute.env.TARGET, '${{ matrix.target }}');
    assert.equal(execute.env.FORKS, '${{ matrix.forks }}');
    assert.equal(execute.if, undefined);
    const installer = platform.steps.find(step => step.run?.includes('installation-relocation.test.ps1'));
    assert.equal(installer.shell, 'pwsh');
    assert.ok(!installer['continue-on-error']);
    const selected = platform.strategy.matrix.include.map(matrix => {
        const windows = matrix.os.startsWith('windows-');
        assert.equal(vm.runInNewContext(installer.if, {matrix}), windows);
        const args = execFileSync('bash', ['-eu', '-c', [
            'python() { printf "%s\\n" python "$@"; }',
            'python3() { printf "%s\\n" python3 "$@"; }', execute.run,
        ].join('\n')], {encoding: 'utf8', env: {...process.env, RUNNER_OS: windows ? 'Windows' : 'Linux',
            TARGET: matrix.target, FORKS: String(matrix.forks)}}).trim().split('\n');
        return [matrix.group, ...args];
    });
    assert.deepEqual(selected, [
        ['pg17', 'python3', 'scripts/ci/platform_tests.py', '17', '--app-forks', '2'],
        ['pg18', 'python3', 'scripts/ci/platform_tests.py', '18', '--app-forks', '2'],
        ['windows', 'python', 'scripts/ci/platform_tests.py', 'windows', '--app-forks', '1'],
    ]);
    const java = jobs['java-tests'].steps;
    assert.ok(requiredIndex(java, step => step.run?.includes('regression_coverage.py verify')) >
        requiredIndex(java, step => step.uses?.startsWith('actions/download-artifact@') && step.with.pattern === 'cases-*'));
    for (const owner of ['java-app-tests', 'java-library-tests', 'platform-tests', 'release-artifacts', 'windows-runtime-tests', 'windows-compose-tests']) {
        const record = jobs[owner].steps.find(step => step.uses === './.github/actions/record-tests');
        assert.equal(record.if, undefined);
        assert.ok(!record['continue-on-error']);
        assert.ok(ancestors(jobs, 'java-tests').has(owner));
    }
});

test('app shard summaries reject missing and skipped-only reports, and warn without failing', (t) => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'app-shard-summary-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    const summary = path.join(dir, 'summary.md');
    const run = () => execFileSync(process.platform === 'win32' ? 'python' : 'python3',
        [path.join(ROOT, 'scripts/ci/summarize-surefire.py'), dir],
        { encoding: 'utf8', env: { ...process.env, GITHUB_STEP_SUMMARY: summary } });
    const report = (name, time, content = '', tests = 1) => fs.writeFileSync(path.join(dir, `TEST-${name}.xml`),
        `<testsuite name="${name}" tests="${tests}" errors="0" failures="0" skipped="${content === '<skipped/>' ? 1 : 0}" time="${time}">`
        + `<testcase name="verify">${content}</testcase></testsuite>`, 'utf8');
    assert.throws(run, /zero test cases/u);
    report('Skipped', 0, '<skipped/>');
    assert.throws(run, /zero test cases/u);
    for (const element of ['failure', 'error', 'flakyFailure', 'rerunError']) {
        report('Broken', 1, `<${element}/>`);
        assert.throws(run, new RegExp(`reported ${element}`));
    }
    report('Broken', 1, '', 2);
    assert.throws(run, /Unexpected tests/u);
    report('Broken', 'NaN');
    assert.throws(run, /Invalid suite time/u);
    fs.unlinkSync(path.join(dir, 'TEST-Broken.xml'));
    fs.writeFileSync(summary, '', 'utf8');
    for (let i = 0; i < 22; i++) report(`Suite${i}`, 100 + i);
    assert.equal(run().trim(), '::warning::Suite21 took 121.00s (over 120s)');
    const text = fs.readFileSync(summary, 'utf8');
    assert.match(text, /22 executed, 1 skipped/u);
    assert.equal((text.match(/<code>/gu) || []).length, 20);
    assert.ok(text.includes('Suite21') && text.indexOf('Suite21') < text.indexOf('Suite20'));
    assert.ok(!text.includes('<code>Suite1</code>'));
});

test('宿主和 SDK 验收使用交付运行时并准备 ProGuard 模块', () => {
    const javaSetup = steps => steps.find(step => step.uses?.startsWith('actions/setup-java@')).with;
    const jobs = load('.github/workflows/quality-gate.yml').jobs;
    const runtime = javaSetup(load('.github/actions/package-windows-installer/action.yml').runs.steps);
    const minimum = fs.readFileSync(path.join(ROOT, 'pom.xml'), 'utf8').match(/<java.version>(\d+)<\/java.version>/u)[1];
    assert.ok(Number(runtime['java-version']) >= Number(minimum));
    for (const job of ['java-app-tests', 'platform-tests', 'java-library-tests', 'sdk-build', 'sdk-consumers', 'sdk-services', 'sdk-pages',
        'release-artifacts', 'windows-runtime-tests', 'windows-compose-tests']) {
        assert.equal(javaSetup(jobs[job].steps)['java-version'], runtime['java-version'], job);
        assert.equal(javaSetup(jobs[job].steps)['check-latest'], true, job);
    }
    assert.equal(javaSetup(load('.github/actions/test-release-artifacts/action.yml').runs.steps)['java-version'], minimum);
    const production = javaSetup(load('.github/actions/build-release-java/action.yml').runs.steps);
    assert.equal(production['java-version'], runtime['java-version']);
    for (const setup of [production, javaSetup(jobs['sdk-build'].steps), javaSetup(jobs['release-artifacts'].steps)]) {
        assert.equal(setup['java-package'], 'jdk+jmods');
        assert.equal(setup['verify-signature'], true);
    }
    const container = fs.readFileSync(path.join(ROOT, 'Dockerfile'), 'utf8')
        .match(/^FROM eclipse-temurin:(\d+)-jre$/mu)[1];
    assert.equal(container, runtime['java-version']);
});

test('SDK 消费者矩阵执行对应入口，未知分组和工具失败阻断验收', () => {
    const step = load('.github/actions/verify-sdk-consumers/action.yml').runs.steps[0];
    const invoke = (scope, failure = '') => execFileSync('bash', ['-e', '-o', 'pipefail', '-c', `
        node() {
          case "$1" in
            scripts/ci/sdk-version.mjs) printf '{"version":"fixture"}';;
            -pe) cat >/dev/null; printf fixture;;
            *) printf '%s\\n' "$*"; if [ "$1" = "$FAIL_COMMAND" ]; then return 7; fi;;
          esac
        }
        ${step.run}
    `], { encoding: 'utf8', env: { ...process.env, CONSUMER_SCOPE: scope, FAIL_COMMAND: failure } });
    for (const scope of ['all', 'templates', 'incremental', 'build-tools']) {
        const commands = invoke(scope).trim().split('\n');
        assert.equal(commands.length, scope === 'all' ? 2 : 1);
        assert.equal(commands.some(command => command.startsWith('scripts/ci/sdk-consumer.mjs ')), scope !== 'build-tools');
        if (scope !== 'build-tools') assert.ok(commands.some(command => command.includes(`--scope ${scope} `)));
        assert.equal(commands.some(command => command.startsWith('scripts/ci/sdk-build-tools.mjs ')), ['all', 'build-tools'].includes(scope));
        assert.throws(() => invoke(scope, scope === 'build-tools' ? 'scripts/ci/sdk-build-tools.mjs' : 'scripts/ci/sdk-consumer.mjs'),
            error => error.status === 7);
    }
    assert.throws(() => invoke('unknown'), error => error.status === 1);
});

test('私有仓库消费者不恢复全局缓存，使用 Maven 和 Gradle 的作业仍保留各自依赖', () => {
    const action = load('.github/actions/setup-build-cache/action.yml');
    const gradle = action.runs.steps.find(step => step.uses?.startsWith('gradle/actions/'));
    assert.equal(action.inputs.gradle.default, 'true');
    assert.equal(vm.runInNewContext(gradle.if, { inputs: { gradle: 'false' } }), false);
    assert.equal(vm.runInNewContext(gradle.if, { inputs: { gradle: 'true' } }), true);
    assert.equal(action.inputs['read-only'].default, 'true');
    const mavenOnly = './.github/actions/restore-maven-cache';
    const restore = action.runs.steps.find(step => step.uses === mavenOnly);
    const [download] = load(mavenOnly + '/action.yml').runs.steps;
    assert.ok(download.uses.startsWith('actions/cache/restore@'));
    const save = action.runs.steps.find(step => step.uses?.startsWith('actions/cache@'));
    assert.deepEqual(download.with, save.with);
    for (const [ref_type, ref_name, pull_request, writable] of [
        ['branch', 'main', null, true],
        ['branch', '123/merge', {}, false],
        ['branch', 'main', {}, false],
        ['branch', 'perf/branch', null, false],
        ['tag', 'main', null, false],
    ]) {
        const github = {ref_type, ref_name, event: {pull_request, repository: {default_branch: 'main'}}};
        for (const value of ['false', 'true']) {
            const write = vm.runInNewContext(save.if, {github, inputs: {'read-only': value}});
            assert.equal(write, writable && value === 'false');
            const steps = {[save.id]: {outcome: write ? 'success' : 'skipped'}};
            assert.equal(vm.runInNewContext(restore.if, {steps}), !write);
            assert.equal(vm.runInNewContext(gradle.with['cache-read-only'].slice(3, -2), {steps}), !write);
        }
    }
    const { jobs } = load('.github/workflows/quality-gate.yml');
    const cache = job => jobs[job].steps.find(step => step.uses === './.github/actions/setup-build-cache');
    for (const id of Object.keys(jobs).filter(id => cache(id))) {
        const input = cache(id).with?.['read-only'] ?? action.inputs['read-only'].default;
        assert.equal(input, ['sdk-build', 'release-artifacts'].includes(id) ? 'false' : 'true');
    }
    const warm = load('.github/workflows/build-cache.yml').jobs['warm-dependencies'];
    assert.deepEqual(warm.strategy.matrix.os, [jobs['sdk-build']['runs-on'], jobs['release-artifacts']['runs-on']]);
    assert.equal(warm.steps.find(step => step.uses === './.github/actions/setup-build-cache').with['read-only'], 'false');
    for (const [os, job] of [['Linux', 'sdk-build'], ['Windows', 'release-artifacts']]) {
        const expr = gradle.env.GRADLE_BUILD_ACTION_CACHE_KEY_JOB.slice(3, -2);
        assert.equal(vm.runInNewContext(expr, {runner: {os}}), job);
    }
    assert.ok(/^[a-z-]+$/u.test(gradle.env.GRADLE_BUILD_ACTION_CACHE_KEY_JOB_INSTANCE));
    assert.equal(warm.steps.find(step => step.uses === './.github/actions/setup-chromium').with.warm, 'true');
    for (const id of ['sdk-consumers', 'sdk-services', 'sdk-pages']) {
        const depth = jobs[id].steps.find(step => step.uses?.startsWith('actions/checkout@')).with['fetch-depth'] ?? 1;
        assert.equal(depth, 1);
    }
    const checkCache = (id, matrix, expected) => {
        const actions = jobs[id].steps.filter(step => [mavenOnly, './.github/actions/setup-build-cache'].includes(step.uses)
            && (!step.if || vm.runInNewContext(step.if, {matrix})));
        assert.deepEqual(actions.map(step => step.uses), expected);
    };
    const both = ['./.github/actions/setup-build-cache'];
    checkCache('sdk-services', {}, []);
    checkCache('platform-tests', {}, [mavenOnly]);
    for (const scope of jobs['sdk-consumers'].strategy.matrix.scope) {
        checkCache('sdk-consumers', {scope}, scope === 'build-tools' ? both : []);
    }
    for (const matrix of jobs['java-app-tests'].strategy.matrix.include) {
        checkCache('java-app-tests', matrix, matrix.shard.startsWith('plugin-boot') ? [mavenOnly] : both);
    }
    for (const job of ['java-app-tests', 'java-library-tests', 'sdk-build', 'release-artifacts', 'windows-runtime-tests', 'windows-compose-tests']) {
        assert.notEqual(cache(job).with?.gradle, 'false');
    }
});

test('QG 覆盖 Compose、SDK 消费者和两种 PowerShell，并在构建后执行独立验收', () => {
    const { jobs, defaults } = load('.github/workflows/quality-gate.yml');
    assert.deepEqual(jobs['sdk-consumers'].strategy, {
        'fail-fast': false, matrix: { scope: ['templates', 'incremental', 'build-tools'] },
    });
    const consumers = jobs['sdk-consumers'].steps.find(step => step.uses === './.github/actions/verify-sdk-consumers');
    assert.equal(consumers.with.scope, '${{ matrix.scope }}');
    assert.equal(consumers.with.source_sha, '${{ github.sha }}');
    const consumerAction = load('.github/actions/verify-sdk-consumers/action.yml');
    assert.equal(consumerAction.inputs.scope.default, 'all');
    const runtimeStep = consumerAction.runs.steps.find(step => /sdk-runtime-consumer\.ps1/u.test(step.run || ''));
    for (const scope of ['all', 'templates', 'incremental', 'build-tools']) {
        assert.equal(vm.runInNewContext(runtimeStep.if, { inputs: { scope } }), ['all', 'templates'].includes(scope));
    }
    const artifacts = executionSteps(jobs['release-artifacts']);
    // PowerShell 编排测试负责执行此步骤并核对 Maven 实际收到的参数和退出码。
    const build = requiredIndex(artifacts, step => SURVEY_PROFILE.test(step.run));
    const boundaries = artifacts.findIndex(step => /parallel-release-checks\.mjs/u.test(step.run || ''));
    assert.equal(boundaries, build);
    assert.equal(artifacts[build].if, undefined);
    assert.equal(artifacts[build]['continue-on-error'], undefined);
    assert.equal(artifacts[build].shell ?? 'pwsh', 'pwsh');
    assert.equal(jobs['release-artifacts']['runs-on'], 'windows-latest');
    const windows = executionSteps(jobs['windows-runtime-tests']);
    assert.match(jobs['windows-runtime-tests']['runs-on'], /^windows-/u);
    for (const [job, group] of [['windows-runtime-tests', 'windows-node'], ['javascript-tests', 'test-js'],
        ['javascript-tests', 'worker'], ['i18n-check', 'test-i18n']]) {
        const target = jobs[job];
        assert.equal(target.if, undefined);
        assert.ok(!target['continue-on-error']);
        const step = target.steps.find(item => item.run?.trim().replace(/[ \t]+/gu, ' ')
            .replace(/^python3 /u, 'python ') === 'python scripts/ci/regression.py node ' + group);
        assert.ok(step, 'Missing standalone Node check for ' + group);
        assert.equal(step.if, undefined);
        assert.ok(!step['continue-on-error']);
        const shell = step.shell ?? target.defaults?.run?.shell ?? defaults?.run?.shell;
        if (shell) assert.match(shell, /^(?:pwsh|powershell|bash|cmd|sh)$/u);
    }
    for (const script of ['release-e2e/runtime', 'ci/test/workflow-orchestration']) {
        const step = windows.find(step => step.run?.includes(`scripts/${script}.test.ps1`));
        assert.equal(step.shell, 'pwsh');
        assert.equal(step.if, undefined);
        assert.equal(step['continue-on-error'], undefined);
    }
    assert.ok(windows.some(step =>
        step.run === 'python scripts/ci/regression.py dev pixivdownload-test-support'));
    assert.equal(artifacts[build].env.VERIFY_COMPOSE_TESTS, 'packaged');
    assert.equal(artifacts[build].env.REQUIRE_PRODUCTION_CREDENTIAL_KEY, 'false');
    const compose = jobs['windows-compose-tests'];
    assert.match(compose['runs-on'], /^windows-/u);
    const gradle = requiredIndex(compose.steps, step => step.run === './scripts/ci/verify-compose-tests.ps1');
    assert.ok(gradle < requiredIndex(compose.steps, step => step.uses === './.github/actions/record-tests'
        && step.with.group === 'windows-compose'));
    assert.equal(compose.steps[gradle].if, undefined);
    assert.ok(!compose.steps[gradle]['continue-on-error']);
    assert.deepEqual(artifacts[build].env.ADDITIONAL_TESTS.split(',').sort(),
        ['AcceptanceProcessTest', 'DeleteStagingManifestTest#rejectsWindowsJunctionParentDuringRecovery',
            'PluginReleaseScriptsTest#releaseArtifactCleanupHandlesSealedPermissions+releaseArtifactFailurePrintsDiagnosticTail',
            'StagedFileDeletionTest#rejectsWindowsJunctionBeforeStaging',
            'WorkDeletionFileRollbackTest#novelJunctionAbortsFilesAndSoftDelete']);
    const sources = executionSteps(jobs['sdk-build']);
    const stage = sources.findIndex(step => /altDeploymentRepository=sdk-staging/u.test(step.run || ''));
    const templates = consumerAction.runs.steps.find(step => /plugin-templates\/pom.xml/u.test(step.run || ''));
    const fixture = consumerAction.runs.steps.find(step => /node scripts\/ci\/sdk-build-tools\.mjs/u.test(step.run || '')
        && !step.run.includes('--sdk-zip'));
    for (const scope of ['all', 'templates', 'incremental', 'build-tools']) {
        for (const step of [templates, fixture]) {
            assert.equal(vm.runInNewContext(step.if, { inputs: { scope } }), ['all', 'build-tools'].includes(scope));
            assert.equal(step['continue-on-error'], undefined);
        }
    }
    const consumer = executionSteps(jobs['sdk-consumers']).find(step => /node scripts\/ci\/sdk-consumer\.mjs/u.test(step.run || ''));
    const contract = sources.findIndex(step => /sdk-contract\.mjs/u.test(step.run || ''));
    assert.ok(stage >= 0 && templates && consumer && contract > stage);
    assert.ok(ancestors(jobs, 'sdk-consumers').has('sdk-build'));
    assert.doesNotMatch(templates.run, /-D(?:skipTests|maven\.test\.skip)(?:=true)?(?:\s|$)/u);
    assert.match(templates.run, /verifyTypedServiceArtifacts\("plugin-templates\/typed-service-plugin", process.argv\[1\]\)/u);
    assert.match(templates.run, /node scripts\/ci\/sdk-remote.mjs/u);
    assert.ok(executionSteps(jobs['sdk-services']).some(step => /node scripts\/ci\/sdk-typed-services.mjs/u.test(step.run || '')));
    assert.doesNotMatch(templates.run, /-pl\s/u);
    assert.ok(sources.some(step => /node scripts\/ci\/sdk-release\.mjs/u.test(step.run || '')));
    const scripts = Object.values(jobs).flatMap(executionSteps)
        .filter(step => /check-powershell\.ps1/u.test(step.run || ''));
    assert.deepEqual(scripts.map(step => step.shell).sort(), ['powershell', 'pwsh']);
    const release = load('.github/actions/build-release-java/action.yml').runs.steps
        .find(step => step.uses === './.github/actions/verify-release-boundaries');
    assert.ok(release);
    assert.equal(release.with.require_production_credential_key, 'true');
});

test('SDK 发布串行消费本次完整 QG 验证的候选，恢复继续使用原始冻结附件', () => {
    const qg = load('.github/workflows/quality-gate.yml');
    const sdk = load('.github/workflows/publish-sdk.yml');
    const producer = qg.jobs['sdk-build'];
    const upload = producer.steps.find(step => step.id === 'sdk-candidate');
    assert.equal(qg.on.workflow_call.inputs.export_sdk_candidates.default, false);
    assert.equal(sdk.jobs['quality-gate'].with.export_sdk_candidates,
        "${{ needs.release-plan.outputs.mode == 'publish' }}");
    assert.match(upload.uses, /^actions\/upload-artifact@[a-f0-9]{40}$/u);
    assert.equal(upload.if.replace(/^\$\{\{\s*|\s*\}\}$/gu, ''), 'inputs.export_sdk_candidates == true');
    assert.equal(upload.with.path, 'target/sdk-publication-inputs/');
    assert.equal(upload.with['if-no-files-found'], 'error');
    assert.equal(producer.outputs.candidate_id, '${{ steps.sdk-candidate.outputs.artifact-id }}');
    assert.equal(qg.jobs['sdk-tests'].outputs.candidate_id, '${{ needs.sdk-build.outputs.candidate_id }}');
    for (const id of ['sdk-build', 'sdk-consumers', 'sdk-services', 'sdk-pages']) {
        assert.ok(ancestors(qg.jobs, 'sdk-tests').has(id), `SDK publication waits for ${id}`);
    }
    assert.equal(qg.on.workflow_call.outputs.sdk_candidate_id.value,
        '${{ jobs.sdk-tests.outputs.candidate_id }}');
    const steps = executionSteps(sdk.jobs.publish);
    const download = steps.find(step => step.uses?.startsWith('actions/download-artifact@'));
    assert.deepEqual(download.with, {
        'artifact-ids': '${{ inputs.sdk_candidate_id }}',
        path: 'target/sdk-publication-inputs', 'merge-multiple': true,
    });
    assert.equal(download.if, "${{ steps.state.outputs.reuse_release == 'false' }}");
    assert.ok(!steps.some(step => step.uses === './.github/actions/verify-sdk-consumers'));
    const freeze = requiredIndex(steps, step => /\bgh\s+release\s+create\b/u.test(step.run));
    assert.ok(steps.indexOf(download) < freeze);
    assert.match(steps[freeze].run, /--verify-directory target\/sdk-release --source-sha/u);
    assert.ok(requiredIndex(steps, step => /pixivdownload-plugin-signature package/u.test(step.run || '')) < freeze);
    const sign = steps.findIndex(step => step.env?.PLUGIN_SIGNING_PRIVATE_KEY_PEM_BASE64);
    const runtime = steps.findIndex(step => /sdk-runtime-consumer\.ps1/u.test(step.run || ''));
    assert.ok(sign > steps.indexOf(download) && runtime > sign && freeze > runtime);
    assert.equal(steps[sign].if, "${{ steps.state.outputs.reuse_release == 'false' }}");
    assert.ok(sdk.jobs.publish.needs.includes('quality-gate'));
    assert.equal(sdk.jobs.publish.environment, 'release');
});

test('应用资源构建与 SDK 宿主消费者显式取得内置 GitHub 读取令牌', () => {
    const workflows = ['quality-gate', 'publish-sdk', 'nightly', 'release'];
    let builds = 0;
    for (const workflow of workflows) {
        const doc = load(`.github/workflows/${workflow}.yml`);
        for (const step of Object.values(doc.jobs).flatMap(executionSteps)) {
            const command = step.run || '';
            const appBuild = command.split('\n').some(line => /\bmvn\b.*\b(?:compile|test|verify|install)\b/u.test(line)
                && !line.includes('surefire:test')
                && !/-f\s+plugin-templates\/pom\.xml\b/u.test(line)
                && (!line.includes('-pl') || /-pl\s+pixivdownload-(?:app|official-plugins)\b/u.test(line)));
            if (!appBuild && !/node scripts\/ci\/sdk-consumer\.mjs/u.test(command)) continue;
            assert.equal(step.env?.GITHUB_TOKEN, '${{ github.token }}', `${workflow}: ${step.name}`);
            builds++;
        }
    }
    assert.ok(builds > 0);
});

test('发行边界命令只执行已编译测试，拒绝旧报告、零测试、失败与跳过', () => {
    const command = fs.readFileSync(path.join(ROOT, 'scripts/ci/verify-release-boundaries.sh'), 'utf8');
    const packaged = load('.github/workflows/quality-gate.yml').jobs['release-artifacts'].steps;
    assert.ok(packaged.some(step => /parallel-release-checks\.mjs mvn\b.*\binstall\b/u.test(step.run || '')));
    const production = load('.github/actions/build-release-java/action.yml').runs.steps;
    const boundary = requiredIndex(production, item => item.uses === './.github/actions/verify-release-boundaries');
    assert.ok(production.slice(0, boundary).some(item => /\bmvn\b.*\binstall\b/u.test(item.run || '')),
        '直接 Surefire 验收前必须安装本次 reactor 依赖，不能依赖 runner 的旧本地缓存');
    const fixture = fs.mkdtempSync(path.join(os.tmpdir(), 'release-boundary-command-'));
    fs.mkdirSync(path.join(fixture, 'scripts/ci'), { recursive: true });
    for (const file of ['summarize-surefire.py', 'surefire_reports.py']) {
        fs.copyFileSync(path.join(ROOT, 'scripts/ci', file), path.join(fixture, 'scripts/ci', file));
    }
    const reports = path.join(fixture, 'pixivdownload-app/target/surefire-reports');
    const target = path.join(fixture, 'pixivdownload-plugin-gui-compose/target');
    const installer = path.join(target, 'windows-x64/pixivdownload-plugin-gui-compose-fixture-windows-x64.jar');
    const universal = path.join(target, 'pixivdownload-plugin-gui-compose-fixture.jar');
    const invoke = (mode, compose = false, extra = 'ExtraBoundaryTest#one+two') => execFileSync('bash', ['-e', '-o', 'pipefail', '-c', `
        : > calls.txt
        pwsh() {
          printf '%s\\n' "$*" >> calls.txt
          if [[ "$MODE" = packaged_and_compose_failed && "$*" = *verify-compose-tests.ps1* ]]; then
            # Make Gradle fail only after Maven starts.
            until [[ -e packaged.started ]]; do (( SECONDS < 5 )) || return 19; sleep 0.05; done
            return 11
          fi
          if [[ "$MODE" = compose_failure || "$MODE" = both_failed ]] && [[ "$*" = *verify-compose-tests.ps1* ]]; then return 11; fi
          if [[ "$MODE" = sdk_failure || "$MODE" = both_failed ]] && [[ "$*" = *verify-plugin-sdk.ps1* ]]; then return 13; fi
        }
        mvn() {
          echo mvn >> calls.txt
          printf '%s\\n' "$@" > arguments.txt
          if [ "$MODE" = packaged_and_compose_failed ]; then touch packaged.started; return 7; fi
          if [ "$MODE" = failure ]; then return 7; fi
          if [ "$MODE" = missing ]; then return 0; fi
          local tests failures errors skipped cases class
          local classes='DistributionPackagingBoundaryTest ExtraBoundaryTest'
          if [[ $VERIFY_COMPOSE_TESTS == true || $VERIFY_COMPOSE_TESTS == packaged ]]; then
            classes+=' HeadlessDependencyInstallationTest PluginCatalogAcquisitionServiceTest'
          fi
          for class in $classes; do
            tests=1 failures=0 errors=0 skipped=0
            cases='<testcase name="one"/>'
            if [ "$class" = ExtraBoundaryTest ] && [ "$MODE" != partial ]; then
              tests=2
              cases="$cases"'<testcase name="two(Path)"/>'
            fi
            if [ "$class" = HeadlessDependencyInstallationTest ]; then
              tests=2
              cases='<testcase name="installAndRestartWithPackagedCompose"/><testcase name="restartPredictionReusesTheCurrentInventoryDigest"/>'
            elif [ "$class" = PluginCatalogAcquisitionServiceTest ]; then
              cases='<testcase name="repairPackagedCompose(String)[1]"/>'
              if [ "$MODE" != partial_repair ]; then
                tests=2
                if [ "$MODE" = duplicate_repair ]; then cases+="$cases"
                else cases+='<testcase name="repairPackagedCompose(String)[2]"/>'; fi
              fi
            fi
            case "$MODE" in
              zero) tests=0; cases= ;;
              failed) failures=1 ;;
              errored) errors=1 ;;
              skipped) skipped=1; tests=1; cases='<testcase name="one"><skipped/></testcase>' ;;
              wrong) class=Other$class ;;
              duplicate) tests=2; cases='<testcase name="one"/><testcase name="one"/>' ;;
            esac
            echo "<testsuite name='example.$class' tests='$tests' failures='$failures' errors='$errors' skipped='$skipped' time='1'>$cases</testsuite>" > "pixivdownload-app/target/surefire-reports/TEST-example.$class.xml"
          done
        }
        ${command}
    `], {
        cwd: fixture, encoding: 'utf8', stdio: 'pipe',
        env: { ...process.env, MODE: mode, VERIFY_COMPOSE_TESTS: String(compose), REQUIRE_PRODUCTION_CREDENTIAL_KEY: 'true', ADDITIONAL_TESTS: extra },
    });
    try {
        invoke('success');
        const args = fs.readFileSync(path.join(fixture, 'arguments.txt'), 'utf8').trim().split(/\r?\n/u);
        assert.ok(args.includes('surefire:test'));
        assert.ok(!args.some(arg => arg.startsWith('-DforkCount=')));
        assert.ok(!args.includes('test') && !args.includes('verify'));
        assert.ok(args.includes('-Dtest=DistributionPackagingBoundaryTest,ExtraBoundaryTest#one+two'));
        assert.ok(args.includes('-Ddistribution.packaging.require-artifacts=true'));
        assert.ok(args.includes('-Ddistribution.packaging.require-production-credential-key=true'));
        assert.throws(() => invoke('missing'));
        assert.equal(fs.readdirSync(reports).length, 0, '旧的成功报告不能替代本次执行');
        for (const mode of ['zero', 'failed', 'errored', 'skipped', 'partial', 'duplicate', 'wrong']) assert.throws(() => invoke(mode));
        assert.throws(() => invoke('failure'), (error) => error.status === 7);
        for (const extra of ['BadTest,', 'BadTest#', 'X\nY']) {
            assert.throws(() => invoke('success', false, extra), error => error.status === 2);
        }
        assert.throws(() => invoke('success', true),
            error => error.status === 1 && /Expected one Compose installer artifact/u.test(error.stderr));
        fs.mkdirSync(path.dirname(installer), { recursive: true });
        fs.writeFileSync(installer, '');
        assert.throws(() => invoke('success', true),
            error => error.status === 1 && /Missing Compose artifact pair/u.test(error.stderr));
        fs.writeFileSync(universal, '');
        const duplicate = installer.replace('-fixture-', '-duplicate-');
        fs.writeFileSync(duplicate, '');
        assert.throws(() => invoke('success', true),
            error => error.status === 1 && /Expected one Compose installer artifact/u.test(error.stderr));
        fs.unlinkSync(duplicate);
        assert.throws(() => invoke('partial_repair', true),
            error => error.status === 1 && /Expected PluginCatalogAcquisitionServiceTest/u.test(error.stderr));
        assert.throws(() => invoke('duplicate_repair', true),
            error => error.status === 1 && /Duplicate test case.*PluginCatalogAcquisitionServiceTest.*repairPackagedCompose\(String\)\[1\]/u.test(error.stderr));
        invoke('success', true);
        const packaged = fs.readFileSync(path.join(fixture, 'arguments.txt'), 'utf8').trim().split(/\r?\n/u);
        assert.ok(packaged.includes('-Dtest=DistributionPackagingBoundaryTest,ExtraBoundaryTest#one+two,'
            + 'HeadlessDependencyInstallationTest#installAndRestartWithPackagedCompose+restartPredictionReusesTheCurrentInventoryDigest,'
            + 'PluginCatalogAcquisitionServiceTest#repairPackagedCompose'));
        for (const [key, file] of [['universal', universal], ['artifact', installer]]) {
            const flag = '-Dtest.compose.' + key + '=';
            assert.equal(path.normalize(packaged.find(arg => arg.startsWith(flag)).slice(flag.length)), file);
        }
        const calls = () => fs.readFileSync(path.join(fixture, 'calls.txt'), 'utf8').trim().split('\n');
        const prerequisites = ['-NoProfile -File scripts/ci/verify-compose-tests.ps1',
            '-NoProfile -File scripts/ci/verify-plugin-sdk.ps1'];
        const parallel = [...prerequisites, 'mvn'];
        assert.deepEqual(calls().sort(), parallel);
        assert.ok(calls().indexOf(prerequisites[1]) < calls().indexOf('mvn'));
        invoke('success', 'packaged');
        assert.deepEqual(calls(), [prerequisites[1], 'mvn']);
        const isolated = fs.readFileSync(path.join(fixture, 'arguments.txt'), 'utf8').trim().split(/\r?\n/u);
        assert.ok(!packaged.some(arg => arg.startsWith('-DforkCount=')));
        assert.deepEqual(isolated.filter(arg => arg.startsWith('-DforkCount=')), ['-DforkCount=2']);
        assert.deepEqual(isolated.filter(arg => !arg.startsWith('-DforkCount=')), packaged);
        assert.throws(() => invoke('sdk_failure', 'packaged'), error => error.status === 13);
        assert.deepEqual(calls(), [prerequisites[1]]);
        assert.throws(() => invoke('compose_failure', true), error => error.status === 11);
        assert.deepEqual(calls().sort(), parallel);
        assert.throws(() => invoke('failure', true), error => error.status === 7);
        assert.throws(() => invoke('packaged_and_compose_failed', true),
            error => error.status === 11 && /Compose=11 packaged=7/u.test(error.stderr));
        assert.deepEqual(calls().sort(), parallel);
        assert.throws(() => invoke('sdk_failure', true), error => error.status === 13);
        assert.deepEqual(calls().sort(), prerequisites);
        assert.throws(() => invoke('both_failed', true),
            error => error.status === 11 && /Compose=11 SDK=13/u.test(error.stderr));
        assert.deepEqual(calls().sort(), prerequisites);
    } finally {
        fs.rmSync(fixture, { recursive: true, force: true });
    }
});

test('发布链：所有凭据与写权限只在 release Environment 的门禁后使用', () => {
    const publish = load('.github/workflows/publish-plugins.yml');
    const publishAction = load('.github/actions/publish-official-plugins/action.yml');
    const javaAction = load('.github/actions/build-release-java/action.yml');
    const pluginInputs = load('.github/actions/stage-release-plugins/action.yml');
    const windowsAction = load('.github/actions/package-windows-installer/action.yml');
    const updateSigningAction = load('.github/actions/sign-update-manifest/action.yml');
    assert.equal(publish.jobs['quality-gate'].uses, './.github/workflows/source-gate.yml');
    assert.equal(publish.jobs.publish.environment, 'release');
    assert.deepEqual(publish.jobs.publish.needs, 'quality-gate');
    assert.equal(publish.on.workflow_call.inputs.publish_in_caller.required, true);
    assert.equal(publishAction.runs.using, 'composite');
    assert.equal(publishAction.inputs.plugin_signing_private_key_pem_base64.required, true);
    assert.equal(publishAction.inputs.cross_repo_release_token.required, true);
    assert.equal(publishAction.inputs.nightly_build_version.default, '');
    assert.equal(publishAction.outputs.manifest_commit.value,
        '${{ steps.commit-manifest.outputs.manifest_commit }}');
    const manifestCommit = publishAction.runs.steps.find((step) => step.id === 'commit-manifest');
    assert.ok(manifestCommit);
    assert.match(manifestCommit.run, /\$nightlyTag = "\$pluginId-nightly"/);
    assert.match(manifestCommit.run, /git tag -f \$nightlyTag HEAD/);
    assert.match(manifestCommit.run,
        /\+refs\/tags\/\$\{nightlyTag\}:refs\/tags\/\$\{nightlyTag\}/);
    assert.match(manifestCommit.run, /git push --atomic origin @nightlyTagRefspecs/);
    assert.equal(publishAction.inputs.plugins_repo_token, undefined);
    assert.deepEqual(secretNames(publishAction), []);
    for (const action of [javaAction, windowsAction, updateSigningAction]) {
        assert.equal(action.runs.using, 'composite');
        assert.deepEqual(secretNames(action), []);
    }
    const signingSteps = updateSigningAction.runs.steps;
    const checkout = requiredIndex(signingSteps, step => step.uses?.startsWith('actions/checkout@')
        && step.with?.ref === '${{ inputs.trusted_base_sha }}');
    const toolBuild = requiredIndex(signingSteps, step => /\bmvn\b.*\bpixivdownload-plugin-signature\b.*\bpackage\b/u.test(step.run));
    const signIndex = requiredIndex(signingSteps, step => step.env?.UPDATE_SIGNING_PRIVATE_KEY_PEM_BASE64);
    assert.ok(checkout < toolBuild && toolBuild < signIndex);
    const directPublish = publish.jobs.publish.steps
        .find((step) => step.uses === './.github/actions/publish-official-plugins');
    assert.equal(directPublish.if, "inputs.publish_in_caller != true && github.event_name != 'schedule'");
    assert.equal(publish.jobs.publish.steps.find((step) => step.name === 'Complete delegated publication gate')?.if,
        'inputs.publish_in_caller == true');

    const release = load('.github/workflows/release.yml');
    const nightly = load('.github/workflows/nightly.yml');
    assert.deepEqual(publish.permissions, { contents: 'read' });
    assert.deepEqual(release.permissions, { contents: 'read' });
    assert.deepEqual(nightly.permissions, { contents: 'read' });
    const sharedProvider = load(POLICY.gateEpoch >= 8
        ? '.github/workflows/quality-gate.yml' : '.github/workflows/shared-snippets-check.yml');
    assert.deepEqual(sharedProvider.permissions, { contents: 'read' });
    assert.equal(release.jobs['publish-plugins'].uses, './.github/workflows/source-gate.yml');
    assert.equal(nightly.jobs['publish-plugins'].uses, './.github/workflows/source-gate.yml');
    assert.equal(release.jobs['publish-plugins'].with.export_release_candidates, true);
    assert.equal(nightly.jobs['publish-plugins'].with.export_release_candidates, true);
    for (const [doc, ids] of [[release, ['publish-plugin-artifacts', 'build-jar', 'build-windows-installer',
        'release', 'create-draft-release']],
        [nightly, ['publish-plugin-artifacts', 'build-jar', 'build-windows-installer', 'release-nightly']]]) {
        for (const id of ids) assert.equal(doc.jobs[id].environment, 'release');
    }

    for (const doc of [publish, release, nightly]) {
        for (const [id, job] of Object.entries(doc.jobs)) {
            if (secretNames(job).length || job.permissions?.contents === 'write') {
                assert.equal(job.environment, 'release', `${id} must isolate credentials and write permission`);
            }
        }
    }
    const writeJobs = (doc) => Object.entries(doc.jobs)
        .filter(([, job]) => job.permissions?.contents === 'write')
        .map(([id]) => id);
    assert.deepEqual(writeJobs(publish), []);
    assert.deepEqual(writeJobs(release), ['release', 'create-draft-release']);
    assert.deepEqual(writeJobs(nightly), ['release-nightly']);

    assert.deepEqual(secretNames(publish.jobs.publish).sort(), [
        'CROSS_REPO_RELEASE_TOKEN', 'PLUGIN_SIGNING_PRIVATE_KEY_PEM_BASE64',
    ]);
    for (const doc of [release, nightly]) {
        const job = doc.jobs['publish-plugin-artifacts'];
        assert.ok((Array.isArray(job.needs) ? job.needs : [job.needs]).includes('publish-plugins'));
        assert.deepEqual(secretNames(job).sort(), [
            'CROSS_REPO_RELEASE_TOKEN', 'PLUGIN_SIGNING_PRIVATE_KEY_PEM_BASE64',
        ]);
        assert.equal(job.steps.find((step) => step.uses === './.github/actions/publish-official-plugins')
            ?.name, 'Publish official plugins');
    }
    assert.deepEqual(release.jobs['build-jar'].needs, ['validate-release-tag', 'publish-plugins']);
    assert.deepEqual(nightly.jobs['build-jar'].needs, ['resolve-version', 'publish-plugins']);
    assert.ok(release.jobs.release.needs.includes('publish-plugin-artifacts'));
    assert.ok(nightly.jobs['release-nightly'].needs.includes('publish-plugin-artifacts'));
    for (const doc of [release, nightly]) {
        for (const [id, job] of Object.entries(doc.jobs)) {
            assert.equal(secretNames(job).includes('PIXIVDOWNLOAD_PLUGIN_CREDENTIAL_MASTER_KEY_BASE64'),
                id === 'build-jar');
        }
    }
    assert.deepEqual(secretNames(release.jobs.release), ['UPDATE_SIGNING_PRIVATE_KEY_PEM_BASE64']);
    assert.deepEqual(secretNames(nightly.jobs['release-nightly']), ['UPDATE_SIGNING_PRIVATE_KEY_PEM_BASE64']);

    const releasePluginPublication = release.jobs['publish-plugin-artifacts'].steps
        .find((step) => step.uses === './.github/actions/publish-official-plugins');
    const nightlyPluginPublication = nightly.jobs['publish-plugin-artifacts'].steps
        .find((step) => step.uses === './.github/actions/publish-official-plugins');
    assert.equal(releasePluginPublication.with.nightly_build_version, undefined);
    assert.equal(nightlyPluginPublication.with.nightly_build_version,
        '${{ needs.resolve-version.outputs.version }}');
    assert.equal(nightly.jobs['publish-plugin-artifacts'].outputs.manifest_commit,
        '${{ steps.publish.outputs.manifest_commit }}');
    const releaseJava = release.jobs['build-jar'].steps
        .find((step) => step.uses === './.github/actions/build-release-java');
    const nightlyJava = nightly.jobs['build-jar'].steps
        .find((step) => step.uses === './.github/actions/build-release-java');
    assert.equal(releaseJava.with.release_version, '${{ needs.validate-release-tag.outputs.version }}');
    assert.equal(releaseJava.with.build_channel, 'release');
    assert.equal(nightlyJava.with.build_channel, 'nightly');
    const build = load('.github/actions/build-release-java/action.yml').runs.steps
        .find(step => step.env?.BUILD_CHANNEL);
    assert.equal(build.env.BUILD_CHANNEL, '${{ inputs.build_channel }}');
    for (const caller of [releaseJava, nightlyJava]) {
        const args = execFileSync('bash', ['-e', '-o', 'pipefail', '-c',
            `mvn() { printf '%s\\n' "$@"; }\n${build.run}`], {
            cwd: ROOT, encoding: 'utf8',
            env: { ...process.env, RELEASE_VERSION: '2.3.4-fixture', BUILD_CHANNEL: caller.with.build_channel,
                PLUGIN_CREDENTIAL_FILTER: 'fixture-filter.properties' },
        }).trim().split(/\r?\n/);
        assert.ok(args.includes(`-Dapp.build.channel=${caller.with.build_channel}`));
    }
    assert.equal(releaseJava.with.distribution_version, '${{ github.ref_name }}');
    assert.equal(releaseJava.with.plugin_manifest_commit, undefined);
    assert.equal(nightlyJava.with.release_version, '${{ needs.resolve-version.outputs.version }}');
    assert.equal(nightlyJava.with.distribution_version, '${{ needs.resolve-version.outputs.version }}');
    assert.equal(nightly.jobs['publish-plugin-artifacts'].steps
        .find(step => step.uses === './.github/actions/stage-release-plugins').with.plugin_manifest_commit,
        '${{ steps.publish.outputs.manifest_commit }}');
    assert.match(pluginInputs.runs.steps
        .find((step) => step.name === 'Stage official plugin inputs from signed catalog').run,
        /PLUGIN_MANIFEST_COMMIT\/\$env:MANIFEST_NAME/);
    for (const doc of [release, nightly]) {
        assert.ok(doc.jobs['build-windows-installer'].steps
            .some((step) => step.uses === './.github/actions/package-windows-installer'));
        const steps = doc.jobs[doc === release ? 'release' : 'release-nightly'].steps;
        const generate = requiredIndex(steps, step => />\s*artifacts\/update\.json(?:\s|$)/u.test(step.run));
        const signing = requiredIndex(steps, step => step.uses === './.github/actions/sign-update-manifest');
        assert.ok(generate < signing);
        const sign = steps[signing];
        assert.equal(sign.with.trusted_base_sha, doc === release
            ? '${{ needs.sdk-release-plan.outputs.trusted_base_sha }}'
            : '${{ needs.resolve-version.outputs.trusted_base_sha }}');
        assert.equal(sign.with.update_signing_private_key_pem_base64,
            '${{ secrets.UPDATE_SIGNING_PRIVATE_KEY_PEM_BASE64 }}');
    }
});

test('SDK 发布链仅由发行流程或手动请求进入同 SHA 门禁和不可变发布', () => {
    const sdk = load('.github/workflows/publish-sdk.yml');
    assert.equal(sdk.name, 'Publish plugin SDK');
    assert.deepEqual(triggers(sdk), ['push', 'workflow_call', 'workflow_dispatch']);
    assert.deepEqual(sdk.permissions, { contents: 'read' });
    assert.deepEqual(sdk.on.push.branches, ['master']);
    assert.equal(sdk.on.workflow_call.inputs.publish_requested.required, true);
    assert.equal(sdk.on.workflow_call.inputs.publish_requested.type, 'boolean');
    assert.equal(sdk.jobs['release-plan'].if,
        "inputs.publish_requested == true || github.event_name == 'workflow_dispatch'");
    const release = load('.github/workflows/release.yml');
    assert.equal(release.jobs['publish-plugins'].uses, './.github/workflows/source-gate.yml');
    assert.ok(release.jobs['publish-sdk'].needs.includes('publish-plugins'));
    const publish = release.jobs['publish-sdk'].steps.find(step => step.uses === './.github/actions/publish-sdk');
    assert.equal(publish.if, "needs.sdk-release-plan.outputs.publish == 'true'");
    assert.equal(publish.with.sdk_candidate_id, '${{ needs.publish-plugins.outputs.sdk_candidate_id }}');
    assert.equal(release.jobs['publish-sdk'].environment, 'release');
    assert.equal(release.jobs['publish-plugin-artifacts'].steps
        .find(step => step.uses === './.github/actions/publish-official-plugins').with.publish_args, undefined);
    assert.deepEqual(sdk.on.workflow_dispatch.inputs.mode.options, ['publish', 'recover-release']);
    assert.equal(sdk.jobs['quality-gate'].uses, './.github/workflows/source-gate.yml');
    assert.equal(sdk.jobs['quality-gate'].with.trusted_base_sha,
        '${{ needs.release-plan.outputs.trusted_base_sha }}');
    assert.deepEqual(sdk.jobs.publish.needs, ['release-plan', 'quality-gate']);
    assert.equal(sdk.jobs.publish.environment, 'release');
    assert.equal(sdk.jobs.publish.steps.find(step => step.uses?.startsWith('actions/checkout@')).with.ref,
        '${{ github.sha }}');
    assert.deepEqual(secretNames(sdk.jobs.publish).sort(), [
        'CENTRAL_PASSWORD', 'CENTRAL_USERNAME', 'CROSS_REPO_RELEASE_TOKEN',
        'MAVEN_GPG_PASSPHRASE', 'MAVEN_GPG_PRIVATE_KEY', 'PLUGIN_SIGNING_PRIVATE_KEY_PEM_BASE64',
    ]);
    const sdkSteps = executionSteps(sdk.jobs.publish);
    const serialized = JSON.stringify([sdk.jobs.publish, sdkSteps]);
    assert.doesNotMatch(serialized, /continue-on-error|always\(\)|failure\(\)|cancelled\(\)/u);
    const state = sdkSteps.find(step => step.id === 'state');
    const central = sdkSteps.find(step => /\bmvnw\b.*\bdeploy\b/su.test(step.run));
    const remote = sdkSteps.find(step => step.run?.includes('gh release download') && step.run.includes('sdk-consumer.mjs'));
    assert.match(state.run, /central_count.*tag_exists.*reuse_release/su);
    const freeze = requiredIndex(sdkSteps, step => /\bgh\s+release\s+create\b/u.test(step.run));
    assert.ok(freeze < sdkSteps.indexOf(central));
    assert.match(sdkSteps[freeze].run, /--draft/u);
    assert.doesNotMatch(serialized, /--clobber/u);
    const restore = sdkSteps.find(step => /steps\.state\.outputs\.reuse_release\s*==\s*'true'/u.test(step.if)
        && step.run?.includes('gh release download'));
    assert.match(restore.run, /gpg --batch --verify/u);
    assert.match(restore.run, /--verify-directory/u);
    assert.equal(central.if, "${{ steps.state.outputs.publish_central == 'true' }}");
    assert.match(remote.run, /gh release download/u);
    assert.match(remote.run, /sdk-consumer\.mjs/u);
    assert.doesNotMatch(serialized, /PixivDownloader-Plugin-SDK-Javadocs/u);
    assert.deepEqual(POLICY.workflows['.github/workflows/publish-sdk.yml'], {
        workflowName: 'Publish plugin SDK',
        requiredJobs: ['release-plan', 'quality-gate', 'publish'],
        requiredTriggers: ['push', 'workflow_dispatch'],
    });
});

test('发行构建与插件发布并行，分发产物依赖完整且全部 E2E 成功后才能发布', () => {
    for (const file of ['release', 'nightly']) {
        const { jobs } = load(`.github/workflows/${file}.yml`);
        const parallelJobs = [['build-jar', 'publish-plugin-artifacts'],
            ['package-java', 'build-windows-installer'], ['release-artifact-e2e', 'windows-installer-e2e']];
        if (file === 'release') parallelJobs.push(['publish-sdk', 'build-jar'], ['publish-sdk', 'publish-plugin-artifacts']);
        for (const [a, b] of parallelJobs) {
            assert.equal(ancestors(jobs, a).has(b), false);
            assert.equal(ancestors(jobs, b).has(a), false);
        }
        const sharedArtifacts = ['app-shell-jar', 'plugin-inputs', 'release-signature-tool',
            'java-distributions', 'windows-installer'];
        for (const artifact of sharedArtifacts) {
            const producers = Object.keys(jobs).filter(id => executionSteps(jobs[id]).some(step =>
                step.uses?.startsWith('actions/upload-artifact@') && step.with?.name === artifact));
            assert.equal(producers.length, 1, `one producer of ${artifact}`);
            for (const id of Object.keys(jobs)) {
                if (executionSteps(jobs[id]).some(step => step.uses?.startsWith('actions/download-artifact@')
                    && step.with?.name === artifact
                    && (!step.if?.includes('inputs.distribution') || jobs[id].strategy.matrix.include.some(
                        row => step.if.includes(`'${row.distribution}'`))))) {
                    assert.ok(ancestors(jobs, id).has(producers[0]), `${id} waits for ${artifact}`);
                }
            }
        }
        const e2e = jobs['release-artifact-e2e'];
        assert.deepEqual([...e2e.strategy.matrix.include, ...jobs['windows-installer-e2e'].strategy.matrix.include].map(({distribution, scenario_group}) =>
            `${distribution}/${scenario_group}`).sort(), [
            'full-offline/all', 'java-standard/all', 'windows-installer/failures',
            'windows-installer/recovery', 'windows-installer/startup'
        ]);
        assert.equal(e2e.strategy['fail-fast'], false);
        const native = jobs['native-archives'];
        // 各平台从同一份产物并行打包，不等待 Java 分发包和 Windows 安装器。
        assert.deepEqual(['build-jar', 'publish-plugin-artifacts', 'package-java', 'build-windows-installer']
            .filter(id => ancestors(jobs, 'native-archives').has(id)), ['build-jar', 'publish-plugin-artifacts']);
        assert.equal(native.environment, undefined);
        assert.equal(native.strategy['fail-fast'], false);
        assert.deepEqual(native.strategy.matrix.runner,
            ['ubuntu-24.04', 'ubuntu-24.04-arm', 'macos-15-intel', 'macos-15']);
        assert.ok(native.steps.some(step => step.uses === './.github/actions/package-native-archive'));
        const nativeE2e = jobs['native-archive-e2e'];
        assertPlatformAcceptance(nativeE2e, ['linux-x64', 'linux-arm64', 'macos-x64', 'macos-arm64']);
        assert.ok(ancestors(jobs, 'native-archive-e2e').has('native-archives'));
        assert.equal(nativeE2e.environment, undefined);
        const acceptance = e2e.steps.find(step => step.uses === './.github/actions/test-release-artifacts');
        assert.equal(acceptance.with.distribution, '${{ matrix.distribution }}');
        assert.equal(acceptance.with.scenario_group, '${{ matrix.scenario_group }}');
        const publication = file === 'nightly' ? 'release-nightly' : 'release';
        const required = ancestors(jobs, publication);
        const nativeDownload = jobs[publication].steps.find(step => step.with?.pattern === 'native-archive-*');
        assert.equal(nativeDownload.with['merge-multiple'], true);
        assert.match(jobs[publication].steps.find(step => step.uses?.startsWith('softprops/action-gh-release@')).with.files,
            /artifacts\/native-archives\/\*\.tar\.gz/u);
        for (const id of ['publish-plugins', 'publish-plugin-artifacts', 'build-jar', 'package-java',
            'build-windows-installer', 'release-artifact-e2e', 'windows-installer-e2e', 'native-archives',
            'native-archive-e2e', ...(file === 'release' ? ['publish-sdk'] : [])]) {
            assert.ok(required.has(id));
            assert.ok(jobs[id]['continue-on-error'] === undefined || jobs[id]['continue-on-error'] === false);
            assert.doesNotMatch(jobs[id].if || '', /always\(|failure\(|cancelled\(/u);
        }
        assert.ok(ancestors(jobs, 'build-jar').has('publish-plugins'));
        if (file === 'release') assert.ok(ancestors(jobs, 'publish-sdk').has('publish-plugins'));
        assert.equal(ancestors(jobs, 'release-artifact-e2e').has('build-windows-installer'), false);
        assert.equal(ancestors(jobs, 'windows-installer-e2e').has('package-java'), false);
        assert.equal(jobs['windows-installer-e2e'].strategy['fail-fast'], false);
        assert.deepEqual(Object.entries(jobs).filter(([id, job]) =>
            id !== 'draft-quality-gate' && job.uses?.endsWith('/source-gate.yml')).map(([id]) => id), ['publish-plugins']);
        for (const id of ['build-jar', 'publish-plugin-artifacts']) {
            const consume = jobs[id].steps.find(step => step.with?.release_candidate_id);
            assert.equal(consume.with.release_candidate_id, '${{ needs.publish-plugins.outputs.release_candidate_id }}');
        }
    }
    const nativeSteps = load('.github/actions/package-native-archive/action.yml').runs.steps;
    for (const artifact of ['app-shell-jar', 'plugin-inputs', 'release-signature-tool']) {
        assert.ok(nativeSteps.some(step => step.uses?.startsWith('actions/download-artifact@') && step.with.name === artifact));
    }
    const packaging = nativeSteps.find(step => step.run?.includes('package-native-archive.ps1')).run;
    assert.match(packaging, /-PrebuiltPluginsDir artifacts\/plugin-inputs/u);
    assert.match(packaging, /-SignatureToolJar \$signatureTools\[0\]\.FullName/u);
    const stage = load('.github/actions/stage-release-plugins/action.yml').runs.steps.find(step => step.run?.includes('InstallerPlatforms')).run;
    for (const platform of ['windows-x64', 'linux-x64', 'linux-arm64', 'macos-x64', 'macos-arm64']) assert.ok(stage.includes(platform));
    const acceptanceSteps = load('.github/actions/test-release-artifacts/action.yml').runs.steps;
    assert.ok(acceptanceSteps.some(step => step.with?.name === 'native-archive-${{ inputs.distribution }}'));
    const evidence = acceptanceSteps.find(step => step.uses?.startsWith('actions/upload-artifact@'));
    assert.equal(evidence.if, 'always()');
    assert.equal(evidence.with.name, 'release-e2e-evidence-${{ inputs.distribution }}-${{ inputs.scenario_group }}');
    assert.equal(evidence.with['if-no-files-found'], 'error');
});

test('系统平台验收：一次构建的产物在三个系统并行打包并分组启动', () => {
    const workflow = load('.github/workflows/system-platforms.yml');
    assert.deepEqual(workflow.permissions, { contents: 'read' });
    const { build, package: packaging, e2e } = workflow.jobs;
    assert.ok(build.steps.some(step => /\bmvn\b.*\binstall\b/su.test(step.run || '')));
    assert.equal(packaging.needs, 'build');
    assert.equal(e2e.needs, 'package');
    const platforms = ['windows-installer', 'linux-x64', 'linux-arm64', 'macos-x64', 'macos-arm64'];
    assert.deepEqual(packaging.strategy.matrix.include.map(item => item.distribution), platforms);
    assertPlatformAcceptance(e2e, platforms);
    for (const job of [packaging, e2e]) {
        assert.equal(job.strategy['fail-fast'], false);
        assert.ok(job.steps.every(step => !/\bmvnw?\b|gradlew/u.test(step.run || '')), '打包与验收只消费已有产物');
    }
});

test('每日清单刷新经过完整门禁并与插件发布共用互斥队列', () => {
    const workflow = load('.github/workflows/publish-plugins.yml');
    assert.deepEqual(workflow.on.schedule, [{cron: '33 18 * * *'}]);
    const job = workflow.jobs.publish;
    assert.equal(job.needs, 'quality-gate');
    assert.equal(job.environment, 'release');
    assert.equal(job.concurrency.group, 'official-plugin-publication');
    const steps = job.steps.filter(step => step.if === "github.event_name == 'schedule'");
    const checkout = steps.find(step => step.with?.path === 'plugins-repo');
    assert.equal(checkout.with.ref, 'master');
    assert.equal(checkout.with.repository, 'Sywyar/PixivDownloader-plugins');
    const refresh = steps.find(step => step.run?.includes('./scripts/refresh-market-manifests.ps1'));
    assert.ok(refresh);
    assert.match(refresh.run, /finally/);
    assert.equal(steps.find(step => step.uses === './.github/actions/restore-release-candidates').with.candidate_id,
        '${{ needs.quality-gate.outputs.release_candidate_id }}');
    const commit = steps.find(step => step['working-directory'] === 'plugins-repo');
    assert.match(commit.run, /git add -- manifest.json manifest.json.sig nightly-manifest.json nightly-manifest.json.sig/);
    assert.doesNotMatch(steps.map(step => step.run ?? step.uses ?? '').join('\n'), /publish-official-plugins|git tag|gh release|--force/);
});

test('共享发布写入串行排队，固定目录来源并在写入前拒绝迟到 Nightly', () => {
    const release = load('.github/workflows/release.yml');
    const nightly = load('.github/workflows/nightly.yml');
    const plugins = load('.github/workflows/publish-plugins.yml');
    const sdk = load('.github/workflows/publish-sdk.yml');
    const publishers = [release.jobs['publish-plugin-artifacts'], nightly.jobs['publish-plugin-artifacts'], plugins.jobs.publish];
    for (const job of publishers) {
        assert.deepEqual(job.concurrency, { group: 'official-plugin-publication', 'cancel-in-progress': false, queue: 'max' });
    }
    for (const job of [release.jobs['publish-sdk'], sdk.jobs.publish]) {
        assert.match(job.concurrency.group, /^sdk-publication-/u);
        assert.equal(job.concurrency['cancel-in-progress'], false);
        assert.equal(job.concurrency.queue, 'max');
    }
    for (const doc of [release, nightly]) {
        const steps = doc.jobs['publish-plugin-artifacts'].steps;
        const stage = steps.find(step => step.uses === './.github/actions/stage-release-plugins');
        assert.equal(stage.with.plugin_manifest_commit, '${{ steps.publish.outputs.manifest_commit }}');
    }
    const pluginSteps = load('.github/actions/publish-official-plugins/action.yml').runs.steps;
    const guard = pluginSteps.findIndex(step => step.run?.includes('assert-nightly-publication.mjs plugins'));
    assert.ok(guard > requiredIndex(pluginSteps, step => step.uses?.startsWith('actions/checkout@')));
    assert.ok(guard < pluginSteps.findIndex(step => step.run?.includes('publish-plugin-releases.ps1')));
    const publication = nightly.jobs['release-nightly'];
    assert.deepEqual(publication.concurrency, { group: 'nightly-release-publication', 'cancel-in-progress': false, queue: 'max' });
    const steps = publication.steps;
    assert.ok(triggers(nightly).includes('workflow_dispatch'));
    for (const step of steps) assert.doesNotMatch(step.if ?? '', /\balways\s*\(/u);
    const guardIndex = requiredIndex(steps, step => step.run?.includes('assert-nightly-publication.mjs release'));
    const cleanup = requiredIndex(steps, step => step.run?.includes('gh release delete-asset'));
    const releaseIndex = requiredIndex(steps, step => step.uses?.startsWith('softprops/action-gh-release@'));
    const advance = requiredIndex(steps, step => step.run?.includes('git tag -f nightly'));
    assert.ok(guardIndex < cleanup && cleanup < releaseIndex && releaseIndex < advance);
    assert.equal(advance, steps.length - 1);
    assert.equal(steps[advance].if, '${{ success() }}');
    assert.match(steps[advance].run, /git tag -f nightly "\$GITHUB_SHA"[\s\S]*git push -f origin refs\/tags\/nightly/u);
    assert.doesNotMatch(steps[advance].run, /\|\|\s*true/u);
    const upload = steps[releaseIndex].with;
    assert.equal(upload.tag_name, 'nightly');
    assert.equal(upload.fail_on_unmatched_files, true);
    assert.equal(upload.preserve_order, true);
    const files = upload.files.trim().split(/\s+/u);
    const manifest = files.indexOf('artifacts/update.json');
    assert.ok(manifest >= 0 && manifest < files.indexOf('artifacts/update.json.sig'));
    for (const asset of ['artifacts/*-setup.exe', 'artifacts/java-distributions/*-java.zip',
        'artifacts/java-distributions/*-full-offline.zip']) {
        assert.ok(files.slice(0, manifest).includes(asset), asset);
    }
});

test('PR 使用真实已发布 SDK 严格校验，Nightly 保留独立构建合同', () => {
    const qualityGate = load('.github/workflows/quality-gate.yml');
    const sdk = load('.github/workflows/publish-sdk.yml');
    const plugins = load('.github/workflows/publish-plugins.yml');
    const nightly = load('.github/workflows/nightly.yml');
    const release = load('.github/workflows/release.yml');
    const sdkSteps = qualityGate.jobs['sdk-build'].steps;
    const predecessor = sdkSteps.find(step => step.run?.includes('resolve-trusted-base.mjs'));
    const published = sdkSteps.find(step => step.run?.includes('sdk-published-base.mjs'));
    const contract = sdkSteps.find(step => step.run?.includes('sdk-contract.mjs'));
    const pluginVersions = sdkSteps.find(step => step.run?.includes('verify-plugin-versions.ps1'));

    assert.equal(qualityGate.on.workflow_call.inputs.sdk_publication_mode.default, 'none');
    const evaluate = (expression, context) => vm.runInNewContext(
        expression.replace(/^\$\{\{\s*|\s*\}\}$/gu, ''), context);
    for (const [event, requested, expected, ref = 'master', plugins = false] of [
        ['pull_request', undefined, 'latest', 'merge', true], ['pull_request', 'none', 'latest', 'merge', true],
        ['schedule', undefined, 'none'], ['workflow_dispatch', undefined, 'none'],
        ['workflow_dispatch', undefined, 'latest', 'feature', true], ['workflow_dispatch', 'current', 'current', 'feature'],
        ['push', 'current', 'current'], ['push', 'latest', 'latest']
    ]) {
        const github = {event_name: event, ref_type: 'branch', ref_name: ref, event: {repository: {default_branch: 'master'}}};
        const env = { SDK_PUBLICATION_MODE: evaluate(qualityGate.jobs['sdk-build'].env.SDK_PUBLICATION_MODE,
            { github, inputs: { sdk_publication_mode: requested } }) };
        assert.equal(env.SDK_PUBLICATION_MODE, expected);
        assert.equal(evaluate(published.if, { env }), expected !== 'none');
        assert.equal(evaluate(contract.env.SDK_RELEASE_IDENTITY_REQUIRED, { env }), expected !== 'none');
        assert.equal(evaluate(pluginVersions.if, { github, env }), plugins);
    }
    assert.match(pluginVersions.run, /verify-plugin-versions\.ps1 -BaseRef "\$SDK_BASE_SHA"/u);
    assert.ok(sdkSteps.indexOf(pluginVersions) < sdkSteps.indexOf(published));
    assert.equal(predecessor.env.SDK_PUBLICATION_MODE, undefined);
    assert.equal(published.env.SDK_PUBLICATION_MODE, undefined);
    assert.equal(published.env.GH_TOKEN, '${{ github.token }}');
    assert.equal(contract.env.GH_TOKEN, '${{ github.token }}');
    assert.deepEqual(Object.keys(load('.github/workflows/pr-quality-gate.yml').jobs['quality-gate']).sort(),
        ['if', 'uses']);
    assert.match(predecessor.run, /none\|current\|latest/u);
    assert.match(published.run, /sdk-published-base\.mjs/u);
    assert.match(contract.run, /--require-release-identity/u);
    assert.equal(sdk.jobs['quality-gate'].with.sdk_publication_mode, 'latest');
    assert.equal(plugins.on.workflow_call.inputs.sdk_publication_mode.default, 'latest');
    assert.equal(nightly.jobs['publish-plugins'].with.sdk_publication_mode, undefined);
    assert.equal(nightly.jobs['publish-plugins'].with.export_sdk_candidates, undefined);
    assert.equal(nightly.jobs['publish-plugins'].with.trusted_base_sha,
        '${{ needs.resolve-version.outputs.trusted_base_sha }}');
    assert.doesNotMatch(JSON.stringify(nightly), /sdk-release-plan|publish-sdk|CENTRAL_USERNAME|CENTRAL_PASSWORD|MAVEN_GPG/u);
    assert.ok(qualityGate.jobs['java-tests'].needs.includes('sdk-tests'));
    assert.ok(sdkSteps.some(step => step.uses === './.github/actions/build-sdk'));
    assert.ok(qualityGate.jobs['sdk-consumers'].steps.some(step => step.uses === './.github/actions/verify-sdk-consumers'));
    assert.equal(release.jobs['publish-plugins'].with.sdk_publication_mode, "${{ needs.sdk-release-plan.outputs.publish == 'true' && 'latest' || 'current' }}");
});

test('发行候选只来自同次完整 QG，生产应用继续重建并执行完整发行边界', () => {
    const qg = load('.github/workflows/quality-gate.yml');
    const steps = qg.jobs['release-artifacts'].steps;
    const upload = steps.find(step => step.id === 'release-candidate');
    assert.equal(upload.if, 'inputs.export_release_candidates == true');
    assert.equal(upload.with['if-no-files-found'], 'error');
    assert.equal(upload.with.overwrite, undefined);
    assert.equal(upload.with.name, 'release-candidates-${{ github.sha }}-${{ github.run_attempt }}');
    assert.equal(qg.jobs['release-artifacts'].outputs.candidate_id, '${{ steps.release-candidate.outputs.artifact-id }}');
    assert.ok(steps.indexOf(upload) > requiredIndex(steps, step => /parallel-release-checks\.mjs mvn\b/u.test(step.run || '')));
    assert.equal(load('.github/workflows/publish-plugins.yml').jobs['quality-gate'].with.export_release_candidates, true);
    const restore = load('.github/actions/restore-release-candidates/action.yml').runs.steps;
    const download = restore.find(step => step.uses?.startsWith('actions/download-artifact@'));
    assert.equal(download.with.name, undefined);
    assert.equal(download.with['artifact-ids'], '${{ inputs.candidate_id }}');
    assert.equal(download.with['run-id'], undefined);
    assert.equal(download.with['github-token'], undefined);
    assert.match(restore.at(-1).run, /release-build-candidates\.ps1 -Mode Import/u);
    const app = load('.github/actions/build-release-java/action.yml').runs.steps;
    const restoreAction = './.github/actions/restore-release-candidates';
    const restoreIndex = requiredIndex(app, step => step.uses === restoreAction);
    const buildIndex = requiredIndex(app, step => /\bmvn\b.*-pl\s+pixivdownload-app\s+-am\s+install\b/su.test(step.run));
    assert.ok(restoreIndex < buildIndex);
    assert.equal(app[restoreIndex].with.candidate_id, '${{ inputs.release_candidate_id }}');
    for (const step of [app[restoreIndex], app[buildIndex]]) {
        assert.equal(step.if, undefined);
        assert.equal(step['continue-on-error'], undefined);
    }
    const boundary = app.find(step => step.uses === './.github/actions/verify-release-boundaries');
    assert.equal(boundary.with.require_production_credential_key, 'true');
});

test('发布入口统一经过 Source Gate，复用证据时仍重建候选并核对已公开的 SDK', () => {
    const readOnly = { contents: 'read', actions: 'read', checks: 'read', 'pull-requests': 'read' };
    for (const [file, ids] of Object.entries({ release: ['draft-quality-gate', 'publish-plugins'], nightly: ['publish-plugins'],
        'publish-plugins': ['quality-gate'], 'publish-sdk': ['quality-gate'], 'build-stable-ffmpeg': ['quality-gate'] })) {
        const { jobs } = load(`.github/workflows/${file}.yml`);
        assert.deepEqual(Object.keys(jobs).filter(id => jobs[id].uses === './.github/workflows/source-gate.yml'), ids);
        for (const id of ids) assert.deepEqual(jobs[id].permissions, readOnly, `${file}/${id}`);
        assert.ok(Object.values(jobs).every(job => !job.uses?.endsWith('/quality-gate.yml')), file);
    }

    const source = load('.github/workflows/source-gate.yml');
    const full = load('.github/workflows/quality-gate.yml');
    const { 'release-candidates': release, 'sdk-contract': sdk, 'quality-gate': gate } = source.jobs;
    assert.deepEqual(source.permissions, readOnly);
    const inputs = ['export_release_candidates', 'export_sdk_candidates', 'sdk_publication_mode', 'trusted_base_sha'];
    assert.deepEqual(gate.with, Object.fromEntries(inputs.map(name => [name, `\${{ inputs.${name} }}`])));
    for (const name of inputs) {
        assert.equal(source.on.workflow_call.inputs[name].default, full.on.workflow_call.inputs[name].default);
        assert.equal(source.on.workflow_call.inputs[name].type, full.on.workflow_call.inputs[name].type);
    }

    // 完整门禁被跳过时，依赖它的作业也会被跳过，候选只能依赖证据作业。
    const runs = (job, reusable, values) => {
        assert.equal(job.needs, 'evidence');
        return Boolean(vm.runInNewContext(job.if, { needs: { evidence: { outputs: { reusable } } }, inputs: {
            export_release_candidates: false, export_sdk_candidates: false, sdk_publication_mode: 'none', ...values } }));
    };
    for (const reusable of ['true', 'false', '']) {
        const reused = reusable === 'true';
        assert.equal(runs(gate, reusable, {}), !reused);
        assert.equal(runs(release, reusable, {}), false);
        assert.equal(runs(release, reusable, { export_release_candidates: true }), reused);
        assert.equal(runs(sdk, reusable, {}), false);
        for (const mode of ['current', 'latest']) assert.equal(runs(sdk, reusable, { sdk_publication_mode: mode }), reused);
    }
    const { outputs } = source.on.workflow_call;
    assert.equal(outputs.release_candidate_id.value,
        '${{ jobs.release-candidates.outputs.candidate_id || jobs.quality-gate.outputs.release_candidate_id }}');
    assert.equal(outputs.sdk_candidate_id.value,
        '${{ jobs.sdk-contract.outputs.candidate_id || jobs.quality-gate.outputs.sdk_candidate_id }}');

    const step = (job, match) => job.steps[requiredIndex(job.steps, match)];
    const built = step(release, ({ run }) => run?.includes('parallel-release-checks.mjs'));
    const verified = step(full.jobs['release-artifacts'], ({ run }) => run?.includes('parallel-release-checks.mjs'));
    assert.equal(built.run, verified.run);
    const { ADDITIONAL_TESTS, ...environment } = verified.env;
    assert.ok(ADDITIONAL_TESTS);
    assert.deepEqual(built.env, environment);
    assert.equal(release['runs-on'], full.jobs['release-artifacts']['runs-on']);
    assert.equal(step(sdk, ({ run }) => run?.includes('sdk-contract.mjs')).run,
        step(full.jobs['sdk-build'], ({ run }) => run?.includes('sdk-contract.mjs')).run);
    assert.equal(step(sdk, ({ run }) => run?.includes('sdk-contract.mjs')).env.SDK_RELEASE_IDENTITY_REQUIRED, 'true');
    for (const [job, original, id] of [[release, 'release-artifacts', 'release-candidate'], [sdk, 'sdk-build', 'sdk-candidate']]) {
        const upload = step(job, entry => entry.id === id), expected = step(full.jobs[original], entry => entry.id === id);
        assert.equal(upload.uses, expected.uses);
        assert.deepEqual(upload.with, expected.with);
        assert.equal(job.outputs.candidate_id, `\${{ steps.${id}.outputs.artifact-id }}`);
        assert.ok(job.steps.every(entry => entry['continue-on-error'] === undefined));
    }
    const builds = inputs => sdk.steps.filter(({ name, if: condition }) => /^Build SDK/u.test(name)
        && vm.runInNewContext(condition.replace(/^\$\{\{\s*|\s*\}\}$/gu, ''), { inputs })).map(({ name }) => name);
    assert.deepEqual(builds({ export_sdk_candidates: true }), ['Build SDK publication inputs']);
    assert.deepEqual(builds({ export_sdk_candidates: false }), ['Build SDK contract inputs']);
});

test('SDK 接收仓库 workflow 由主仓库只读编排且不持有跨仓库凭据', () => {
    const ci = load('.github/workflows/sdk-repository-ci.yml');
    const pages = load('.github/workflows/sdk-pages.yml');
    assert.equal(ci.name, 'SDK repository CI');
    assert.deepEqual(triggers(ci), ['workflow_call']);
    assert.deepEqual(ci.permissions, { contents: 'read' });
    assert.deepEqual(Object.keys(ci.jobs), ['verify']);
    assert.equal(ci.jobs.verify.steps.find((step) => step.name === 'Checkout SDK repository candidate')
        .with.ref, '${{ github.sha }}');
    assert.equal(ci.jobs.verify.steps.find((step) => step.name === 'Verify SDK repository source').run,
        'npm test');

    assert.equal(pages.name, 'Build SDK Pages');
    assert.deepEqual(triggers(pages), ['workflow_call']);
    assert.deepEqual(pages.permissions, { contents: 'read' });
    assert.deepEqual(Object.keys(pages.jobs), ['build']);
    const download = pages.jobs.build.steps
        .find((step) => step.name === 'Download every immutable SDK Release');
    const upload = pages.jobs.build.steps.find((step) => step.name === 'Upload Pages artifact');
    assert.equal(download.env, undefined);
    assert.match(download.run, /https:\/\/api\.github\.com\/repos\/\$GITHUB_REPOSITORY\/releases/u);
    assert.match(download.run, /https:\/\/github\.com\/\$GITHUB_REPOSITORY\/releases\/download/u);
    assert.match(download.run, /\.artifacts\[\]\.file/u);
    assert.equal(upload.uses, 'actions/upload-pages-artifact@184611a949513b20f61dfa428290541c8711cfdf');
    assert.doesNotMatch(JSON.stringify([ci, pages]),
        /secrets\.|github\.token|CROSS_REPO_RELEASE_TOKEN|"pages":"write"|"id-token":"write"/u);
    assert.doesNotMatch(JSON.stringify(pages), /actions\/deploy-pages/u);

    assert.deepEqual(POLICY.workflows['.github/workflows/sdk-repository-ci.yml'], {
        workflowName: 'SDK repository CI',
        requiredJobs: ['verify'],
        requiredTriggers: ['workflow_call'],
    });
    assert.deepEqual(POLICY.workflows['.github/workflows/sdk-pages.yml'], {
        workflowName: 'Build SDK Pages',
        requiredJobs: ['build'],
        requiredTriggers: ['workflow_call'],
    });
});

test('FFmpeg：手动流程从官方稳定源码构建并在门禁后发布五个平台资产', () => {
    const ffmpeg = load('.github/workflows/build-stable-ffmpeg.yml');
    assert.match(execFileSync('git', ['ls-files', '--stage', '--', 'mvnw'], {
        cwd: ROOT,
        encoding: 'utf8',
    }), /^100755 /);
    assert.equal(ffmpeg.name, 'Build stable FFmpeg');
    assert.deepEqual(triggers(ffmpeg), ['workflow_dispatch']);
    assert.deepEqual(ffmpeg.permissions, { contents: 'read' });
    assert.deepEqual(ffmpeg.jobs.build.strategy.matrix.include.map((item) => item.asset), [
        'windows-x64', 'linux-x64', 'linux-arm64', 'macos-x64', 'macos-arm64',
    ]);
    assert.equal(ffmpeg.jobs.publish.environment, 'release');
    assert.ok(ffmpeg.jobs.publish.needs.includes('quality-gate'));
    assert.equal(ffmpeg.jobs.publish.env.GH_TOKEN, '${{ secrets.CROSS_REPO_RELEASE_TOKEN }}');
    assert.equal(ffmpeg.jobs.publish.steps.find((step) => step.name === 'Checkout').with.ref,
        '${{ github.sha }}');
    assert.equal(ffmpeg.jobs.publish.steps.find((step) => step.name === 'Download platform archives')
        .with.pattern, 'ffmpeg-*-*');
    const generateManifest = ffmpeg.jobs.publish.steps
        .find((step) => step.name === 'Generate checksums and manifest');
    const signManifest = ffmpeg.jobs.publish.steps
        .find((step) => step.name === 'Sign FFmpeg release manifest');
    const publishRelease = ffmpeg.jobs.publish.steps
        .find((step) => step.name === 'Publish Remote Content release');
    assert.match(generateManifest.run, /expectedSizeBytes: fs\.statSync\(file\)\.size/);
    assert.equal(signManifest.env.FFMPEG_SIGNING_PRIVATE_KEY_PEM_BASE64,
        '${{ secrets.FFMPEG_SIGNING_PRIVATE_KEY_PEM_BASE64 }}');
    assert.match(signManifest.run, /manifest --manifest assets\/ffmpeg-release\.json --repository-id ffmpeg-stable/);
    assert.match(signManifest.run, /pixivdownloader-ffmpeg-root-2026-08/);
    assert.doesNotMatch(JSON.stringify(signManifest), /PLUGIN_SIGNING_PRIVATE_KEY_PEM_BASE64/);
    assert.match(publishRelease.run, /assets\/ffmpeg-release\.json\.sig/);
    assert.equal(ffmpeg.env.REMOTE_CONTENT_REPO, 'Sywyar/PixivDownloader-Remote-Content');
    assert.equal(ffmpeg.env.RELEASE_TAG, 'ffmpeg-stable');
    assert.equal(ffmpeg.env.FFMPEG_SIGNING_KEY_FINGERPRINT,
        'FCF986EA15E6E293A5644F10B4322F04D67658D8');
    assert.equal(ffmpeg.env.LIBWEBP_COMMIT, '4fa21912338357f89e4fd51cf2368325b59e9bd9');
    assert.deepEqual(POLICY.workflows['.github/workflows/build-stable-ffmpeg.yml'].requiredTriggers,
        ['workflow_dispatch']);
    const sourceVerification = ffmpeg.jobs['resolve-source'].steps
        .find((step) => step.name === 'Resolve and verify official stable source');
    const dependencyInstall = ffmpeg.jobs.build.steps
        .find((step) => step.name === 'Install build dependencies');
    const platformBuild = ffmpeg.jobs.build.steps
        .find((step) => step.name === 'Build FFmpeg and libwebp');
    const packageBinaries = ffmpeg.jobs.build.steps
        .find((step) => step.name === 'Verify and package binaries');
    assert.ok(sourceVerification);
    assert.ok(dependencyInstall);
    assert.ok(platformBuild);
    assert.ok(packageBinaries);
    assert.match(sourceVerification.run, /gpg --batch --verify/);
    assert.match(dependencyInstall.run, /if \[\[ "\$ASSET_ID" == "macos-x64" \]\]; then\s+brew install nasm/);
    assert.match(platformBuild.run, /--pkg-config=pkg-config/);
    assert.match(platformBuild.run, /tail -n 200 ffbuild\/config\.log/);
    assert.match(platformBuild.run, /CONFIG_LIBWEBP_ENCODER 1\$' config_components\.h/);
    assert.match(packageBinaries.run, /ffmpeg-LGPLv2\.1\.txt/);
    assert.match(packageBinaries.run, /libwebp-COPYING\.txt/);
    assert.match(packageBinaries.run, /libwebp-PATENTS\.txt/);
    assert.doesNotMatch(JSON.stringify(ffmpeg), /BtbN|ffmpeg-master-latest/);
});

test('发布链：外部 ref 与输入先校验，再通过环境变量进入 shell', () => {
    const release = load('.github/workflows/release.yml');
    const nightly = load('.github/workflows/nightly.yml');
    const releaseTagPattern = String.raw`^v(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})(-beta\.[1-9][0-9]{0,8})?$`;
    const workflowDir = path.join(ROOT, '.github', 'workflows');
    for (const file of fs.readdirSync(workflowDir).filter((name) => name.endsWith('.yml'))) {
        const doc = load(`.github/workflows/${file}`);
        for (const [jobId, job] of Object.entries(doc.jobs)) {
            for (const step of job.steps || []) {
                assert.doesNotMatch(step.run || '', /\$\{\{/, `${file}/${jobId}/${step.name}`);
            }
        }
    }
    const actionDir = path.join(ROOT, '.github', 'actions');
    for (const name of fs.readdirSync(actionDir)) {
        const action = load(`.github/actions/${name}/action.yml`);
        for (const step of action.runs.steps) {
            assert.doesNotMatch(step.run || '', /\$\{\{/, `${name} action/${step.name}`);
        }
    }

    const releaseValidation = release.jobs['validate-release-tag'];
    const releaseVersion = releaseValidation.steps.find((step) => step.name === 'Validate release tag');
    assert.ok(releaseVersion.run.includes(releaseTagPattern));
    assert.match(releaseVersion.run, /unsupported release tag/);
    assert.equal(releaseVersion.env.RELEASE_TAG, '${{ github.ref_name }}');
    assert.equal(releaseValidation.outputs.version, '${{ steps.vars.outputs.version }}');
    assert.deepEqual(release.jobs['publish-plugins'].needs, ['validate-release-tag', 'sdk-release-plan']);
    assert.equal(release.jobs['build-jar'].outputs.version,
        '${{ needs.validate-release-tag.outputs.version }}');
    assert.equal(release.jobs['build-jar'].env.RELEASE_VERSION,
        '${{ needs.validate-release-tag.outputs.version }}');
    assert.equal(release.jobs['build-jar'].steps
        .find((step) => step.name === 'Resolve version'), undefined);
    assert.equal(release.jobs['build-windows-installer'].env.RELEASE_VERSION,
        '${{ needs.build-jar.outputs.version }}');
    assert.equal(release.jobs['build-windows-installer'].steps
        .find((step) => step.name === 'Resolve version'), undefined);
    const draftTag = release.jobs['create-draft-release'].steps
        .find((step) => step.name === 'Verify draft tag targets the tested commit');
    assert.ok(draftTag.run.includes(releaseTagPattern));
    assert.match(draftTag.run, /unsupported draft release tag/);

    const nightlyVersion = nightly.jobs['resolve-version'].steps
        .find((step) => step.name === 'Resolve next version');
    assert.ok(nightlyVersion.run.includes(releaseTagPattern));
    assert.match(nightlyVersion.run, /while IFS= read -r tag/);
    assert.match(nightlyVersion.run, /LATEST_TAG="\$tag"/);
    assert.doesNotMatch(nightlyVersion.run, /unsupported release tag/);
    for (const id of ['build-jar', 'build-windows-installer', 'release-nightly']) {
        assert.equal(nightly.jobs[id].env.RELEASE_VERSION,
            '${{ needs.resolve-version.outputs.version }}');
    }
});

test('发布链：仅接受 Base64 私钥且不存在失败绕过', () => {
    for (const rel of ['.github/workflows/release.yml', '.github/workflows/nightly.yml',
        '.github/workflows/publish-plugins.yml', '.github/workflows/build-stable-ffmpeg.yml',
        '.github/actions/publish-official-plugins/action.yml',
        '.github/actions/package-release-java/action.yml',
        '.github/actions/build-release-java/action.yml',
        '.github/actions/stage-release-plugins/action.yml',
        '.github/actions/package-windows-installer/action.yml',
        '.github/actions/package-native-archive/action.yml',
        '.github/actions/sign-update-manifest/action.yml']) {
        const text = fs.readFileSync(path.join(ROOT, ...rel.split('/')), 'utf8');
        assert.doesNotMatch(text, /always\(\)|!cancelled\(\)|continue-on-error/);
        assert.doesNotMatch(text, /PLUGIN_SIGNING_PRIVATE_KEY_PEM(?:\s|:|\})/);
        assert.doesNotMatch(text, /PLUGINS_REPO_TOKEN|plugins_repo_token/);
    }
    for (const rel of ['.github/workflows/release.yml', '.github/workflows/nightly.yml']) {
        const text = fs.readFileSync(path.join(ROOT, ...rel.split('/')), 'utf8');
        assert.match(text, /UPDATE_SIGNING_PRIVATE_KEY_PEM_BASE64/);
    }
    const ffmpeg = fs.readFileSync(path.join(ROOT, '.github', 'workflows', 'build-stable-ffmpeg.yml'), 'utf8');
    assert.match(ffmpeg, /FFMPEG_SIGNING_PRIVATE_KEY_PEM_BASE64/);
    assert.doesNotMatch(ffmpeg, /PLUGIN_SIGNING_PRIVATE_KEY_PEM_BASE64/);
    assert.match(fs.readFileSync(path.join(ROOT, '.github', 'actions', 'sign-update-manifest', 'action.yml'),
        'utf8'), /pixivdownloader-update-root-2026-08/);
});

test('Nightly：共享变更门禁以语义输出控制全部昂贵任务', () => {
    const nightly = load('.github/workflows/nightly.yml');
    for (const id of ['publish-plugins', 'publish-plugin-artifacts', 'build-jar', 'package-java', 'build-windows-installer',
        'release-artifact-e2e', 'release-nightly']) {
        assert.equal(nightly.jobs[id].if, "needs.resolve-version.outputs.has_changes == 'true'");
    }
    const resolveScripts = nightly.jobs['resolve-version'].steps.map((step) => step.run || '').join('\n');
    assert.match(resolveScripts, /nightly-changelog-gate\.sh\s+CHANGELOG\.md\s+nightly/);
});


test('Nightly 来源校验保留受保护主线约束并为签名提供真实前驱', t => {
    const nightly = load('.github/workflows/nightly.yml');
    const resolver = nightly.jobs['resolve-version'];
    const source = resolver.steps.find(step => step.id === 'source');
    assert.equal(resolver.outputs.trusted_base_sha, '${{ steps.source.outputs.trusted_base_sha }}');
    assert.equal(source.if, "steps.changelog.outputs.has_changes == 'true'");
    assert.equal(source.env.DEFAULT_BRANCH, '${{ github.event.repository.default_branch }}');
    const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'nightly-source-'));
    t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
    const git = (...args) => execFileSync('git', args,
        { cwd: directory, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
    git('init', '-q', '--initial-branch=master');
    git('config', 'user.name', 'fixture');
    git('config', 'user.email', 'fixture@example.com');
    git('commit', '-q', '--allow-empty', '-m', 'base');
    const base = git('rev-parse', 'HEAD');
    git('commit', '-q', '--allow-empty', '-m', 'protected');
    const head = git('rev-parse', 'HEAD');
    git('remote', 'add', 'origin', directory);
    const output = path.join(directory, 'output');
    const run = sha => execFileSync('bash', ['-e', '-o', 'pipefail', '-c', source.run], {
        cwd: directory, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'],
        env: { ...process.env, DEFAULT_BRANCH: 'master', GITHUB_SHA: sha, GITHUB_OUTPUT: output }
    });
    run(head);
    assert.equal(fs.readFileSync(output, 'utf8').trim(), 'trusted_base_sha=' + base);
    fs.writeFileSync(output, '');
    git('checkout', '-q', '--detach');
    git('commit', '-q', '--allow-empty', '-m', 'unmerged');
    assert.throws(() => run(git('rev-parse', 'HEAD')), /contained in protected master/u);
    assert.equal(fs.readFileSync(output, 'utf8'), '');
});
