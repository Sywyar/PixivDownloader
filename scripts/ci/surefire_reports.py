import math
import os
import platform
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def check_test_environment():
    # 常见误配在构建前报错。参数文件展开后的实际选择另从报告核对。
    for key in ('MAVEN_ARGS', 'MAVEN_OPTS', 'JDK_JAVA_OPTIONS', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS'):
        options = os.environ.get(key, '').replace('"', '').replace("'", '')
        if re.search(r'(?:^|\s)(?:-D\s*|--define(?:\s+|=))'
                     r'(?:test|groups|excludedGroups|surefire\.(?:includes|excludes)(?:File)?|packet\.capacity\.sample)'
                     r'(?:=|\s|$)', options):
            sys.exit(f'External test selection in {key}. Remove it before running regression checks.')


# 标签和测试发现共用一次词法匹配，跳过注释、字符串和文本块中的注解示例。
SOURCE_TOKEN = re.compile(
    r'//[^\n]*|/\*.*?\*/|""".*?"""|"(?:\\.|[^"\\])*"|'
    r"'(?:\\.|[^'\\])*'|"
    r'@(?:\w+\.)*(?P<test>Test|ParameterizedTest|TestFactory|TestTemplate|RepeatedTest)\b|'
    r'@(?:org\.junit\.jupiter\.api\.)?Tag\s*\(\s*(?:value\s*=\s*)?"(?P<tag>[^"]+)"\s*\)', re.S)


def expected(modules):
    # 源文件发现命名错误，编译结果补齐继承测试和同一文件中的其它顶层测试类。
    for module in modules:
        for directory in ('target/test-classes', 'build/classes/java/test', 'build/classes/kotlin/test'):
            classes = module / directory
            for path in classes.rglob('*.class'):
                if '$' not in path.stem and path.stem.endswith(('Test', 'Tests', 'TestCase')):
                    yield module.name, '.'.join(path.with_suffix('').relative_to(classes).parts)
        for path in (module / 'src/test').rglob('*'):
            if path.suffix in ('.java', '.kt') and any(
                    m['test'] for m in SOURCE_TOKEN.finditer(path.read_text(encoding='utf8'))):
                yield module.name, '.'.join(path.with_suffix('').relative_to(module / 'src/test').parts[1:])


def allowed_skip(suite, reason, *, full=False, system=None):
    if full and os.name == 'nt' and suite.endswith(('.StartupSplashTest', '.DesktopUiRecoveryDialogTest')):
        return False
    if reason.startswith('Disabled on operating system: '):
        host = platform.system()
        if not system or reason != f'Disabled on operating system: {system}':
            return False
        if host == 'Windows':
            return system.startswith('Windows ')
        return system == ('Mac OS X' if host == 'Darwin' else host)
    if reason == 'Environment variable [PIXIV_TEST_POSTGRES_URL] does not exist':
        return 'PIXIV_TEST_POSTGRES_URL' not in os.environ
    if reason.startswith('System property ['):
        optional = {
            'HeadlessDependencyInstallationTest': ('test.compose.artifact', 'test.compose.universal'),
            'PluginCatalogAcquisitionServiceTest': ('test.compose.universal',),
            'DesktopUiRecoveryDialogTest': ('pixivdownload.test.nativeRecovery',),
            'RecoveryLaunchConfigurationTest': ('pixivdownload.test.recoveryRuntime',),
        }
        return any(reason == f'System property [{key}] does not exist'
                   for key in optional.get(suite.split('.')[-1], ()))
    message = reason.removeprefix('org.opentest4j.TestAbortedException: ').removeprefix('Assumption failed: ')
    # 解析夹具声明的条件，后面的本地化说明和系统错误只用于诊断。
    condition = message.partition(' ')[0]
    if condition == 'requires:case-insensitive':
        return suite.endswith('.DatabasePageTransferProcessTest')
    if condition == 'requires:postgres':
        return not os.environ.get('PIXIV_TEST_POSTGRES_URL')
    if condition == 'requires:distribution':
        return suite.endswith('.DistributionPackagingBoundaryTest')
    if condition == 'requires:native-splash':
        return suite.endswith('.StartupSplashTest')
    if condition == 'requires:desktop':
        return not full or os.name != 'nt'
    return condition == 'requires:symlink'


def skip_reason(case):
    skip = case.find('skipped')
    if skip is None:
        return ''
    reason = (skip.get('message') or skip.text or '').strip()
    return reason.splitlines()[0] if reason else 'unspecified'


def cases_in(report, *, gradle=False, check_skips=False, full=False, focused=False, required_properties=None):
    root = ET.parse(report).getroot()
    name = report.stem[5:]
    if root.tag != 'testsuite' or not root.get('name') or (not gradle and root.get('name') != name):
        raise ValueError(f'Unexpected suite in {report}')
    for key, expected in (required_properties or {}).items():
        values = [p.get('value') for p in root.iterfind('properties/property') if p.get('name') == key]
        if values != [expected]:
            raise ValueError(f'Expected {key}={expected} in {report}')
    if check_skips and not gradle:
        for prop in root.iterfind('properties/property'):
            key = prop.get('name')
            if key == 'packet.capacity.sample':
                raise ValueError(f'Unexpected packet capacity sample in {report}')
            file_filter = key in ('regression.includesFile', 'regression.excludesFile') and prop.get('value')
            test_filter = key == 'test' or (key == 'regression.test' and prop.get('value'))
            if file_filter or (not focused and test_filter):
                raise ValueError(f'Unexpected Surefire test filter in {report}')
    cases = root.findall('testcase')
    skipped = sum(case.find('skipped') is not None for case in cases)
    system = root.find("./properties/property[@name='os.name']") if skipped else None
    identities = set()
    parameters = {}
    for case in cases:
        # Gradle uses @DisplayName on the suite and the binary class name on each test.
        if gradle and case.get('classname') != name:
            raise ValueError(f'Unexpected class in {report}')
        if not case.get('name', '').strip():
            raise ValueError(f'Unnamed test case in {report}')
        identity = case.get('name')
        if identity in identities:
            raise ValueError(f'Duplicate test case in {report}: {identity}')
        identities.add(identity)
        if not gradle and (item := re.fullmatch(r'(.+)\[(\d+)\]', identity)):
            parameters.setdefault(item[1], []).append(int(item[2]))
        if gradle and (skip := case.find('skipped')) is not None:
            # Gradle 的平台禁用只写空 skipped。不能豁免带有其他跳过原因的同名套件。
            if (os.name == 'nt' or name != 'top.sywyar.pixivdownload.guicompose.WindowsWindowPlacementTest'
                    or len(cases) != 1 or skip.attrib or len(skip) or (skip.text or '').strip()):
                raise ValueError(f'Unexpected skipped Gradle tests in {report}: {case.get("name")}')
        elif check_skips and (reason := skip_reason(case)):
            if not allowed_skip(name, reason, full=full, system=system.get('value') if system is not None else None):
                raise ValueError(f'Unexpected skip: {name}.{case.get("name")}: {reason}')
        for child in case:
            if child.tag in ('error', 'failure', 'flakyError', 'flakyFailure', 'rerunError', 'rerunFailure'):
                kind = child.get('type', 'unspecified')
                raise ValueError(f'{report}: {case.get("name")} reported {child.tag} ({kind})')
    for method, indices in parameters.items():
        if sorted(indices) != list(range(1, len(indices) + 1)):
            raise ValueError(f'Invalid invocation indices in {report}: {method} {indices}')
    for key, count in (('tests', len(cases)), ('skipped', skipped), ('errors', 0), ('failures', 0), ('flakes', 0)):
        if int(root.get(key, '0' if key == 'flakes' else '-1')) != count:
            raise ValueError(f'Unexpected {key}={root.get(key)} in {report}, expected {count}')
    seconds = float(root.attrib['time'])
    if not math.isfinite(seconds) or seconds < 0:
        raise ValueError(f'Invalid suite time in {report}')
    return cases, skipped, seconds


def require_module(module, *, gradle=False):
    required = {name for _, name in expected([module])}
    executed = set()
    count = 0
    reports = module / ('build/test-results/test' if gradle else 'target/surefire-reports')
    for report in reports.glob('TEST-*.xml'):
        cases, skipped, _ = cases_in(report, gradle=gradle, check_skips=not gradle)
        if cases:
            executed.add(report.stem[5:].partition('$')[0])
            count += len(cases) - skipped
    if required != executed or ((gradle or required) and not count):
        raise ValueError(f'{module.name} test selection mismatch: {count} tests, missing={sorted(required-executed)}, '
                         f'unexpected={sorted(executed-required)}')
    if count:
        print(f'{module.name}: {count} tests in {len(executed)} suites')
    return count


if __name__ == '__main__':
    if len(sys.argv) == 3 and sys.argv[1] == '--gradle':
        require_module(Path(sys.argv[2]).resolve(), gradle=True)
    elif len(sys.argv) == 2 and sys.argv[1] == '--libraries':
        check_test_environment()
        total = 0
        for node in ET.parse('pom.xml').findall('./{*}modules/{*}module'):
            if node.text != 'pixivdownload-app':
                total += require_module(Path(node.text), gradle=node.text == 'pixivdownload-plugin-gui-compose')
        if not total:
            sys.exit('Library checks executed zero test cases')
    else:
        sys.exit('Usage: surefire_reports.py --gradle MODULE | --libraries')
