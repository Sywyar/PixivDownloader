"""本地回归入口。需要已安装项目依赖，Windows 使用 Git for Windows Bash。"""
import argparse
import csv
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.dont_write_bytecode = True
from surefire_reports import cases_in, check_test_environment, expected, skip_reason

ROOT = Path(__file__).resolve().parents[2]
# 带平台后缀的文件仍参加跨平台完整组，Windows CI 另选有 Windows 验收职责的文件。
WINDOWS_FILES = 'scripts/ci/test/*.windows.test.mjs'
WINDOWS_SCENARIOS = {'compose-launchers', 'windows-proxy', 'regression-launcher', 'aot-launchers'}
POSIX_SCENARIOS = {'test-js': {'posix-wrapper'}, 'test-i18n': {'posix-tree-link', 'posix-link-mode'}}
NODE_TESTS = {
    'windows-node': ('node', 'scripts/ci/node-tests.mjs', WINDOWS_FILES),
    'test-js': ('npm', 'run', 'test:js'),
    'test-i18n': ('npm', 'run', 'test:i18n'),
    'worker': ('npm', '--prefix', 'cloudflare/worker', 'test'),
}


def reports(output):
    for pattern in (f'pixivdownload-*/target/surefire-reports/{output.name}/TEST-*.xml',
                    'pixivdownload-*/build/test-results/test/TEST-*.xml'):
        for path in ROOT.glob(pattern):
            stat = path.stat()
            yield path, (stat.st_mtime_ns, stat.st_ino, stat.st_size)


def verify(before, output, modules, selector, full):
    timings, seen, ran = [], set(), Counter()
    skipped = Counter()
    invalid = []
    method = selector.partition('#')[2]
    with (output / 'cases.tsv').open('x', encoding='utf8', newline='') as stream:
        rows = csv.writer(stream, delimiter='\t')
        rows.writerow(['module', 'suite', 'case', 'seconds', 'skipped', 'classname'])
        for report, stamp in reports(output):
            if before.get(report) == stamp:
                continue
            module = report.relative_to(ROOT).parts[0]
            name = report.stem[5:]
            try:
                cases, _, seconds = cases_in(report, gradle=report.parent.name == 'test', check_skips=True,
                                             full=full, focused=bool(selector))
            except (ET.ParseError, ValueError, KeyError, OSError) as error:
                invalid.append(f'{report.name}: {error}')
                continue
            if cases:
                timings.append((seconds, name))
            key = module, name.partition('$')[0]
            for case in cases:
                seen.add(key)
                reason = skip_reason(case)
                rows.writerow([module, name, case.get('name'), case.get('time'), reason, case.get('classname')])
                if reason:
                    skipped[reason] += 1
                elif not method or re.split(r'[ (\[]', case.get('name'))[0] == method:
                    ran[key] += 1
    targets = set(expected(modules))
    if selector:
        targets = {k for k in targets if k[1].split('.')[-1] == selector.partition('#')[0]}
    missing = targets - (set(ran) if selector else seen)
    for module, count in sorted(Counter(k[0] for k in seen).items()):
        print(f'{module}: {count} suites, {sum(n for k, n in ran.items() if k[0] == module)} executed')
    for seconds, name in sorted(timings, reverse=True)[:10]:
        print(f'{seconds:8.3f}s  {name}')
    print(f'Executed {sum(ran.values())}, skipped {sum(skipped.values())}. Details in {output / "cases.tsv"}')
    for reason, count in skipped.most_common():
        print(f'Skipped {count}: {reason[:180]}')
    if invalid:
        raise ValueError('Invalid test results:\n' + '\n'.join(invalid))
    if not targets or missing or not any(ran[k] for k in targets):
        raise ValueError(f'Missing or empty test selection: {sorted(missing) or selector or modules}')


