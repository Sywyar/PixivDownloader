"""Report Surefire class timings and fail a shard that executed no test cases."""
import html
import math
import os
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def summarize(directory):
    timings = []
    executed = skipped = 0
    for report in directory.glob('TEST-*.xml'):
        root = ET.parse(report).getroot()
        if root.tag != 'testsuite':
            raise ValueError(f'Expected testsuite in {report}')
        cases = root.findall('testcase')
        skipped_here = sum(case.find('skipped') is not None for case in cases)
        executed += len(cases) - skipped_here
        skipped += skipped_here
        # Nested suites may have an empty parent report. Do not double count it.
        if cases:
            seconds = float(root.attrib['time'])
            if not math.isfinite(seconds) or seconds < 0:
                raise ValueError(f'Invalid suite time in {report}')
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
    if not executed:
        sys.exit('App test shard executed zero test cases')


if __name__ == '__main__':
    summarize(Path(sys.argv[1]))
