"""核对 Surefire 实际结果、分片耗时和发行用例。"""
import html
import os
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


sys.dont_write_bytecode = True
from surefire_reports import SOURCE_TOKEN, cases_in, check_test_environment, expected


def require_release(directory, selectors):
    for selector in selectors.split(','):
        name, marker, methods = selector.partition('#')
        reports = list(directory.glob(f'TEST-*.{name}.xml'))
        if len(reports) != 1:
            sys.exit(f'Expected exactly one fresh report for {selector}, found {len(reports)}')
        cases, skipped, _ = cases_in(reports[0])
        if not cases or skipped:
            sys.exit(f'Missing or skipped release checks for {selector}')
        # Keep the invocation index when stripping JUnit method signatures.
        actual = [re.sub(r'\([^()]*\)(?=(?:\[\d+\])?$)', '', case.get('name')) for case in cases]
        if len(set(actual)) != len(actual):
            sys.exit(f'Duplicate release checks for {selector}: {actual}')
        if marker and sorted(actual) != sorted(methods.split('+')):
            sys.exit(f'Expected {selector}, got {actual}')


def check_shard(module, actual, shard):
    # Each app test class belongs to one job. JUnit applies the filters, this checks actual reports.
    wanted = set()
    for _, name in set(expected([module])):
        path = module / 'src/test/java' / (name.replace('.', '/') + '.java')
        source = path.read_text(encoding='utf8') if path.exists() else ''
        tags = {m['tag'] for m in SOURCE_TOKEN.finditer(source) if m['tag']}
        if 'plugin-boot' in tags:
            owner = 'plugin-boot-lifecycle' if 'boot-lifecycle' in tags else 'plugin-boot'
        elif 'process' in tags:
            owner = 'archive' if 'archive' in tags else 'process'
        else:
            owner = 'general'
        if owner == shard:
            wanted.add(name)
    if wanted != actual:
        sys.exit(f'{shard} test selection mismatch: missing={sorted(wanted-actual)}, unexpected={sorted(actual-wanted)}')


def summarize(directory, shard=None):
    timings = []
    invalid = []
    suites = set()
    executed = skipped = 0
    for report in directory.glob('TEST-*.xml'):
        try:
            cases, skipped_here, seconds = cases_in(report, check_skips=bool(shard))
        except (ET.ParseError, OSError, KeyError, ValueError) as error:
            invalid.append(f'{report.name}: {error}')
            continue
        executed += len(cases) - skipped_here
        skipped += skipped_here
        # Nested suites may have an empty parent report. Do not double count it.
        if cases:
            suites.add(report.stem[5:].partition("$")[0])
            timings.append((seconds, report.stem[5:]))
    lines = [f'### App tests: {executed} executed, {skipped} skipped', '',
             '| Slowest classes | Seconds |', '| --- | ---: |']
    for index, (seconds, name) in enumerate(sorted(timings, key=lambda item: (-item[0], item[1]))):
        if index < 20:
            safe = html.escape(name).replace('|', '&#124;').replace('`', '&#96;')
            lines.append(f'| <code>{safe}</code> | {seconds:.2f} |')
        if seconds > 120:
            escaped = name.replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')
            print(f'::warning::{escaped} took {seconds:.2f}s (over 120s)')
    text = '\n'.join(lines) + '\n'
    if 'GITHUB_STEP_SUMMARY' in os.environ:
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a', encoding='utf-8') as summary:
            summary.write(text)
    else:
        print(text, end='')
    if invalid:
        sys.exit('Invalid test results:\n' + '\n'.join(invalid))
    if not executed:
        sys.exit('App test shard executed zero test cases')
    if shard:
        check_shard(directory.resolve().parents[1], suites, shard)


if __name__ == '__main__':
    if len(sys.argv) == 2:
        summarize(Path(sys.argv[1]))
    elif len(sys.argv) == 4 and sys.argv[2] == '--shard':
        check_test_environment()
        summarize(Path(sys.argv[1]), sys.argv[3])
    elif len(sys.argv) == 4 and sys.argv[2] == '--require':
        require_release(Path(sys.argv[1]), sys.argv[3])
    else:
        sys.exit('Usage: summarize-surefire.py DIRECTORY [--require SELECTORS | --shard NAME]')