def run(output, name, *args, env=None, cwd=ROOT):
    path = output / (name + '.log')
    command = [shutil.which(args[0]) or args[0], *args[1:]]
    print(f'[{name}] {subprocess.list2cmdline(command)}\n{path}', flush=True)
    if name in NODE_TESTS:
        results = output / (name + '.jsonl')
        env = dict(os.environ if env is None else env, PIXIV_NODE_REPORT=str(results))
        for key in ('NODE_OPTIONS', 'NODE_TEST_CONTEXT', 'npm_config_node_options', 'NPM_CONFIG_NODE_OPTIONS'):
            env.pop(key, None)
        files = node_files(name)
    else:
        results = None
    if os.name == 'nt' and args[0] == 'mvn':
        # Maven 父进程在管道中仍可能使用本地代码页，必须在 JVM 启动前指定日志编码。
        env = dict(os.environ if env is None else env)
        env['MAVEN_OPTS'] = (env.get('MAVEN_OPTS', '') +
                             ' -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8')
    start = time.monotonic()
    with path.open('xb') as log:
        rc = subprocess.call(command, cwd=cwd, env=env, stdout=log, stderr=subprocess.STDOUT)
    print(f'[{name}] exit={rc} elapsed={time.monotonic()-start:.2f}s', flush=True)
    if rc:
        with path.open('rb') as log:
            log.seek(max(0, path.stat().st_size - 5000))
            print(log.read().decode('utf8', errors='replace'), file=sys.stderr)
        raise SystemExit(rc)
    if results is not None:
        verify_node(name, results, files)


def node_files(name):
    # 独立于 npm 脚本的 glob，漏掉整个目录也必须失败。
    paths = subprocess.check_output(['git', '-C', str(ROOT), 'ls-files', '-z', '--cached', '--others',
                                     '--exclude-standard', '--', '*.test.js', '*.test.mjs', '*.test.cjs'])
    files = set()
    for file in paths.decode('utf8').split('\0'):
        if not file or not (ROOT / file).is_file():
            continue
        group = ('worker' if file.startswith('cloudflare/worker/') else
                 'test-i18n' if file.startswith('scripts/i18n/') else 'test-js')
        if name == group or (name == 'windows-node' and Path(file).match(WINDOWS_FILES)):
            files.add(file)
    return files


def verify_node(name, results, files):
    windows = os.name == 'nt' or name == 'windows-node'
    posix = POSIX_SCENARIOS.get(name, set())
    if windows:
        expected = posix.copy()
        scenarios = WINDOWS_SCENARIOS.copy() if name in ('test-js', 'windows-node') else set()
    else:
        expected = {'windows-proxy'} if name == 'test-js' else set()
        scenarios = posix.copy()
    # 平台职责以信号识别。每个有此职责的文件须独立交付，不能由同组其它文件代报。
    signals = {file for file in files if file.endswith('.windows.test.mjs' if windows else '.posix.test.mjs')}
    conditions = {file for file in files if file.endswith('.posix.test.mjs' if windows else '.windows.test.mjs')}
    reported = set()
    counts = None
    passed = skipped = 0
    with results.open(encoding='utf8') as stream:
        for line in stream:
            event = json.loads(line)
            if counts is not None:
                raise ValueError(f'Unexpected Node data after summary in {results}')
            if 'file' not in event:
                counts = event
                continue
            file = Path(event['file']).relative_to(ROOT).as_posix()
            if 'verified' in event:
                marker = event['verified']
                if marker not in scenarios or file not in signals:
                    raise ValueError(f'Unexpected Node scenario in {file}: {marker}')
                signals.remove(file)
                scenarios.remove(marker)
                continue
            if event.get('skip'):
                reason = event['skip']
                if reason not in expected or file not in conditions:
                    raise ValueError(f'Unexpected Node test skip in {file}: {reason}')
                conditions.remove(file)
                expected.remove(reason)
                skipped += 1
            else:
                passed += 1
            # 整个文件可以只含一个已登记的平台条件，诊断标记本身不算用例。
            reported.add(file)
    if not counts or not passed or counts.get('passed') != passed or counts.get('skipped') != skipped or (
            counts.get('tests') != passed + skipped or any(counts.get(k) != 0 for k in ('failed', 'cancelled', 'todo'))):
        raise ValueError(f'Invalid Node summary in {results}: {counts}')
    if reported != files:
        raise ValueError(f'Node file mismatch in {results}: missing={sorted(files - reported)}, '
                         f'unexpected={sorted(reported - files)}')
    if expected or scenarios or signals or (windows and conditions):
        raise ValueError(f'Incomplete Node platform results in {results}: {expected or scenarios or signals or conditions}')
    print(f'{name}: {counts}')


