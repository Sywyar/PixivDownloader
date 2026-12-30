"""Check the exact cases behind the platform skips in this workflow run."""
import json
import re
import sys
from pathlib import Path

sys.dont_write_bytecode = True
from surefire_reports import cases_in, skip_reason

BASE = ('general', 'process', 'archive', 'plugin-boot', 'plugin-boot-lifecycle', 'libraries')
POSTGRES = ('pg17', 'pg18')
WINDOWS = ('windows', 'release', 'windows-runtime', 'windows-compose')
COMPOSE = 'pixivdownload-plugin-gui-compose'
GROUPS = (*BASE, *POSTGRES, *WINDOWS)


def responsibility(reason):
    if not reason:
        return 'passed'
    if 'requires:postgres' in reason or '[PIXIV_TEST_POSTGRES_URL]' in reason:
        return 'postgres'
    if 'requires:distribution' in reason or '[test.compose.' in reason:
        return 'release'
    if '[pixivdownload.test.recoveryRuntime]' in reason:
        return 'recovery'
    if (reason.startswith('Disabled on operating system:') or 'requires:case-insensitive' in reason
            or 'requires:native-splash' in reason or '[pixivdownload.test.nativeRecovery]' in reason):
        return 'windows'
    raise ValueError(f'Uncovered condition: {reason}')


def collect(group, root):
    if group not in GROUPS:
        raise ValueError(f'Unknown execution group: {group}')
    # SQLite and PostgreSQL run the same translation cases. Check the fork's actual database selection.
    required = {'groups': 'postgres', 'translation.test.database': 'postgresql'} if group in POSTGRES else None
    rows = []
    for module in sorted(root.glob('pixivdownload-*')):
        if group == 'libraries' and module.name == 'pixivdownload-app':
            continue
        if group in BASE and group != 'libraries' and module.name != 'pixivdownload-app':
            continue
        gradle = module.name == COMPOSE
        if gradle and group not in ('windows-compose', 'libraries'):
            continue
        directory = module / ('build/test-results/test' if gradle else 'target/surefire-reports')
        pattern = '*/TEST-*.xml' if group == 'windows-runtime' else 'TEST-*.xml'
        reports = list(directory.glob(pattern))
        if group == 'archive':
            reports.extend(directory.glob('*/recovery/TEST-*.xml'))
        for report in sorted(reports):
            recovery = report.parent.name == 'recovery'
            cases, _, _ = cases_in(report, gradle=gradle, check_skips=group != 'release' and not recovery,
                                   required_properties=required)
            for case in cases:
                reason = skip_reason(case)
                if reason and gradle:
                    status = 'windows'  # Only WindowsWindowPlacementTest can be disabled by Gradle.
                elif recovery:
                    if reason:
                        raise ValueError(f'Skipped recovery check: {report}')
                    status = 'recovered'
                else:
                    status = responsibility(reason)
                rows.append((module.name, report.stem[5:], case.get('name'), status))
    if not rows or not any(row[-1] == 'passed' for row in rows):
        raise ValueError(f'No passed cases for {group}')
    return rows


def expand(cases):
    # A disabled template has no [n] suffix until JUnit actually invokes the arguments.
    return cases | {(module, suite, re.sub(r'\[\d+\]$', '', case)) for module, suite, case in cases}


def reconcile(groups):
    if set(groups) != set(GROUPS):
        raise ValueError(f'Unexpected execution groups: {sorted(set(groups) ^ set(GROUPS))}')
    passed = {group: set() for group in GROUPS}
    pg_windows = {group: set() for group in POSTGRES}
    required = {'windows': set(), 'release': set(), 'postgres': set(), 'recovery': set()}
    base, recovered = set(), set()
    for group, rows in groups.items():
        seen = set()
        for module, suite, case, status in rows:
            key = (module, suite, case)
            if status == 'recovered' and group == 'archive':
                recovered.add(key)
                continue
            if key in seen or (group in BASE and key in base):
                raise ValueError(f'Duplicate case in {group}: {key}')
            seen.add(key)
            if group in BASE:
                base.add(key)
            if status == 'passed':
                passed[group].add(key)
            elif group in POSTGRES and status == 'windows':
                pg_windows[group].add(key)
                required['windows'].add(key)
            elif group in BASE:
                required[status].add(key)
            else:
                raise ValueError(f'Unexpected skip in {group}: {key} ({status})')
        if not passed[group]:
            raise ValueError(f'Empty group: {group}')
        print(f'{group}: {len(passed[group])} passed, {len(seen)-len(passed[group])} conditional')
    compose = {row for row in base if row[0] == COMPOSE}
    mismatch = compose ^ passed['windows-compose']
    if mismatch:
        raise ValueError(f'Compose invocation mismatch: {sorted(mismatch)}')
    windows = set.union(*(passed[group] for group in WINDOWS))
    for results in (passed, pg_windows):
        mismatch = results['pg17'] ^ results['pg18']
        if mismatch:
            raise ValueError(f'PostgreSQL invocation mismatch: {sorted(mismatch)}')
    # Translation runs on SQLite by default and therefore has no skip marker.
    for suite in ('TranslationJobsTest', 'TranslationPublicationsTest'):
        translations = {row for row in base if row[1].split('.')[-1] == suite}
        if not translations or not translations <= passed['pg17']:
            raise ValueError(f'Incomplete PostgreSQL translation coverage: {suite}')
    for kind, actual in (('windows', windows), ('release', passed['release']), ('recovery', recovered),
                         ('postgres', passed['pg17'] | pg_windows['pg17'])):
        missing = required[kind] - expand(actual)
        if missing:
            raise ValueError(f'Missing {kind} checks: {sorted(missing)}')
    print(f'Reconciled {len(base)} JVM cases and {len(passed["pg17"])} PostgreSQL invocations per version')


def main():
    if len(sys.argv) != 3:
        sys.exit('Usage: regression_coverage.py GROUP|verify DIRECTORY')
    group, folder = sys.argv[1], Path(sys.argv[2])
    if group == 'verify':
        # A partial rerun can reuse successful jobs in the same run. Prefer their newest attempt.
        latest = {}
        for path in folder.glob('cases-*'):
            attempt, label = path.name.removeprefix('cases-').split('-', 1)
            if int(attempt) > latest.get(label, 0):
                latest[label] = int(attempt)
        groups = {}
        for label, attempt in latest.items():
            report = folder / f'cases-{attempt}-{label}' / f'{label}.json'
            groups[label] = json.loads(report.read_text(encoding='utf8'))
        reconcile(groups)
    else:
        rows = collect(group, Path.cwd())
        with (folder / (group + '.json')).open('x', encoding='utf8') as stream:
            json.dump(rows, stream, ensure_ascii=False, separators=(',', ':'))


if __name__ == '__main__':
    main()