def history_contract(output):
    results = output / 'browser.json'
    run(output, 'browser', 'node', 'scripts/ci/page-bfcache-acceptance.mjs', results)
    verify_history(results)


def verify_history(path):
    remaining = {(timing, early, direction, changed)
                 for timing in ('ready', 'auth', 'page-i18n', 'login-i18n')
                 for early in ((False,) if timing == 'ready' else (False, True))
                 for direction in ('back', 'forward') for changed in (False, True)}
    for result in json.loads(path.read_text(encoding='utf8')):
        case = tuple(result[key] for key in ('timing', 'responseBeforeReturn', 'direction', 'changed'))
        if (case not in remaining or result['result'] != 'PASS' or result['persisted'] is not True
                or result['pageErrors'] != 0 or result['accepted'] != 1):
            raise ValueError(f'Unexpected BFCache result {case} in {path}')
        remaining.remove(case)
    if remaining:
        raise ValueError(f'Missing BFCache cases in {path}: {sorted(remaining)}')


def test_runtime(report):
    # Maven Toolchains can select a different JDK from the one that launched Maven.
    props = {p.get('name'): p.get('value') for p in ET.parse(report).findall('properties/property')}
    home = Path(props.get('java.home', ''))
    java = home / 'bin' / ('java.exe' if os.name == 'nt' else 'java')
    if not home.is_absolute() or not java.is_file():
        raise ValueError(f'Missing Surefire JVM under {home} from {report}')
    return props, java


def java_environment(java):
    return dict(os.environ, JAVA_HOME=str(java.parent.parent), PATH=str(java.parent) + os.pathsep + os.environ['PATH'])


def app_runtime(directory):
    app = ROOT / 'pixivdownload-app'
    report = next(directory.glob('TEST-*.xml'), None)
    if report is None:
        raise ValueError(f'Cannot find test classpath in {directory}')
    props, java = test_runtime(report)
    paths = [Path(item).resolve() for item in props.get('java.class.path', '').split(os.pathsep) if item]
    if not {app / 'target/test-classes', app / 'target/classes'}.issubset(paths) or not all(p.exists() for p in paths):
        raise ValueError(f'Incomplete reactor classpath in {report}')
    print(f'Using Surefire JVM for acceptance: {java}')
    return paths, java


def verify_cookies(path):
    report = json.loads(path.read_text(encoding='utf8'))
    expected = {'development-pair', 'mixed-pair', 'normal-unset-and-false', 'mode-toggle'}
    for case in report['results']:
        checks = case['passed']
        if (case['scenario'] not in expected or not isinstance(checks, list) or not checks
                or not all(isinstance(check, str) and check.strip() for check in checks)):
            raise ValueError(f'Unexpected cookie isolation result: {case["scenario"]}')
        expected.remove(case['scenario'])
    if report['pageErrors'] != [] or expected:
        raise ValueError(f'Incomplete cookie isolation check in {path}: missing={sorted(expected)}')


def browser_contracts(output, paths, java):
    app = ROOT / 'pixivdownload-app'
    tests = app / 'target/test-classes'
    resources = app / 'src/test/resources'
    env = java_environment(java)
    with tempfile.TemporaryDirectory(prefix='browser-', dir=ROOT / 'target') as directory:
        work = Path(directory)
        cp = work / 'classpath.txt'
        cp.write_text(os.pathsep.join(map(str, paths)), encoding='utf8')
        run(output, 'cookies', 'node', resources / 'cookies/isolation-browser.mjs', work / 'cookies', cp, output / 'cookie-logs', env=env)
        verify_cookies(work / 'cookies/result.json')
        # Limit Spring scanning to the actual host and the explicit acceptance fixtures.
        shutil.copytree(tests / 'acceptance', work / 'classes/acceptance')
        paths[paths.index(tests)] = work / 'classes'
        args = work / 'java.args'
        args.write_text('-cp\n"' + os.pathsep.join(p.as_posix() for p in paths) + '"\n', encoding='utf8')
        env['PIXIVDOWNLOAD_CREDENTIAL_KEY_FILE'] = str(resources / 'credential-protection-test-key.txt')
        run(output, 'openapi', str(java), '-Dfile.encoding=UTF-8', '--enable-native-access=ALL-UNNAMED',
            '@' + str(args), 'acceptance.OpenApiResponseAcceptance', ROOT, work, env=env, cwd=work)
        documents = list(work.glob('openapi-responses-*/openapi-en.json'))
        if len(documents) != 1 or not documents[0].stat().st_size:
            raise ValueError(f'OpenAPI acceptance terminated early. See {output / "openapi.log"}')


def integration_checks(output, paths, java):
    history_contract(output)
    browser_contracts(output, paths, java)
    if os.name == 'nt':
        run(output, 'workflow-orchestration', 'pwsh', '-NoProfile', '-File',
            'scripts/ci/test/workflow-orchestration.test.ps1')


def node_checks(output):
    for name in ('test-js', 'test-i18n'):
        run(output, name, *NODE_TESTS[name])
    for target in ('i18n:check', 'test:web-standards'):
        run(output, target.replace(':', '-'), 'npm', 'run', target)
    run(output, 'gate-parity', 'npm', 'run', 'gate:parity')
    run(output, 'worker', *NODE_TESTS['worker'])
    run(output, 'bundle', 'npm', '--prefix', 'cloudflare/worker', 'run', 'bundle')
    run(output, 'worker-check', 'node', '--check', 'cloudflare/worker/dist/worker.js')
    for mode in ('true', 'false'):
        run(output, 'workerd-' + mode, 'node', 'cloudflare/worker/scripts/workerd-e2e.mjs', mode)


def recovery_contract(output, mvn):
    manifest = ROOT / 'target/pixivdownload-plugin-dev-classpath.txt'
    original = manifest.read_bytes()
    case = 'compiledRuntimeHasGuiAndMissingSentinel'
    try:
        run(output, 'recovery-fixtures', *mvn, '-pl', 'pixivdownload-official-plugins', '-am',
            '-Precovery-mode', 'process-classes')
        run(output, 'recovery', *mvn, '-pl', 'pixivdownload-app', '-am', '-Pci-app-tests',
            'process-test-classes', '-Dpixivdownload.test.recoveryRuntime=true',
            '-Dtest=RecoveryLaunchConfigurationTest#' + case, '-Dsurefire.failIfNoSpecifiedTests=false',
            '-Dregression.reports=surefire-reports/' + output.name + '/recovery')
        directory = ROOT / 'pixivdownload-app/target/surefire-reports' / output.name / 'recovery'
        reports = list(directory.glob('TEST-*.RecoveryLaunchConfigurationTest.xml'))
        if len(reports) != 1:
            raise ValueError(f'Expected one recovery launch report in {directory}')
        cases, skipped, _ = cases_in(reports[0])
        if skipped or [c.get('name').partition('(')[0] for c in cases] != [case]:
            raise ValueError(f'Missing recovery mode check: {case}')
    finally:
        manifest.write_bytes(original)


def lock_worktree(lock):
    try:
        if os.name == 'nt':
            import msvcrt
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError as error:
        raise SystemExit(f'Cannot lock {lock.name} for regression: {error}') from error


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='mode', required=True)
    for mode in ('focus', 'dev'):
        command = commands.add_parser(mode)
        command.add_argument('module', help='Reactor module directory')
        if mode == 'focus':
            command.add_argument('test', help='Surefire class or Class#method')
    full = commands.add_parser('full', help='Clean local regression, excluding release and external services')
    full.add_argument('--app-forks', type=int, choices=(1, 2), default=1, help='Isolated app JVMs, one by default')
    commands.add_parser('history', help='Browser history acceptance')
    commands.add_parser('node', help='Run and verify one Node group').add_argument('group', choices=NODE_TESTS)
    commands.add_parser('browser', help='CI cookie, OpenAPI and recovery checks using this job’s fresh classes')
    args = parser.parse_args()
    if args.mode in ('focus', 'dev', 'full', 'browser'):
        check_test_environment()
    modules = [ROOT / node.text for node in ET.parse(ROOT / 'pom.xml').findall('./{*}modules/{*}module')]
    selector = getattr(args, 'test', '')
    mvn = ['mvn', '-B', '-ntp', '--fail-at-end', '-Dexec.skip=true', '-Duser.language=en', '-Duser.country=US']
    if os.name == 'nt':
        git = Path(shutil.which('git') or 'git')
        bash = git.parent.parent / 'bin/bash.exe'
        if bash.exists():
            os.environ['PATH'] = str(bash.parent) + os.pathsep + os.environ['PATH']
        elif 'system32' in (shutil.which('bash') or '').lower():
            parser.error('Put Git for Windows Bash before WSL in PATH')
    if args.mode in ('focus', 'dev'):
        modules = [p for p in modules if p.name == args.module]
        if not modules or not re.fullmatch(r'pixivdownload-[a-z0-9-]+', args.module):
            parser.error('Unknown reactor module')
        if args.mode == 'focus':
            if not re.fullmatch(r'\w+(?:#\w+)?', selector) or args.module == 'pixivdownload-plugin-gui-compose':
                parser.error('Expected Surefire Class or Class#method. Use dev for Compose.')

    folder = ROOT / 'build/regression'
    folder.mkdir(parents=True, exist_ok=True)
    # Serialize target/build writes across invocations in the same worktree.
    with (folder / 'run.lock').open('a+b') as lock:
        lock_worktree(lock)
        output = Path(tempfile.mkdtemp(dir=folder))
        start = time.monotonic()
        status = 1
        try:
            if args.mode == 'node':
                run(output, args.group, *NODE_TESTS[args.group])
            elif args.mode == 'history':
                history_contract(output)
            elif args.mode == 'browser':
                browser_contracts(output, *app_runtime(ROOT / 'pixivdownload-app/target/surefire-reports'))
                recovery_contract(output, mvn)
            else:
                tmp = tempfile.mkdtemp(prefix='pdr-')
                try:
                    os.environ.update(TEMP=tmp, TMP=tmp, TMPDIR=tmp)
                    # Kotlin 守护进程会在 Gradle 退出后继续占用本轮临时日志。测试仍由独立 JVM 执行。
                    os.environ['GRADLE_OPTS'] = (os.environ.get('GRADLE_OPTS', '') +
                                                 ' -Dorg.gradle.project.kotlin.compiler.execution.strategy=in-process')
                    execute(args, modules, selector, mvn, output)
                finally:
                    # JUnit 不能确认插件进程和日志句柄已释放时，外层也不得删除活跃目录。
                    if any(path.match('plugin-*.process-active') for path in Path(tmp).iterdir()):
                        message = f'Plugin process cleanup incomplete. Retained temporary directory: {tmp}'
                        if sys.exc_info()[0] is None:
                            raise RuntimeError(message)
                        print(message, file=sys.stderr)
                    else:
                        shutil.rmtree(tmp)
            status = 0
        except SystemExit as error:
            if isinstance(error.code, int):
                status = error.code
            raise
        finally:
            print(f'{args.mode}: exit={status} elapsed={time.monotonic()-start:.2f}s. Logs: {output}', flush=True)


def execute(args, modules, selector, mvn, output):
    base = mvn
    mvn = [*base, '-Dregression.reports=surefire-reports/' + output.name]
    full = args.mode == 'full'
    app = getattr(args, 'module', '') == 'pixivdownload-app'
    if full:
        if not shutil.which(os.environ.get('WORKERD') or 'workerd'):
            raise SystemExit('Full regression requires workerd on PATH or a valid WORKERD path')
        if os.name == 'nt':
            compiler = shutil.which('ISCC.exe')
            if not compiler:
                raise SystemExit('Full regression requires ISCC.exe on PATH on Windows')
    if full or app or args.module == 'pixivdownload-plugin-download-workbench':
        # Userscript packaging synchronizes these files in place.
        run(output, 'snippets', 'pwsh', '-NoProfile', '-File', 'scripts/sync-shared-snippets.ps1', '-Check')
    before = dict(reports(output))
    # Surefire 会自动展开整类的 @Nested，但指定方法时要显式选择内部类。
    suite, _, method = selector.partition('#')
    patterns = f'{selector},{suite}$*#{method}' if method else selector
    filters = ['-Dtest=' + patterns, '-Dsurefire.failIfNoSpecifiedTests=false'] if selector else []
    try:
        if full:
            run(output, 'clean', *mvn, 'clean')
            run(output, 'reactor-test', sys.executable, 'scripts/ci/test/reactor_test.py')
            run(output, 'libraries', *mvn, '-T', '2', '-pl', '!pixivdownload-app', 'test',
                '-DforkCount=1', '-Dhistory.scale=true')
        elif app:
            run(output, 'fixtures', *mvn, '-T', '2', '-pl', 'pixivdownload-official-plugins', '-am', 'process-classes')
        if app or full:
            profiles = 'ci-app-tests'
            app_options = []
            if full and os.name == 'nt':
                app_options = ['-Dpixivdownload.test.nativeSplash=true', '-Dpixivdownload.test.nativeRecovery=true',
                               '-Dregression.process.tmp=' + os.environ['TEMP']]
                if args.app_forks > 1:
                    # 让 javac 在两个测试 JVM 启动前归还编译内存。
                    profiles += ',ci-fork-compiler'
            env = None
            if full and args.app_forks > 1:
                # 多 fork 时 Maven 自身也会加载测试类，使用本轮库测试实际选中的工具链。
                library = next((p for p, stamp in reports(output)
                                if p.parent.name == output.name and before.get(p) != stamp), None)
                if library is None:
                    raise ValueError(f'No current library report for app JDK selection in {output}')
                _, java = test_runtime(library)
                env = java_environment(java)
            run(output, 'app', *mvn, '-pl', 'pixivdownload-app', '-am', '-P' + profiles, 'process-test-classes',
                '-Dhttp.api.official-integration=true', f'-Dhttp.api.official-root={ROOT}',
                f'-DforkCount={args.app_forks if full else 1}', *app_options,
                *(['-Dhooks.browser=true'] if full else []), *filters, env=env)
        else:
            run(output, 'java', *mvn, '-pl', args.module, '-am', 'test', '-Dhistory.scale=true', *filters)
    except SystemExit:
        try:
            verify(before, output, modules, selector, full)
        except Exception as error:
            print(f'Incomplete results: {error}', file=sys.stderr)
        raise
    verify(before, output, modules, selector, full)
    if full:
        # 浏览器和工作流按序执行。独立的运行时检查接在 Node 之后，恢复模式和重定位仍独占工作树。
        paths, java = app_runtime(ROOT / 'pixivdownload-app/target/surefire-reports' / output.name)
        with ThreadPoolExecutor(max_workers=1) as pool:
            integration = pool.submit(integration_checks, output, paths, java)
            try:
                node_checks(output)
                if os.name == 'nt':
                    run(output, 'runtime', 'pwsh', '-NoProfile', '-File',
                        'scripts/release-e2e/runtime.test.ps1', env=java_environment(java))
            except (Exception, SystemExit):
                if (error := integration.exception()) is not None:
                    print(f'Integration checks also failed: {error}', file=sys.stderr)
                raise
            integration.result()
        recovery_contract(output, base)
        run(output, 'powershell', 'pwsh', '-NoProfile', '-File', 'scripts/ci/check-powershell.ps1')
        if os.name == 'nt':
            run(output, 'windows', 'powershell', '-NoProfile', '-File', 'scripts/ci/check-powershell.ps1')
            run(output, 'gradle-classpath', 'pwsh', '-NoProfile', '-File',
                'scripts/ci/test/gradle-classpath.test.ps1', env=java_environment(java))
            run(output, 'relocation', 'pwsh', '-NoProfile', '-File',
                'scripts/ci/test/installation-relocation.test.ps1', '-CompilerPath', compiler)
        print('Separate acceptance: SDK consumers, packaged artifacts, signing, platform and service matrices.')


if __name__ == '__main__':
    main()
